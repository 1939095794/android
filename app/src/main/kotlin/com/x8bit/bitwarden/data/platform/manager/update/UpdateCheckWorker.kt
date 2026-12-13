package com.x8bit.bitwarden.data.platform.manager.update

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.graphics.Color
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.bitwarden.core.util.toPendingIntentMutabilityFlag
import com.bitwarden.ui.platform.resource.BitwardenDrawable
import com.bitwarden.ui.platform.resource.BitwardenString
import com.x8bit.bitwarden.BitwardenApplication
import timber.log.Timber

/**
 * Periodically checks GitHub for a newer WebDAV build and posts a notification when one is
 * available. There is no HiltWorkerFactory / hilt-work dependency in this project, so the
 * [UpdateManager] is obtained from the [BitwardenApplication] singleton injected at startup.
 * As a [CoroutineWorker], `doWork` is already suspended, so no `runBlocking` is needed.
 */
class UpdateCheckWorker(
    context: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(context, workerParams) {

    @SuppressLint("MissingPermission")
    override suspend fun doWork(): Result = try {
        val manager = (applicationContext as? BitwardenApplication)?.updateManager
        if (manager == null) {
            Timber.w("UpdateCheckWorker: UpdateManager unavailable")
            return Result.success()
        }

        val info = manager.checkForUpdate()
        if (info == null) {
            Timber.d("UpdateCheckWorker: no update available")
            return Result.success()
        }

        postNotification(info)
        Result.success()
    } catch (e: Exception) {
        // A failed background check must never surface as an error to the user.
        Timber.w(e, "UpdateCheckWorker failed")
        Result.success()
    }

    @SuppressLint("MissingPermission")
    private fun postNotification(info: AppUpdateInfo) {
        val notificationManager = NotificationManagerCompat.from(applicationContext)
        notificationManager.createNotificationChannel(
            NotificationChannelCompat
                .Builder(
                    NOTIFICATION_CHANNEL_ID,
                    NotificationManagerCompat.IMPORTANCE_DEFAULT,
                )
                .setName(applicationContext.getString(BitwardenString.webdav_update_channel_name))
                .build(),
        )
        if (!notificationManager.areNotificationsEnabled() ||
            notificationManager.getNotificationChannelCompat(NOTIFICATION_CHANNEL_ID)?.importance ==
            NotificationManagerCompat.IMPORTANCE_NONE
        ) {
            return
        }

        // Tapping the notification opens the release page in the browser; the user can then
        // open the app's Settings -> Check for update entry to install.
        val contentIntent = PendingIntent.getActivity(
            applicationContext,
            NOTIFICATION_REQUEST_CODE,
            Intent(Intent.ACTION_VIEW, Uri.parse(RELEASE_URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT.toPendingIntentMutabilityFlag(),
        )
        val text = applicationContext.getString(
            BitwardenString.webdav_update_notification_text,
            info.versionName,
        )
        val builder = NotificationCompat.Builder(applicationContext, NOTIFICATION_CHANNEL_ID)
            .setContentTitle(applicationContext.getString(BitwardenString.webdav_update_available))
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setSmallIcon(BitwardenDrawable.ic_notification)
            .setColor(Color.White.value.toInt())
            .setAutoCancel(true)
            .setTimeoutAfter(NOTIFICATION_TIMEOUT_MILLIS)

        notificationManager.notify(NOTIFICATION_ID, builder.build())
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "webdav_update_check"
        private const val RELEASE_URL =
            "https://github.com/1939095794/android/releases/tag/webdav-latest"
        private const val NOTIFICATION_CHANNEL_ID = "webdav_update_channel"
        private const val NOTIFICATION_ID = 2_6072_023
        private const val NOTIFICATION_REQUEST_CODE = 2_6072_023
        private const val NOTIFICATION_TIMEOUT_MILLIS = 15L * 60L * 1_000L

        /** Enqueues the 24h periodic check; safe to call on every app start. */
        fun enqueue(context: Context) {
            try {
                val request = androidx.work.PeriodicWorkRequestBuilder<UpdateCheckWorker>(
                    1,
                    java.util.concurrent.TimeUnit.DAYS,
                ).build()
                androidx.work.WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    UNIQUE_WORK_NAME,
                    androidx.work.ExistingPeriodicWorkPolicy.KEEP,
                    request,
                )
            } catch (e: Exception) {
                Timber.w(e, "Failed to enqueue update check worker")
            }
        }
    }
}
