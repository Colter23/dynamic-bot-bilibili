package top.colter.dynamic.bilibili

import io.ktor.client.plugins.ClientRequestException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import top.colter.bilibili.exception.BiliBanException

internal class BilibiliRequestThrottle(
    intervalMillis: Long,
    private val clockNanos: () -> Long = System::nanoTime,
    private val wait: suspend (Long) -> Unit = { delay(it) },
) {
    private val operationMutex = Mutex()
    private val startMutex = Mutex()
    @Volatile private var intervalMillis = intervalMillis.also { require(it >= 0) { "Bilibili 请求间隔不能为负数" } }
    @Volatile private var requestGate: () -> Unit = {}
    @Volatile private var onRequestBlocked: suspend (BiliBanException) -> String? = { null }
    private var lastRequestStartedAtNanos: Long? = null

    fun configure(requestGate: () -> Unit, onRequestBlocked: suspend (BiliBanException) -> String?) {
        this.requestGate = requestGate
        this.onRequestBlocked = onRequestBlocked
    }

    fun updateInterval(intervalMillis: Long) {
        require(intervalMillis >= 0) { "Bilibili 请求间隔不能为负数" }
        this.intervalMillis = intervalMillis
    }

    suspend fun <T> execute(
        allowDuringCooldown: Boolean = false,
        bypassQueue: Boolean = false,
        block: suspend () -> T,
    ): T {
        if (bypassQueue) {
            // A newer login can validate while another request is in flight.
            reserveStart(allowDuringCooldown)
            return perform(block)
        }
        return operationMutex.withLock {
            reserveStart(allowDuringCooldown)
            perform(block)
        }
    }

    private suspend fun reserveStart(allowDuringCooldown: Boolean) = startMutex.withLock {
        if (!allowDuringCooldown) requestGate()
        val previous = lastRequestStartedAtNanos
        val intervalNanos = intervalMillis * NANOS_PER_MILLI
        if (previous != null && intervalNanos > 0) {
            val elapsed = clockNanos() - previous
            val remaining = intervalNanos - elapsed
            if (elapsed >= 0 && remaining > 0) wait((remaining + NANOS_PER_MILLI - 1) / NANOS_PER_MILLI)
        }
        if (!allowDuringCooldown) requestGate()
        lastRequestStartedAtNanos = clockNanos()
    }

    private suspend fun <T> perform(block: suspend () -> T): T {
        try {
            return block()
        } catch (error: ClientRequestException) {
            val host = error.response.call.request.url.host.lowercase()
            if (error.response.status.value != REQUEST_BLOCK_STATUS || !host.isBilibiliHost()) throw error
            val ban = BiliBanException("Bilibili HTTP $REQUEST_BLOCK_STATUS 请求被拦截")
            val message = onRequestBlocked(ban) ?: "Bilibili 请求被拦截；自动冷却已关闭"
            throw BilibiliRequestCooldownException(message, ban)
        } catch (error: BiliBanException) {
            val message = onRequestBlocked(error) ?: "Bilibili 请求被拦截；自动冷却已关闭"
            throw BilibiliRequestCooldownException(message, error)
        }
    }

    private fun String.isBilibiliHost(): Boolean =
        this == BILIBILI_DOMAIN || endsWith(".$BILIBILI_DOMAIN") ||
            this == BILILIVE_DOMAIN || endsWith(".$BILILIVE_DOMAIN")

    private companion object {
        private const val REQUEST_BLOCK_STATUS = 412
        private const val BILIBILI_DOMAIN = "bilibili.com"
        private const val BILILIVE_DOMAIN = "bilibili.tv"
        private const val NANOS_PER_MILLI = 1_000_000L
    }
}
