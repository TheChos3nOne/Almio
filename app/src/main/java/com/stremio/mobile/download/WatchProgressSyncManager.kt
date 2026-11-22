package com.stremio.mobile.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.stremio.mobile.core.StremioCore
import com.stremio.mobile.data.model.DownloadItemEntity
import com.stremio.mobile.data.repository.AuthRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

class WatchProgressSyncManager(
    context: Context,
    private val database: OfflineDatabase,
    private val core: StremioCore,
    private val authRepository: AuthRepository,
    private val queueManager: DownloadQueueManager,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectivityManager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val _isOnline = MutableStateFlow(checkCurrentlyOnline())
    val isOnlineFlow: StateFlow<Boolean> = _isOnline.asStateFlow()

    init {
        registerNetworkCallback()
        if (_isOnline.value) {
            scope.launch {
                syncPendingOfflineProgress()
            }
        }
    }

    private fun checkCurrentlyOnline(): Boolean {
        val cm = connectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun registerNetworkCallback() {
        val cm = connectivityManager ?: return
        runCatching {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(
                request,
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        _isOnline.value = true
                        scope.launch {
                            syncPendingOfflineProgress()
                            queueManager.pumpQueue()
                        }
                    }

                    override fun onLost(network: Network) {
                        _isOnline.value = checkCurrentlyOnline()
                    }
                }
            )
        }.onFailure { error ->
            Timber.w(error, "Failed to register network callback")
        }
    }

    fun recordOfflinePlaybackProgress(videoId: String, positionMs: Long, durationMs: Long) {
        if (durationMs <= 0L || positionMs <= 0L) return
        scope.launch {
            database.updatePlaybackProgress(
                videoId = videoId,
                positionMs = positionMs,
                durationMs = durationMs,
                needsSync = true,
            )
            if (_isOnline.value) {
                syncPendingOfflineProgress()
            }
        }
    }

    suspend fun syncPendingOfflineProgress() = withContext(Dispatchers.IO) {
        if (!checkCurrentlyOnline()) return@withContext
        val pending = database.getItemsPendingSync()
        if (pending.isEmpty()) return@withContext

        var anySynced = false
        for (item in pending) {
            if (item.durationMs <= 0L || item.playbackPositionMs <= 0L) {
                database.markProgressSynced(item.videoId)
                continue
            }
            val synced = syncItemThroughCore(item)
            if (synced) {
                database.markProgressSynced(item.videoId)
                anySynced = true
            }
        }

        if (anySynced) {
            runCatching { core.syncLibrary() }
            queueManager.runSmartCleanupIfEnabled()
        }
    }

    private fun syncItemThroughCore(item: DownloadItemEntity): Boolean {
        return runCatching {
            val currentPlayerVideoId = core.getPlayer().libraryItem?.state?.videoId
            if (currentPlayerVideoId != item.videoId) {
                core.loadOfflinePlayer(
                    type = item.type,
                    metaId = item.metaId,
                    videoId = item.videoId,
                    localUrl = "file://${item.localVideoPath}",
                    filename = item.filenameHint,
                )
            }
            core.playerTimeChanged(item.playbackPositionMs, item.durationMs)
            val overallWatched = item.durationMs > 0L &&
                (item.playbackPositionMs.toDouble() / item.durationMs.toDouble()) >= 0.90
            if (overallWatched) {
                core.playerEnded()
            }
            true
        }.getOrDefault(false)
    }
}

