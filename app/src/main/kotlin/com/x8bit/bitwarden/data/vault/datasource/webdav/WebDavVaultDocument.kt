package com.x8bit.bitwarden.data.vault.datasource.webdav

import com.bitwarden.network.model.SyncResponseJson
import kotlinx.serialization.Serializable

/**
 * A single document stored on the WebDAV server that contains all the vault data for the currently
 * logged in user.
 *
 * @property folders The folders stored on the WebDAV server.
 * @property ciphers The ciphers stored on the WebDAV server.
 * @property account The account key material, stored on the server so that a later login (or
 * another device) can unwrap the user key instead of generating a new one. This is the equivalent
 * of the encrypted user key that a Bitwarden server keeps for an account.
 */
@Serializable
data class WebDavVaultDocument(
    val folders: List<SyncResponseJson.Folder> = emptyList(),
    val ciphers: List<SyncResponseJson.Cipher> = emptyList(),
    val account: WebDavAccountKeysJson? = null,
)

/**
 * The account key material persisted inside [WebDavVaultDocument].
 *
 * @property publicKey The base64 encoded public key of the account.
 * @property encryptedPrivateKey The encrypted private key of the account.
 * @property encryptedUserKey The user key, wrapped with the master key.
 * @property kdfIterations The number of PBKDF2 iterations used to derive the master key.
 * @property createdAt ISO timestamp of the first login, reused as the profile creation date.
 */
@Serializable
data class WebDavAccountKeysJson(
    val publicKey: String,
    val encryptedPrivateKey: String,
    val encryptedUserKey: String,
    val kdfIterations: Int,
    val createdAt: String? = null,
)
