package top.colter.dynamic.bilibili

import top.colter.dynamic.core.config.ConfigFieldType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BilibiliPublisherConfigFormTest {
    @Test
    fun `form should hide cookie field and expose polling restart fields`() {
        val pollingField = BilibiliPublisherConfigForm.spec.fields.single { it.path == "pollingIntervalSeconds" }

        assertFalse(BilibiliPublisherConfigForm.spec.fields.any { it.path == "cookiesJson" })
        assertFalse(BilibiliPublisherConfigForm.spec.fields.any { it.path.startsWith("session") })
        assertTrue(pollingField.restartRequired)
        assertEquals(1L, pollingField.min)
        assertTrue(pollingField.description.contains("秒"))

        val requestIntervalField = BilibiliPublisherConfigForm.spec.fields.single { it.path == "requestIntervalSeconds" }
        assertFalse(requestIntervalField.restartRequired)
        assertTrue(requestIntervalField.description.contains("即时生效"))
    }

    @Test
    fun `form should group fields by user scenario`() {
        val sections = BilibiliPublisherConfigForm.spec.fields.groupBy { it.section }

        assertEquals(
            setOf("轮询与风控", "动态与直播", "关注与链接"),
            sections.keys,
        )
        assertEquals(
            listOf(
                "pollingIntervalSeconds",
                "requestIntervalSeconds",
                "maxConsecutiveLoginFailures",
                "requestBlockCooldownMinutes",
            ),
            sections.getValue("轮询与风控").map { it.path },
        )
        assertEquals(
            listOf("liveDetectionEnabled", "drawImageMode", "liveStatusBatchSize", "replayWindowMinutes"),
            sections.getValue("动态与直播").map { it.path },
        )
        assertEquals(
            listOf("followGroupName", "shortUrlResolveTimeoutSeconds", "additionalShortUrlHosts"),
            sections.getValue("关注与链接").map { it.path },
        )
        assertEquals(ConfigFieldType.TEXT, sections.getValue("关注与链接").last().type)
        assertEquals("SHORT_URL_HOST_LIST", sections.getValue("关注与链接").last().component)
        assertFalse(sections.getValue("关注与链接").last().restartRequired)

        val shortUrlTimeoutField = sections.getValue("关注与链接").single { it.path == "shortUrlResolveTimeoutSeconds" }
        assertTrue(shortUrlTimeoutField.description.contains("直连"))
        assertTrue(shortUrlTimeoutField.description.contains("系统代理"))
    }

    @Test
    fun `image mode should default to original and expose two choices without restart`() {
        val field = BilibiliPublisherConfigForm.spec.fields.single { it.path == "drawImageMode" }
        assertEquals(BilibiliDrawImageMode.ORIGINAL, BilibiliPublisherConfig().drawImageMode)
        assertEquals(listOf("ORIGINAL", "COMPRESSED"), field.options.map { it.value })
        assertFalse(field.restartRequired)
    }

    @Test
    fun `validator should reject invalid polling values`() {
        BilibiliPublisherConfigForm.validate(BilibiliPublisherConfig())

        assertFailsWith<IllegalArgumentException> {
            BilibiliPublisherConfigForm.validate(BilibiliPublisherConfig(pollingIntervalSeconds = 0.0))
        }
        assertFailsWith<IllegalArgumentException> {
            BilibiliPublisherConfigForm.validate(BilibiliPublisherConfig(shortUrlResolveTimeoutSeconds = 0.0))
        }
        assertFailsWith<IllegalArgumentException> {
            BilibiliPublisherConfigForm.validate(
                BilibiliPublisherConfig(additionalShortUrlHosts = "https://short.example/path"),
            )
        }
        BilibiliPublisherConfigForm.validate(
            BilibiliPublisherConfig(additionalShortUrlHosts = "short.example\nSHORT.example"),
        )
        assertFailsWith<IllegalArgumentException> {
            BilibiliPublisherConfigForm.validate(
                BilibiliPublisherConfig(additionalShortUrlHosts = "*.short.example"),
            )
        }
    }
}
