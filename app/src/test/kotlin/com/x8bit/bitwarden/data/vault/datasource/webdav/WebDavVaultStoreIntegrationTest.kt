package com.x8bit.bitwarden.data.vault.datasource.webdav

import com.bitwarden.core.di.CoreModule
import com.x8bit.bitwarden.data.auth.datasource.disk.model.AccountJson
import com.x8bit.bitwarden.data.auth.datasource.disk.model.UserStateJson
import com.x8bit.bitwarden.data.auth.datasource.disk.util.FakeAuthDiskSource
import com.x8bit.bitwarden.data.platform.datasource.disk.WebDavDiskSource
import com.x8bit.bitwarden.data.platform.datasource.disk.model.WebDavConfig
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64

/**
 * Integration test that exercises the real [WebDavVaultStore] against the local WebDAV test
 * server (see `bitwarden-webdav/webdav-server/server.js`).
 *
 * The test is skipped when the server is not reachable, so it never breaks a regular
 * `assembleDebug` or unit test run.
 */
class WebDavVaultStoreIntegrationTest {

    // The production configuration is used on purpose: it carries the contextual Instant
    // serializer that the vault models rely on.
    private val json: Json = CoreModule.providesJson(buildInfoManager = mockk(relaxed = true))

    private val userId = "webdav-integration-user"

    private val authDiskSource = FakeAuthDiskSource().apply {
        userState = UserStateJson(
            activeUserId = userId,
            accounts = mapOf(userId to mockk<AccountJson>()),
        )
    }

    private val webDavDiskSource = mockk<WebDavDiskSource> {
        every { getConfig(userId) } returns WebDavConfig(
            serverUrl = SERVER_URL,
            username = USERNAME,
            password = PASSWORD,
        )
    }

    private val store = WebDavVaultStore(
        json = json,
        authDiskSource = authDiskSource,
        webDavDiskSource = webDavDiskSource,
    )

    @Test
    fun `read returns the document stored on the WebDAV server`() = runTest {
        assumeTrue(isServerReachable(), "The local WebDAV test server is not running")

        val document = store.read().getOrThrow()

        assertTrue(document.ciphers.isNotEmpty() || document.folders.isNotEmpty() || document.account != null)
    }

    @Test
    fun `modify writes the document and a subsequent read returns it`() = runTest {
        assumeTrue(isServerReachable(), "The local WebDAV test server is not running")

        val original = store.read().getOrThrow()
        val marker = "android-it-" + System.currentTimeMillis()

        try {
            val updated = original.copy(
                account = WebDavAccountKeysJson(
                    publicKey = marker,
                    encryptedPrivateKey = "encrypted-private-key",
                    encryptedUserKey = "encrypted-user-key",
                    kdfIterations = 600_000,
                    createdAt = "2026-01-01T00:00:00Z",
                ),
            )
            val writeResult = store.modify { updated }
            assertTrue(writeResult.isSuccess, "Writing to the WebDAV server failed: ${writeResult}")

            val readBack = store.read().getOrThrow()
            assertEquals(marker, readBack.account?.publicKey)
            assertEquals(original.ciphers.size, readBack.ciphers.size)
            assertEquals(original.folders.size, readBack.folders.size)
        } finally {
            store.modify { original }
        }
    }

    private fun isServerReachable(): Boolean = try {
        val connection = URL(SERVER_URL + "/bitwarden-vault.json")
            .openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.setRequestProperty(
            "Authorization",
            "Basic " + Base64.getEncoder().encodeToString("$USERNAME:$PASSWORD".toByteArray()),
        )
        connection.connectTimeout = 3_000
        connection.readTimeout = 3_000
        val code = connection.responseCode
        connection.disconnect()
        code in 200..299
    } catch (_: Exception) {
        false
    }

    private companion object {
        const val SERVER_URL = "http://127.0.0.1:19090"
        const val USERNAME = "webdav"
        const val PASSWORD = "webdav123"
    }
}
