package com.x8bit.bitwarden.data.platform.datasource.disk.model

/**
 * The configuration of the WebDAV server that a user is logged in to.
 *
 * @property serverUrl The base URL of the WebDAV server.
 * @property username The username used to authenticate against the WebDAV server.
 * @property password The password used to authenticate against the WebDAV server.
 */
data class WebDavConfig(
    val serverUrl: String,
    val username: String,
    val password: String,
)

/**
 * The account keys that were derived locally when logging in through a WebDAV server.
 *
 * These are needed to build a sync response for the locally generated account, since there is no
 * Bitwarden server that could return them.
 *
 * @property publicKey The base64 encoded public key of the account.
 * @property encryptedPrivateKey The encrypted private key of the account.
 * @property encryptedUserKey The encrypted user key of the account.
 * @property kdfIterations The number of PBKDF2 iterations used to derive the master key.
 */
data class WebDavAccountData(
    val publicKey: String,
    val encryptedPrivateKey: String,
    val encryptedUserKey: String,
    val kdfIterations: Int,
)
