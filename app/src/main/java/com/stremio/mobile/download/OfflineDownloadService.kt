package com.stremio.mobile.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.stremio.mobile.MainActivity
import com.stremio.mobile.MainApplication
import com.stremio.mobile.data.model.DownloadStatus
import com.stremio.mobile.data.model.formatBytesHuman
import com.stremio.mobile.data.model.formatEtaHuman
import com.stremio.mobile.data.model.formatSpeedHuman

class OfflineDownloadService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    private val queueManager: DownloadQueueManager
        get() = (application as MainApplication).container.downloadQueueManager

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        queueManager.setNotificationUpdateListener {
            updateOrStopNotification()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE_ALL -> {
                queueManager.pauseAllDownloads()
            }
            ACTION_RESUME_ALL -> {
                queueManager.resumeAllDownloads()
            }
            ACTION_PAUSE_ITEM -> {
                intent.getStringExtra(EXTRA_VIDEO_ID)?.let { queueManager.pauseDownload(it) }
            }
            ACTION_CANCEL_ITEM -> {
                intent.getStringExtra(EXTRA_VIDEO_ID)?.let { queueManager.deleteDownload(it) }
            }
        }
        updateOrStopNotification()
        return START_STICKY
    }

    override fun onDestroy() {
        queueManager.setNotificationUpdateListener(null)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun updateOrStopNotification() {
        val allItems = queueManager.downloadsFlow.value
        val activeItems = allItems.filter { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.QUEUED }

        if (activeItems.isEmpty()) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        val primary = activeItems.firstOrNull { it.status == DownloadStatus.DOWNLOADING } ?: activeItems.first()
        val title = if (activeItems.size == 1) {
            primary.displayFullTitle
        } else {
            "${primary.displayFullTitle} (+${activeItems.size - 1} more)"
        }

        val totalSpeed = activeItems.sumOf { it.downloadSpeedBps }
        val subtitle = if (primary.status == DownloadStatus.DOWNLOADING) {
            buildString {
                append("${primary.progressPercent}%")
                if (primary.totalBytes > 0L) {
                    append(" • ${formatBytesHuman(primary.downloadedBytes)} / ${formatBytesHuman(primary.totalBytes)}")
                } else if (primary.downloadedBytes > 0L) {
                    append(" • ${formatBytesHuman(primary.downloadedBytes)}")
                }
                if (totalSpeed > 0L) {
                    append(" • ${formatSpeedHuman(totalSpeed)}")
                }
                if (primary.etaSeconds >= 0L) {
                    append(" • ${formatEtaHuman(primary.etaSeconds)}")
                }
            }
        } else {
            primary.errorReason ?: "Queued for offline download…"
        }

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val pauseIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, OfflineDownloadService::class.java).apply {
                action = ACTION_PAUSE_ALL
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val cancelIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, OfflineDownloadService::class.java).apply {
                action = ACTION_CANCEL_ITEM
                putExtra(EXTRA_VIDEO_ID, primary.videoId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .setProgress(
                100,
                primary.progressPercent,
                primary.totalBytes <= 0L && primary.downloadedBytes <= 0L,
            )
            .addAction(android.R.drawable.ic_media_pause, "Pause", pauseIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelIntent)
            .build()

        runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, foregroundServiceType())
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Offline Video Downloads",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Shows progress for movies and episodes downloading for offline viewing"
        }
        manager.createNotificationChannel(channel)
    }

    private fun foregroundServiceType(): Int {
        return if (Build.VERSION.SDK_INT >= 29) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
    }

    companion object {
        const val ACTION_PAUSE_ALL = "com.stremio.mobile.download.ACTION_PAUSE_ALL"
        const val ACTION_RESUME_ALL = "com.stremio.mobile.download.ACTION_RESUME_ALL"
        const val ACTION_PAUSE_ITEM = "com.stremio.mobile.download.ACTION_PAUSE_ITEM"
        const val ACTION_CANCEL_ITEM = "com.stremio.mobile.download.ACTION_CANCEL_ITEM"
        const val EXTRA_VIDEO_ID = "com.stremio.mobile.download.EXTRA_VIDEO_ID"

        private const val CHANNEL_ID = "offline_downloads"
        private const val NOTIFICATION_ID = 11471
    }
}

