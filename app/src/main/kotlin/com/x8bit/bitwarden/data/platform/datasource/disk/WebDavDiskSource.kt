package com.x8bit.bitwarden.data.platform.datasource.disk

import com.x8bit.bitwarden.data.platform.datasource.disk.model.WebDavAccountData
import com.x8bit.bitwarden.data.platform.datasource.disk.model.WebDavConfig

/**
 * Primary access point for the WebDAV server configuration and the locally generated account keys
 * of a WebDAV user.
 */
interface WebDavDiskSource {
    /**
     * Retrieves the stored WebDAV server configuration for the given [userId], or null if the user
     * did not log in through a WebDAV server.
     */
    fun getConfig(userId: String): WebDavConfig?

    /**
     * Stores the WebDAV server configuration for the given [userId], or clears it when [config]
     * is null.
     */
    fun storeConfig(userId: String, config: WebDavConfig?)

    /**
     * Retrieves the locally generated account keys for the given [userId], or null if the user did
     * not log in through a WebDAV server.
     */
    fun getAccountData(userId: String): WebDavAccountData?

    /**
     * Stores the locally generated account keys for the given [userId], or clears them when
     * [accountData] is null.
     */
    fun storeAccountData(userId: String, accountData: WebDavAccountData?)

    /**
     * Retrieves the WebDAV server configuration that was entered on the self-hosted environment
     * screen but has not resulted in a logged in account yet, or null if none was entered.
     *
     * This is what marks the app as running in "WebDAV mode": the login and registration screens
     * use it to decide whether a real Bitwarden server should be contacted at all.
     */
    fun getPendingConfig(): WebDavConfig?

    /**
     * Stores or clears the WebDAV server configuration entered on the self-hosted environment
     * screen before an account exists.
     */
    fun storePendingConfig(config: WebDavConfig?)

    /**
     * Clears all the WebDAV related data for the given [userId].
     */
    fun clearData(userId: String)
}
