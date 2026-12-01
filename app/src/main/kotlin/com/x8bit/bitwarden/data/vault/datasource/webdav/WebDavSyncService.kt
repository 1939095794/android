package com.x8bit.bitwarden.data.vault.datasource.webdav

import com.bitwarden.core.data.util.asFailure
import com.bitwarden.core.data.util.asSuccess
import com.bitwarden.core.data.util.flatMap
import com.bitwarden.network.model.AccountKeysJson
import com.bitwarden.network.model.SyncResponseJson
import com.bitwarden.network.service.SyncService
import com.x8bit.bitwarden.data.auth.datasource.disk.AuthDiskSource
import com.x8bit.bitwarden.data.platform.datasource.disk.WebDavDiskSource
import java.io.IOException
import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A [SyncService] that builds the sync response from the [WebDavVaultDocument] stored on the
 * user's WebDAV server.
 */
@Suppress("DEPRECATION")
@Singleton
class WebDavSyncService @Inject constructor(
    private val authDiskSource: AuthDiskSource,
    private val clock: Clock,
    private val store: WebDavVaultStore,
    private val webDavDiskSource: WebDavDiskSource,
) : SyncService {

    override suspend fun sync(): Result<SyncResponseJson> {
        val userId = authDiskSource.userState?.activeUserId
            ?: return IOException("There is no active user to sync.").asFailure()
        return store
            .read()
            .flatMap { document ->
                buildProfile(userId = userId).map { profile ->
                    SyncResponseJson(
                        folders = document.folders,
                        collections = emptyList(),
                        profile = profile,
                        ciphers = document.ciphers,
                        legacyPolicies = emptyList(),
                        newPolicies = emptyList(),
                        domains = null,
                        sends = null,
                        userDecryption = null,
                    )
                }
            }
    }

    override suspend fun getAccountRevisionDateMillis(): Result<Long> = clock.millis().asSuccess()

    private fun buildProfile(userId: String): Result<SyncResponseJson.Profile> {
        val accountData = webDavDiskSource.getAccountData(userId = userId)
            ?: return IOException("No WebDAV account data is stored for the active user.")
                .asFailure()
        val config = webDavDiskSource.getConfig(userId = userId)
        return SyncResponseJson.Profile(
            providerOrganizations = null,
            isPremiumFromOrganization = false,
            shouldForcePasswordReset = false,
            avatarColor = null,
            isEmailVerified = true,
            isTwoFactorEnabled = false,
            privateKey = accountData.encryptedPrivateKey,
            accountKeys = AccountKeysJson(
                signatureKeyPair = null,
                publicKeyEncryptionKeyPair = AccountKeysJson.PublicKeyEncryptionKeyPair(
                    wrappedPrivateKey = accountData.encryptedPrivateKey,
                    publicKey = accountData.publicKey,
                    signedPublicKey = null,
                ),
                securityState = null,
            ),
            isPremium = true,
            culture = null,
            name = null,
            legacyOrganizations = null,
            newOrganizations = null,
            shouldUseKeyConnector = false,
            id = userId,
            masterPasswordHint = null,
            email = config?.username,
            key = accountData.encryptedUserKey,
            securityStamp = null,
            providers = null,
            creationDate = clock.instant(),
        )
            .asSuccess()
    }
}
