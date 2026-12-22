package com.x8bit.bitwarden.data.platform.manager.update

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
import androidx.compose.ui.graphics.Color
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.bitwarden.core.util.toPendingIntentMutabilityFlag
import com.bitwarden.ui.platform.resource.BitwardenDrawable
import com.bitwarden.ui.platform.resource.BitwardenString
import com.x8bit.bitwarden.BitwardenApplication
import timber.log.Timber

/**
 * Foreground [CoroutineWorker] that performs the WebDAV APK download in the background so the OS
 * keeps the process alive for the whole transfer. Progress and the terminal result are mirrored to
 * [UpdateProgressManager]; a notification with the completion state is posted through the same
 * `webdav_update_channel` used by [UpdateCheckWorker].
 *
 * There is no HiltWorkerFactory in this project, so [UpdateManager] is obtained from the
 * [BitwardenApplication] singleton, exactly like [UpdateCheckWorker].
 */
class UpdateDownloadWorker(
    context: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(context, workerParams) {

    @SuppressLint("MissingPermission")
    override suspend fun doWork(): Result = try {
        val manager = (applicationContext as? BitwardenApplication)?.updateManager
        if (manager == null) {
            Timber.w("UpdateDownloadWorker: UpdateManager unavailable")
            return Result.success()
        }

        val info = inputData.toAppUpdateInfo()
        if (info == null) {
            Timber.w("UpdateDownloadWorker: invalid input data")
            return Result.success()
        }

        try {
            setForeground(createForegroundInfo(0))
        } catch (e: Exception) {
            // A foreground-service start failure (e.g. missing notification permission) must not
            // abort the download itself; the work continues as a plain background task.
            Timber.w(e, "Failed to enter foreground; continuing background download")
        }

        val result = manager.downloadAndInstall(
            info = info,
            onProgress = { progress ->
                try {
                    setForegroundAsync(createForegroundInfo(progress.percent))
                } catch (e: Exception) {
                    Timber.d(e, "Failed to update foreground notification")
                }
            },
        )
        postCompletionNotification(result, info.versionName)

        // A failed download is not retried by WorkManager: the failure is surfaced to the UI via
        // UpdateProgressManager and the user can retry from Settings.
        Result.success()
    } catch (e: Exception) {
        Timber.w(e, "UpdateDownloadWorker failed")
        Result.success()
    }

    @SuppressLint("MissingPermission")
    private fun createForegroundInfo(percent: Int): ForegroundInfo {
        createChannel()
        val notification = NotificationCompat.Builder(applicationContext, NOTIFICATION_CHANNEL_ID)
            .setContentTitle(
                applicationContext.getString(BitwardenString.webdav_downloading_update),
            )
            .setContentText(
                applicationContext.getString(
                    BitwardenString.webdav_download_progress,
                    percent,
                ),
            )
            .setSmallIcon(BitwardenDrawable.ic_notification)
            .setColor(Color.White.value.toInt())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, percent, false)
            .setContentIntent(openAppPendingIntent())
            .build()
        return ForegroundInfo(NOTIFICATION_ID, notification, FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    @SuppressLint("MissingPermission")
    private fun postCompletionNotification(result: UpdateInstallResult, versionName: String) {
        val notificationManager = NotificationManagerCompat.from(applicationContext)
        if (!notificationManager.areNotificationsEnabled()) {
            Timber.d("Notifications disabled; skipping completion notification")
            return
        }
        val text = when (result) {
            is UpdateInstallResult.Success -> applicationContext.getString(
                BitwardenString.webdav_download_complete,
                versionName,
            )

            is UpdateInstallResult.NeedInstallPermission -> applicationContext.getString(
                BitwardenString.webdav_update_install_permission_needed,
            )

            is UpdateInstallResult.Failure -> applicationContext.getString(
                BitwardenString.webdav_update_install_failed,
            )
        }
        val notification = NotificationCompat.Builder(applicationContext, NOTIFICATION_CHANNEL_ID)
            .setContentTitle(applicationContext.getString(BitwardenString.webdav_update_available))
            .setContentText(text)
            .setSmallIcon(BitwardenDrawable.ic_notification)
            .setColor(Color.White.value.toInt())
            .setAutoCancel(true)
            .setContentIntent(openAppPendingIntent())
            .build()
        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    @SuppressLint("MissingPermission")
    private fun createChannel() {
        NotificationManagerCompat.from(applicationContext).createNotificationChannel(
            NotificationChannelCompat
                .Builder(NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(applicationContext.getString(BitwardenString.webdav_update_channel_name))
                .build(),
        )
    }

    private fun openAppPendingIntent(): PendingIntent {
        val intent = applicationContext.packageManager
            .getLaunchIntentForPackage(applicationContext.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(
            applicationContext,
            NOTIFICATION_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT.toPendingIntentMutabilityFlag(),
        )
    }

    private fun Data.toAppUpdateInfo(): AppUpdateInfo? {
        val buildNumber = getInt(KEY_BUILD_NUMBER, -1)
        val assetName = getString(KEY_ASSET_NAME)
        val sha256 = getString(KEY_SHA256)
        if (buildNumber < 0 || assetName.isNullOrBlank() || sha256.isNullOrBlank()) {
            return null
        }
        return AppUpdateInfo(
            buildNumber = buildNumber,
            versionName = getString(KEY_VERSION_NAME).orEmpty(),
            notes = getString(KEY_NOTES).orEmpty(),
            assetName = assetName,
            sha256 = sha256,
            size = getLong(KEY_SIZE, -1L),
        )
    }

    companion object {
        /** Unique work name shared with [UpdateManagerImpl.enqueueBackgroundDownload]. */
        const val UNIQUE_WORK_NAME = "webdav_update_download"

        const val KEY_BUILD_NUMBER = "buildNumber"
        const val KEY_VERSION_NAME = "versionName"
        const val KEY_NOTES = "notes"
        const val KEY_ASSET_NAME = "assetName"
        const val KEY_SHA256 = "sha256"
        const val KEY_SIZE = "size"

        private const val NOTIFICATION_CHANNEL_ID = "webdav_update_channel"
        private const val NOTIFICATION_ID = 2_6072_024
        private const val NOTIFICATION_REQUEST_CODE = 2_6072_024

        /** Helper used by [UpdateManagerImpl] to build the worker input. */
        fun inputDataFor(info: AppUpdateInfo): Data = workDataOf(
            KEY_BUILD_NUMBER to info.buildNumber,
            KEY_VERSION_NAME to info.versionName,
            KEY_NOTES to info.notes,
            KEY_ASSET_NAME to info.assetName,
            KEY_SHA256 to info.sha256,
            KEY_SIZE to info.size,
        )
    }
}
