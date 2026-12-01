package top.colter.dynamic.bilibili

import java.net.InetAddress
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BilibiliShortUrlRedirectPolicyTest {
    @Test
    fun `redirect policy should allow public http and https addresses`() {
        assertTrue(allowed("http://short.example/path", "8.8.8.8"))
        assertTrue(allowed("https://short.example/path", "2001:4860:4860::8888"))
    }

    @Test
    fun `redirect policy should reject private special and mixed DNS answers`() {
        for (address in listOf(
            "10.0.0.1",
            "127.0.0.1",
            "169.254.169.254",
            "172.20.0.1",
            "192.168.1.1",
            "100.64.0.1",
            "::1",
            "fc00::1",
            "fe80::1",
        )) {
            assertFalse(allowed("https://short.example/path", address), address)
        }
        assertFalse(allowed("https://short.example/path", "8.8.8.8", "10.0.0.1"))
    }

    @Test
    fun `redirect policy should reject unsafe URI forms`() {
        assertFalse(allowed("file://short.example/path", "8.8.8.8"))
        assertFalse(allowed("https://user@short.example/path", "8.8.8.8"))
        assertFalse(allowed("https://short.example:8443/path", "8.8.8.8"))
        assertFalse(allowed("https://short.example/path"))
        assertFalse(allowed("http://short.example:443/path", "8.8.8.8"))
    }

    private fun allowed(url: String, vararg addresses: String?): Boolean {
        return BilibiliShortUrlRedirectPolicy.isAllowedTarget(
            URI(url),
            addresses.filterNotNull().map(InetAddress::getByName),
        )
    }
}
