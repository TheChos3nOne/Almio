package com.stremio.mobile.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.stremio.mobile.MainActivity
import com.stremio.mobile.MainApplication
import com.stremio.mobile.data.model.DownloadStatus
import com.stremio.mobile.data.model.formatBytesHuman
import com.stremio.mobile.data.model.formatEtaHuman
import com.stremio.mobile.data.model.formatSpeedHuman
import timber.log.Timber

class OfflineDownloadService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    private val queueManager: DownloadQueueManager
        get() = (application as MainApplication).container.downloadQueueManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var isInForeground = false
    @Volatile
    private var isDestroyed = false

    override fun onCreate() {
        super.onCreate()
        isDestroyed = false
        ensureNotificationChannel()
        queueManager.setNotificationUpdateListener {
            mainHandler.post {
                if (!isDestroyed) {
                    updateOrStopNotification(startedForeground = false)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        when (intent.action) {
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
        val startedForeground = intent.getBooleanExtra(EXTRA_STARTED_FOREGROUND, false)
        updateOrStopNotification(startedForeground = startedForeground, startId = startId)
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Timber.w("OfflineDownloadService timed out (fgsType=%d); pausing downloads", fgsType)
        queueManager.pauseAllDownloads()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        isInForeground = false
        stopSelf(startId)
    }

    override fun onDestroy() {
        isDestroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        queueManager.setNotificationUpdateListener(null)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        isInForeground = false
        super.onDestroy()
    }

    private fun updateOrStopNotification(
        startedForeground: Boolean = false,
        startId: Int? = null,
    ) {
        if (isDestroyed) return
        val allItems = queueManager.downloadsFlow.value
        val activeItems = allItems.filter { item ->
            item.status == DownloadStatus.DOWNLOADING ||
                (item.status == DownloadStatus.QUEUED && !queueManager.isWaitingForWifiOnly())
        }

        if (activeItems.isEmpty()) {
            if (startedForeground && !isInForeground) {
                val placeholder = NotificationCompat.Builder(this, CHANNEL_ID)
                    .setContentTitle("Preparing offline downloads…")
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .build()
                runCatching {
                    ServiceCompat.startForeground(this, NOTIFICATION_ID, placeholder, foregroundServiceType())
                    isInForeground = true
                }
            }
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            isInForeground = false
            if (startId != null) stopSelf(startId) else stopSelf()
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

        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, foregroundServiceType())
            isInForeground = true
        } catch (e: Exception) {
            Timber.e(e, "Failed to start OfflineDownloadService in foreground")
            isInForeground = false
            if (startId != null) stopSelf(startId) else stopSelf()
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
        const val EXTRA_STARTED_FOREGROUND = "com.stremio.mobile.download.EXTRA_STARTED_FOREGROUND"

        private const val CHANNEL_ID = "offline_downloads"
        private const val NOTIFICATION_ID = 11471
    }
}

