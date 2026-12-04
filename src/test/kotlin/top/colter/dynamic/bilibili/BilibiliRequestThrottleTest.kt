package top.colter.dynamic.bilibili

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import top.colter.bilibili.exception.BiliBanException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BilibiliRequestThrottleTest {
    @Test
    fun `slow operation does not add another full interval before the next start`() = runBlocking {
        var nowNanos = 0L
        val waits = mutableListOf<Long>()
        val throttle = BilibiliRequestThrottle(
            intervalMillis = 100,
            clockNanos = { nowNanos },
            wait = { millis ->
                waits += millis
                nowNanos += millis * 1_000_000
            },
        )

        throttle.execute { nowNanos += 250_000_000 }
        throttle.execute { nowNanos += 20_000_000 }
        throttle.execute {}

        assertTrue(waits == listOf(80L), "expected wait after the last request start: $waits")
    }

    @Test
    fun `waits only for the remaining time since previous start`() = runBlocking {
        var nowNanos = 0L
        val waits = mutableListOf<Long>()
        val throttle = BilibiliRequestThrottle(
            intervalMillis = 100,
            clockNanos = { nowNanos },
            wait = { millis ->
                waits += millis
                nowNanos += millis * 1_000_000
            },
        )

        throttle.execute { nowNanos += 40_000_000 }
        throttle.execute { nowNanos += 40_000_000 }
        throttle.execute {}

        assertTrue(waits == listOf(60L, 60L), "each start should wait only the remaining interval: $waits")
    }

    @Test
    fun `login requests share the interval while a regular operation is still running`() = runBlocking {
        var nowMillis = 0L
        val throttle = BilibiliRequestThrottle(
            intervalMillis = 100,
            clockNanos = { nowMillis * 1_000_000 },
            wait = { nowMillis += it },
        )
        val finishRegular = CompletableDeferred<Unit>()
        val regular = async(start = CoroutineStart.UNDISPATCHED) {
            throttle.execute { finishRegular.await() }
        }

        withTimeout(2_000) {
            assertEquals(100L, throttle.execute(bypassQueue = true) { nowMillis })
            assertEquals(200L, throttle.execute(bypassQueue = true) { nowMillis })
        }

        finishRegular.complete(Unit)
        regular.await()
        assertEquals(300L, throttle.execute { nowMillis })
    }

    @Test
    fun `login and regular requests share spacing when a regular request is waiting to start`() = runBlocking {
        var nowMillis = 0L
        val finishWait = CompletableDeferred<Unit>()
        val starts = mutableListOf<Long>()
        val throttle = BilibiliRequestThrottle(
            intervalMillis = 100,
            clockNanos = { nowMillis * 1_000_000 },
            wait = { millis ->
                finishWait.await()
                nowMillis += millis
            },
        )

        throttle.execute { starts += nowMillis }
        val regular = async(start = CoroutineStart.UNDISPATCHED) { throttle.execute { starts += nowMillis } }
        val login = async(start = CoroutineStart.UNDISPATCHED) {
            throttle.execute(bypassQueue = true) { starts += nowMillis }
        }
        finishWait.complete(Unit)

        withTimeout(2_000) {
            regular.await()
            login.await()
        }
        assertEquals(listOf(0L, 100L, 200L), starts)
    }

    @Test
    fun `first request starts immediately and concurrent starts honor the interval`() = runBlocking {
        val throttle = BilibiliRequestThrottle(75)
        val firstStarted = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val starts = mutableListOf<Long>()
        val origin = System.nanoTime()

        val first = async {
            throttle.execute {
                starts += elapsedSince(origin)
                firstStarted.complete(Unit)
            }
        }
        firstStarted.await()
        val second = async {
            throttle.execute {
                starts += elapsedSince(origin)
                secondStarted.complete(Unit)
            }
        }
        withTimeout(2_000) { secondStarted.await() }
        first.await()
        second.await()

        assertTrue(starts.first() < 50, "first request was delayed: $starts")
        assertTrue(starts[1] - starts[0] >= 60, "request starts were too close: $starts")
    }

    @Test
    fun `queued operation rechecks cooldown before running`() = runBlocking {
        var allowed = true
        val throttle = BilibiliRequestThrottle(0).also {
            it.configure({ check(allowed) { "cooldown" } }, { null })
        }
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = async { throttle.execute { started.complete(Unit); release.await() } }
        started.await()
        val second = async { runCatching { throttle.execute {} } }
        kotlinx.coroutines.yield()
        allowed = false
        release.complete(Unit)

        first.await()
        val error = assertFailsWith<IllegalStateException> { second.await().getOrThrow() }
        assertEquals("cooldown", error.message)
    }

    @Test
    fun `risk callback runs before another queued request can start`() = runBlocking {
        var blocked = false
        var requestsStarted = 0
        val throttle = BilibiliRequestThrottle(0).also {
            it.configure(
                requestGate = { check(!blocked) { "cooldown" } },
                onRequestBlocked = { blocked = true; "cooldown" },
            )
        }
        val first = async {
            runCatching {
                throttle.execute {
                    requestsStarted++
                    throw BiliBanException("blocked")
                }
            }
        }
        val second = async { runCatching { throttle.execute { requestsStarted++ } } }

        assertTrue(first.await().exceptionOrNull() is BilibiliRequestCooldownException)
        assertTrue(second.await().exceptionOrNull() is IllegalStateException)
        assertTrue(requestsStarted == 1, "a queued request reached the operation: $requestsStarted")
    }

    @Test
    fun `canceling a queued operation does not stall following requests`() = runBlocking<Unit> {
        val throttle = BilibiliRequestThrottle(0)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = async { throttle.execute { started.complete(Unit); release.await() } }
        started.await()
        val canceled = async { throttle.execute { error("canceled request started") } }
        kotlinx.coroutines.yield()
        canceled.cancelAndJoin()

        val followingStarted = CompletableDeferred<Unit>()
        val following = async { throttle.execute { followingStarted.complete(Unit) } }
        release.complete(Unit)
        withTimeout(2_000) { followingStarted.await() }
        first.await()
        following.await()
    }

    private fun elapsedSince(origin: Long): Long = (System.nanoTime() - origin) / 1_000_000
}
