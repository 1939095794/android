package com.x8bit.bitwarden.data.platform.manager.update

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Manages the WebDAV build's "check GitHub release for a newer build / download / install" flow.
 *
 * All network failures are swallowed by the implementation so that a flaky release endpoint
 * never affects the app's main flow: [checkForUpdate] simply returns `null` on any failure.
 */
interface UpdateManager {
    /**
     * Fetches `android-version.json` from the release and compares its `buildNumber` with the
     * value baked into this APK. Returns the update metadata when a newer build exists,
     * `null` otherwise (including on any network/parse failure).
     */
    suspend fun checkForUpdate(): AppUpdateInfo?

    /**
     * Probes the configured mirror prefixes, downloads the APK through the fastest working
     * route (using segmented / resumable downloads with a dedicated, timeout-safe client),
     * verifies its SHA-256 and, when the "install unknown apps" permission is granted,
     * starts the package installer.
     *
     * Progress is reported through [onProgress] and mirrored to [UpdateProgressManager] so a
     * foreground worker and the UI can observe the same download.
     *
     * Never installs a file whose checksum does not match the metadata.
     */
    suspend fun downloadAndInstall(
        info: AppUpdateInfo,
        onProgress: (DownloadProgress) -> Unit = {},
    ): UpdateInstallResult

    /**
     * Enqueues a background (WorkManager) download for [info]. The UI observes progress and the
     * final [UpdateInstallResult] through [UpdateProgressManager].
     */
    fun enqueueBackgroundDownload(info: AppUpdateInfo)

    /**
     * Cancels any queued/running background download.
     */
    fun cancelBackgroundDownload()

    /**
     * Retries installing an APK that was already downloaded and verified by
     * [downloadAndInstall] (used after the user grants the install permission in Settings).
     */
    fun installPendingApk(): UpdateInstallResult

    /**
     * Whether the "install unknown apps" permission is currently granted for this app.
     */
    fun canRequestPackageInstalls(): Boolean
}

/**
 * Snapshot of an in-progress APK download.
 *
 * @property bytesDownloaded number of bytes written so far.
 * @property totalBytes expected total size (from `android-version.json`), or `-1` if unknown.
 * @property percent progress percentage in `0..100`.
 */
data class DownloadProgress(
    val bytesDownloaded: Long,
    val totalBytes: Long,
    val percent: Int,
)

/**
 * Metadata for an available update, derived from `android-version.json` plus the resolved asset.
 */
data class AppUpdateInfo(
    val buildNumber: Int,
    val versionName: String,
    val notes: String,
    val assetName: String,
    val sha256: String,
    val size: Long,
)

/**
 * Result of a download-and-install attempt.
 */
sealed class UpdateInstallResult {
    /** The APK was downloaded, verified and handed to the system installer. */
    data object Success : UpdateInstallResult()

    /**
     * The APK was downloaded and verified, but the "install unknown apps" permission is not
     * granted yet. The UI should open `ACTION_MANAGE_UNKNOWN_APP_SOURCES`, then call
     * [UpdateManager.installPendingApk] once the user returns.
     */
    data object NeedInstallPermission : UpdateInstallResult()

    /** The update could not be downloaded, verified or installed; [message] is user-facing. */
    data class Failure(val message: String) : UpdateInstallResult()
}

/** Wire format of `android-version.json` (see WEBDAV_AUTOUPDATE_SPEC.md section 2). */
@Serializable
data class AndroidVersionJson(
    @SerialName("schemaVersion") val schemaVersion: Int = 1,
    @SerialName("product") val product: String = "android",
    @SerialName("buildNumber") val buildNumber: Int = 0,
    @SerialName("versionName") val versionName: String = "",
    @SerialName("publishedAt") val publishedAt: String? = null,
    @SerialName("commit") val commit: String? = null,
    @SerialName("assets") val assets: List<AndroidVersionAsset> = emptyList(),
    @SerialName("notes") val notes: String? = null,
)

/** A single downloadable asset entry inside `android-version.json`. */
@Serializable
data class AndroidVersionAsset(
    @SerialName("name") val name: String,
    @SerialName("sha256") val sha256: String,
    @SerialName("size") val size: Long = 0L,
)
