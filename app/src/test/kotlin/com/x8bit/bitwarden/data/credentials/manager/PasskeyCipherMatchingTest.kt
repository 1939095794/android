package com.x8bit.bitwarden.data.credentials.manager

import com.bitwarden.vault.CipherListView
import com.bitwarden.vault.CipherListViewType
import com.x8bit.bitwarden.data.vault.datasource.sdk.model.createMockCipherListView
import com.x8bit.bitwarden.data.vault.datasource.sdk.model.createMockFido2CredentialListView
import com.x8bit.bitwarden.data.vault.datasource.sdk.model.createMockLoginListView
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID

/**
 * Covers [selectMatchingCipherId] used when a passkey assertion is completed right after the
 * vault was unlocked from the compact unlock sheet (no explicit cipher id in the intent).
 */
class PasskeyCipherMatchingTest {

    @Test
    fun `selectMatchingCipherId matches relying party id ignoring case`() {
        val cipherListViews = listOf(
            createPasskeyCipher(
                number = 1,
                cipherId = "cipher-1",
                rpId = "Example.COM",
                credentialId = UUID_1,
            ),
        )
        assertEquals(
            "cipher-1",
            selectMatchingCipherId(
                cipherListViews = cipherListViews,
                relyingPartyIds = setOf("example.com"),
                allowedCredentialIds = emptyList(),
            ),
        )
    }

    @Test
    fun `selectMatchingCipherId returns null when relying party id does not match`() {
        val cipherListViews = listOf(
            createPasskeyCipher(
                number = 1,
                cipherId = "cipher-1",
                rpId = "example.com",
                credentialId = UUID_1,
            ),
        )
        assertNull(
            selectMatchingCipherId(
                cipherListViews = cipherListViews,
                relyingPartyIds = setOf("other.example.com"),
                allowedCredentialIds = emptyList(),
            ),
        )
    }

    @Test
    fun `selectMatchingCipherId filters by allowCredentials`() {
        val cipherListViews = listOf(
            createPasskeyCipher(
                number = 1,
                cipherId = "cipher-1",
                rpId = "example.com",
                credentialId = UUID_1,
            ),
            createPasskeyCipher(
                number = 2,
                cipherId = "cipher-2",
                rpId = "example.com",
                credentialId = UUID_2,
            ),
        )
        assertEquals(
            "cipher-2",
            selectMatchingCipherId(
                cipherListViews = cipherListViews,
                relyingPartyIds = setOf("example.com"),
                allowedCredentialIds = listOf(base64Url(uuidBytes(UUID_2))),
            ),
        )
    }

    @Test
    fun `selectMatchingCipherId returns null when allowCredentials has no match`() {
        val cipherListViews = listOf(
            createPasskeyCipher(
                number = 1,
                cipherId = "cipher-1",
                rpId = "example.com",
                credentialId = UUID_1,
            ),
        )
        assertNull(
            selectMatchingCipherId(
                cipherListViews = cipherListViews,
                relyingPartyIds = setOf("example.com"),
                allowedCredentialIds = listOf(base64Url(uuidBytes(UUID_2))),
            ),
        )
    }

    @Test
    fun `selectMatchingCipherId ignores deleted ciphers`() {
        val cipherListViews = listOf(
            createPasskeyCipher(
                number = 1,
                cipherId = "cipher-1",
                rpId = "example.com",
                credentialId = UUID_1,
                isDeleted = true,
            ),
        )
        assertNull(
            selectMatchingCipherId(
                cipherListViews = cipherListViews,
                relyingPartyIds = setOf("example.com"),
                allowedCredentialIds = emptyList(),
            ),
        )
    }

    private fun createPasskeyCipher(
        number: Int,
        cipherId: String,
        rpId: String,
        credentialId: String,
        isDeleted: Boolean = false,
    ): CipherListView = createMockCipherListView(
        number = number,
        id = cipherId,
        type = CipherListViewType.Login(
            createMockLoginListView(
                number = number,
                hasFido2 = true,
                fido2Credentials = listOf(
                    createMockFido2CredentialListView(
                        number = number,
                        credentialId = credentialId,
                        rpId = rpId,
                    ),
                ),
            ),
        ),
        isDeleted = isDeleted,
    )

    private fun uuidBytes(uuid: String): ByteArray = UUID.fromString(uuid).let { parsed ->
        ByteBuffer
            .allocate(16)
            .putLong(parsed.mostSignificantBits)
            .putLong(parsed.leastSignificantBits)
            .array()
    }

    private fun base64Url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private companion object {
        const val UUID_1 = "123e4567-e89b-42d3-a456-426614174000"
        const val UUID_2 = "9cf7c4b1-58ce-4d0c-8a36-0d1a3f53c2b7"
    }
}
