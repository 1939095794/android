package com.x8bit.bitwarden.data.platform.manager.update

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Regression guard for the WebDAV update endpoints.
 *
 * These constants were once accidentally replaced with a local test server address
 * (127.0.0.1:18082), which made every installed APK silently report "already latest".
 */
class UpdateManagerEndpointsTest {

    @Test
    fun `release download base url is the production GitHub release endpoint`() {
        val url = UpdateManagerImpl.RELEASE_DOWNLOAD_BASE_URL
        assertEquals(
            "https://github.com/1939095794/android/releases/download/webdav-latest/",
            url,
        )
        assertTrue(url.startsWith("https://"), "Release URL must use HTTPS")
        assertFalse(url.contains("127.0.0.1"), "Release URL must not point to loopback")
        assertFalse(url.contains("localhost"), "Release URL must not point to localhost")
        assertFalse(url.contains("18082"), "Release URL must not point to the local test server")
    }

    @Test
    fun `candidate mirror prefixes contain direct route first and only production mirrors`() {
        val prefixes = UpdateManagerImpl.CANDIDATE_PREFIXES
        assertEquals(
            listOf(
                "",
                "https://gh-proxy.com/",
                "https://gh-proxy.org/",
                "https://xsadwsd.kdns.fr/",
                "https://github.ednovas.xyz/",
                "https://tvv.tw/",
                "https://ghproxy.imciel.com/",
                "https://fastgit.cc/",
                "https://ghfast.top/",
            ),
            prefixes,
        )
        assertEquals(9, prefixes.size)
        assertEquals("", prefixes.first(), "The direct route must be tried first")
        prefixes.filter { it.isNotEmpty() }.forEach { prefix ->
            assertTrue(prefix.startsWith("https://"), "Mirror must use HTTPS: $prefix")
            assertFalse(prefix.contains("127.0.0.1"), "Mirror must not point to loopback: $prefix")
            assertFalse(prefix.contains("localhost"), "Mirror must not point to localhost: $prefix")
        }
    }
}
