package com.x8bit.bitwarden.data.platform.datasource.disk

import android.content.SharedPreferences
import com.bitwarden.data.datasource.disk.BaseDiskSource
import com.x8bit.bitwarden.data.platform.datasource.disk.model.WebDavAccountData
import com.x8bit.bitwarden.data.platform.datasource.disk.model.WebDavConfig

private const val WEB_DAV_SERVER_URL_KEY = "webDavServerUrl"
private const val WEB_DAV_USERNAME_KEY = "webDavUsername"
private const val WEB_DAV_PASSWORD_KEY = "webDavPassword"
private const val WEB_DAV_PUBLIC_KEY_KEY = "webDavPublicKey"
private const val WEB_DAV_ENCRYPTED_PRIVATE_KEY_KEY = "webDavEncryptedPrivateKey"
private const val WEB_DAV_ENCRYPTED_USER_KEY_KEY = "webDavEncryptedUserKey"
private const val WEB_DAV_KDF_ITERATIONS_KEY = "webDavKdfIterations"
private const val WEB_DAV_PENDING_SERVER_URL_KEY = "webDavPendingServerUrl"
private const val WEB_DAV_PENDING_USERNAME_KEY = "webDavPendingUsername"
private const val WEB_DAV_PENDING_PASSWORD_KEY = "webDavPendingPassword"

/**
 * Primary implementation of [WebDavDiskSource].
 */
class WebDavDiskSourceImpl(
    sharedPreferences: SharedPreferences,
) : BaseDiskSource(sharedPreferences = sharedPreferences),
    WebDavDiskSource {
    override fun getConfig(userId: String): WebDavConfig? {
        val serverUrl = getString(WEB_DAV_SERVER_URL_KEY.appendIdentifier(userId)) ?: return null
        val username = getString(WEB_DAV_USERNAME_KEY.appendIdentifier(userId)) ?: return null
        val password = getString(WEB_DAV_PASSWORD_KEY.appendIdentifier(userId)) ?: return null
        return WebDavConfig(
            serverUrl = serverUrl,
            username = username,
            password = password,
        )
    }

    override fun storeConfig(userId: String, config: WebDavConfig?) {
        putString(
            key = WEB_DAV_SERVER_URL_KEY.appendIdentifier(userId),
            value = config?.serverUrl,
        )
        putString(
            key = WEB_DAV_USERNAME_KEY.appendIdentifier(userId),
            value = config?.username,
        )
        putString(
            key = WEB_DAV_PASSWORD_KEY.appendIdentifier(userId),
            value = config?.password,
        )
    }

    override fun getAccountData(userId: String): WebDavAccountData? {
        val publicKey = getString(WEB_DAV_PUBLIC_KEY_KEY.appendIdentifier(userId)) ?: return null
        val encryptedPrivateKey = getString(
            WEB_DAV_ENCRYPTED_PRIVATE_KEY_KEY.appendIdentifier(userId),
        ) ?: return null
        val encryptedUserKey = getString(
            WEB_DAV_ENCRYPTED_USER_KEY_KEY.appendIdentifier(userId),
        ) ?: return null
        return WebDavAccountData(
            publicKey = publicKey,
            encryptedPrivateKey = encryptedPrivateKey,
            encryptedUserKey = encryptedUserKey,
            kdfIterations = getInt(WEB_DAV_KDF_ITERATIONS_KEY.appendIdentifier(userId)) ?: 0,
        )
    }

    override fun storeAccountData(userId: String, accountData: WebDavAccountData?) {
        putString(
            key = WEB_DAV_PUBLIC_KEY_KEY.appendIdentifier(userId),
            value = accountData?.publicKey,
        )
        putString(
            key = WEB_DAV_ENCRYPTED_PRIVATE_KEY_KEY.appendIdentifier(userId),
            value = accountData?.encryptedPrivateKey,
        )
        putString(
            key = WEB_DAV_ENCRYPTED_USER_KEY_KEY.appendIdentifier(userId),
            value = accountData?.encryptedUserKey,
        )
        putInt(
            key = WEB_DAV_KDF_ITERATIONS_KEY.appendIdentifier(userId),
            value = accountData?.kdfIterations,
        )
    }

    override fun getPendingConfig(): WebDavConfig? {
        val serverUrl = getString(WEB_DAV_PENDING_SERVER_URL_KEY) ?: return null
        val username = getString(WEB_DAV_PENDING_USERNAME_KEY) ?: return null
        val password = getString(WEB_DAV_PENDING_PASSWORD_KEY) ?: return null
        return WebDavConfig(
            serverUrl = serverUrl,
            username = username,
            password = password,
        )
    }

    override fun storePendingConfig(config: WebDavConfig?) {
        putString(key = WEB_DAV_PENDING_SERVER_URL_KEY, value = config?.serverUrl)
        putString(key = WEB_DAV_PENDING_USERNAME_KEY, value = config?.username)
        putString(key = WEB_DAV_PENDING_PASSWORD_KEY, value = config?.password)
    }

    override fun clearData(userId: String) {
        storeConfig(userId = userId, config = null)
        storeAccountData(userId = userId, accountData = null)
    }
}
