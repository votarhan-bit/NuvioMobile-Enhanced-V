package com.nuvio.app.features.downloads

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.nuvio.app.core.deeplink.buildDownloadsDeepLinkUrl
import com.nuvio.app.features.settings.AppIconPlatform
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.getString

internal actual object DownloadsLiveStatusPlatform {
    private const val channelId = "downloads_live_status"
    private const val notificationsPrefName = "nuvio_download_live_notifications"
    private const val trackedDownloadIdsKey = "tracked_download_ids"
    private const val progressUpdateThrottleMs = 750L

    private var appContext: Context? = null
    private val lastRenderStateById = mutableMapOf<String, RenderState>()
    private val lastNotifyAtById = mutableMapOf<String, Long>()
    private val lastNotifyPercentById = mutableMapOf<String, Int>()
    private val lastNotifyStatusById = mutableMapOf<String, DownloadStatus>()

    fun initialize(context: Context) {
        appContext = context.applicationContext
        ensureNotificationChannel()
    }

    actual fun onItemsChanged(items: List<DownloadItem>) {
        val context = appContext ?: return
        if (!canPostNotifications(context)) return

        val manager = NotificationManagerCompat.from(context)
        val trackedBefore = preferences(context)
            .getStringSet(trackedDownloadIdsKey, emptySet())
            .orEmpty()
            .toMutableSet()

        val activeItems = items.filter { item ->
            item.status == DownloadStatus.Downloading ||
                item.status == DownloadStatus.Paused ||
                item.status == DownloadStatus.Failed
        }
        val managedIds = DownloadsPlatformDownloader.managedTransfers().map { it.item.id }.toSet()

        val trackedNow = managedIds.toMutableSet()
        activeItems.filterNot { it.id in managedIds }.forEach { item ->
            val renderState = RenderState(
                status = item.status,
                progressPercent = progressPercent(item),
                downloadedBucket = item.downloadedBytes / (512L * 1024L),
                totalBytes = item.totalBytes,
                errorMessage = item.errorMessage,
            )

            val existingState = lastRenderStateById[item.id]
            if (existingState == renderState) {
                trackedNow += item.id
                return@forEach
            }

            manager.notify(notificationId(item.id), buildNotification(context, item))
            lastRenderStateById[item.id] = renderState
            trackedNow += item.id
        }

        val staleIds = trackedBefore - trackedNow
        staleIds.forEach { downloadId ->
            manager.cancel(notificationId(downloadId))
            clearTracking(downloadId)
        }

        preferences(context)
            .edit()
            .putStringSet(trackedDownloadIdsKey, trackedNow)
            .apply()
    }

    internal fun notifyTransfer(item: DownloadItem) {
        val context = appContext ?: return
        if (!canPostNotifications(context)) return
        val manager = NotificationManagerCompat.from(context)

        if (item.status == DownloadStatus.Completed) {
            manager.cancel(notificationId(item.id))
            clearTracking(item.id)
            manager.notify(notificationId("inactive:${item.id}"), buildNotification(context, item))
            return
        }

        val active = item.status == DownloadStatus.Downloading
        if (active) {
            val percent = progressPercent(item)
            val now = SystemClock.elapsedRealtime()
            val lastStatus = lastNotifyStatusById[item.id]
            val lastPercent = lastNotifyPercentById[item.id]
            val lastTime = lastNotifyAtById[item.id] ?: 0L
            if (lastStatus == item.status && lastPercent == percent && (now - lastTime) < progressUpdateThrottleMs) {
                return
            }
            lastNotifyStatusById[item.id] = item.status
            lastNotifyPercentById[item.id] = percent
            lastNotifyAtById[item.id] = now
        } else {
            lastNotifyStatusById[item.id] = item.status
            lastNotifyPercentById.remove(item.id)
            lastNotifyAtById.remove(item.id)
        }

        manager.cancel(notificationId(if (active) "inactive:${item.id}" else item.id))
        manager.notify(notificationId(if (active) item.id else "inactive:${item.id}"), buildNotification(context, item))
    }

    internal fun removeNotification(downloadId: String) {
        val context = appContext ?: return
        clearTracking(downloadId)
        NotificationManagerCompat.from(context).apply {
            cancel(notificationId(downloadId))
            cancel(notificationId("inactive:$downloadId"))
        }
    }

    internal fun buildNotification(context: Context, item: DownloadItem): android.app.Notification {
        val subtitle = buildSubtitle(item)
        val launchIntent = Intent().apply {
            component = AppIconPlatform.currentLauncherComponent(context)
            action = Intent.ACTION_VIEW
            data = android.net.Uri.parse(buildDownloadsDeepLinkUrl())
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val launchPendingIntent = PendingIntent.getActivity(
            context,
            notificationId(item.id),
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notificationBuilder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(com.nuvio.app.R.drawable.ic_notification_small)
            .setContentTitle(item.title)
            .setContentText(subtitle)
            .setStyle(NotificationCompat.BigTextStyle().bigText(subtitle))
            .setOnlyAlertOnce(true)
            .setContentIntent(launchPendingIntent)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)

        when (item.status) {
            DownloadStatus.Downloading -> {
                notificationBuilder
                    .setOngoing(true)
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .addAction(
                        0,
                        runBlocking { getString(Res.string.compose_action_pause) },
                        buildActionPendingIntent(
                            context = context,
                            action = DownloadsNotificationActionReceiver.actionPause,
                            downloadId = item.id,
                            fileName = item.fileName,
                        ),
                    )

                val progress = progressPercent(item)
                if (progress >= 0) {
                    notificationBuilder
                        .setSubText("$progress%")
                        .setProgress(100, progress, false)
                } else {
                    notificationBuilder.setProgress(100, 0, true)
                }
            }

            DownloadStatus.Completed -> {
                notificationBuilder
                    .setOngoing(false)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                    .setProgress(0, 0, false)
            }

            DownloadStatus.Paused,
            DownloadStatus.Failed,
            DownloadStatus.Queued,
            -> {
                notificationBuilder
                    .setOngoing(false)
                    .setAutoCancel(false)
                    .setPriority(
                        if (item.status == DownloadStatus.Failed) {
                            NotificationCompat.PRIORITY_DEFAULT
                        } else {
                            NotificationCompat.PRIORITY_LOW
                        },
                    )
                    .setProgress(0, 0, false)
                    .addAction(
                        0,
                        runBlocking { getString(Res.string.action_resume) },
                        buildActionPendingIntent(
                            context = context,
                            action = DownloadsNotificationActionReceiver.actionResume,
                            downloadId = item.id,
                            fileName = item.fileName,
                        ),
                    )
            }
        }

        return notificationBuilder.build()
    }

    private fun buildSubtitle(item: DownloadItem): String {
        val detail = item.displaySubtitle
        return when (item.status) {
            DownloadStatus.Downloading -> {
                val downloaded = formatBytes(item.downloadedBytes)
                val total = item.totalBytes?.let(::formatBytes)
                val baseText = if (total != null) {
                    runBlocking { getString(Res.string.downloads_live_downloading_with_total, detail, downloaded, total) }
                } else {
                    runBlocking { getString(Res.string.downloads_live_downloading, detail, downloaded) }
                
