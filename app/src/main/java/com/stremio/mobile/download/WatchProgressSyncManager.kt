package com.stremio.mobile.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import com.stremio.mobile.core.StremioCore
import com.stremio.mobile.data.model.DownloadItemEntity
import com.stremio.mobile.data.repository.AuthRepository
import com.stremio.mobile.player.PlaybackManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.File
import kotlin.math.abs

class WatchProgressSyncManager(
    context: Context,
    private val database: OfflineDatabase,
    private val core: StremioCore,
    private val authRepository: AuthRepository,
    private val queueManager: DownloadQueueManager,
    private val playbackManager: PlaybackManager,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectivityManager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val syncMutex = Mutex()

    private val _isOnline = MutableStateFlow(checkCurrentlyOnline())
    val isOnlineFlow: StateFlow<Boolean> = _isOnline.asStateFlow()

    init {
        registerNetworkCallback()
        if (_isOnline.value && !isPlayerActive()) {
            scope.launch {
                syncPendingOfflineProgress()
            }
        }
        scope.launch {
            playbackManager.state
                .map { it.activeUri != null || playbackManager.getPlayer() != null }
                .distinctUntilChanged()
                .drop(1)
                .collect { active ->
                    if (!active && _isOnline.value) {
                        syncPendingOfflineProgress()
                    }
                }
        }
    }

    private fun isPlayerActive(): Boolean =
        playbackManager.state.value.activeUri != null || playbackManager.getPlayer() != null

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
                            if (!isPlayerActive()) {
                                syncPendingOfflineProgress()
                            }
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
            if (_isOnline.value && !isPlayerActive()) {
                syncPendingOfflineProgress()
            }
        }
    }

    suspend fun syncPendingOfflineProgress() = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            if (!checkCurrentlyOnline() || !core.initialized || isPlayerActive()) return@withContext
            val pending = database.getItemsPendingSync()
            if (pending.isEmpty()) return@withContext

            var anySynced = false
            for (item in pending) {
                if (isPlayerActive() || !checkCurrentlyOnline()) break
                if (item.durationMs <= 0L || item.playbackPositionMs <= 0L) {
                    database.markProgressSynced(item.videoId, expectedPositionMs = item.playbackPositionMs)
                    continue
                }
                val synced = syncItemThroughCore(item)
                if (synced) {
                    database.markProgressSynced(item.videoId, expectedPositionMs = item.playbackPositionMs)
                    anySynced = true
                }
            }

            if (anySynced) {
                runCatching { core.syncLibrary() }
                queueManager.runSmartCleanupIfEnabled()
            }
        }
    }

    private suspend fun syncItemThroughCore(item: DownloadItemEntity): Boolean {
        return runCatching {
            if (isPlayerActive() || !core.initialized) return false
            val currentPlayer = core.getPlayer()
            val alreadyLoaded = currentPlayer.selected?.streamRequest?.path?.id == item.videoId &&
                currentPlayer.libraryItem?.id == item.metaId
            if (!alreadyLoaded) {
                val localUri = Uri.fromFile(File(item.localVideoPath)).toString()
                val loadedPlayer = withTimeoutOrNull(PLAYER_LOAD_TIMEOUT_MS) {
                    core.playerFlow()
                        .onStart {
                            core.loadOfflinePlayer(
                                type = item.type,
                                metaId = item.metaId,
                                videoId = item.videoId,
                                localUrl = localUri,
                                filename = item.filenameHint,
                            )
                        }
                        .first { player ->
                            if (isPlayerActive()) return@first true
                            player.selected?.streamRequest?.path?.id == item.videoId &&
                                player.libraryItem?.id == item.metaId
                        }
                }
                if (loadedPlayer == null || isPlayerActive()) return false
            }

            val confirmed = withTimeoutOrNull(PLAYER_UPDATE_TIMEOUT_MS) {
                core.playerFlow()
                    .onStart { core.playerTimeChanged(item.playbackPositionMs, item.durationMs) }
                    .first { player ->
                        if (isPlayerActive()) return@first true
                        val st = player.libraryItem?.state ?: return@first false
                        player.selected?.streamRequest?.path?.id == item.videoId &&
                            st.videoId == item.videoId &&
                            st.duration == item.durationMs &&
                            abs(st.timeOffset - item.playbackPositionMs) <= 1_000L
                    }
            }
            if (confirmed == null || isPlayerActive()) return false

            val overallWatched = item.durationMs > 0L &&
                (item.playbackPositionMs.toDouble() / item.durationMs.toDouble()) >= 0.90
            if (overallWatched) {
                withTimeoutOrNull(PLAYER_END_TIMEOUT_MS) {
                    core.playerFlow()
                        .onStart { core.playerEnded() }
                        .first { player ->
                            if (isPlayerActive()) return@first true
                            val li = player.libraryItem ?: return@first false
                            val st = li.state
                            li.watched == true || st.timeOffset == 0L
                        }
                }
            }
            true
        }.getOrDefault(false)
    }

    companion object {
        private const val PLAYER_LOAD_TIMEOUT_MS = 8_000L
        private const val PLAYER_UPDATE_TIMEOUT_MS = 3_000L
        private const val PLAYER_END_TIMEOUT_MS = 2_000L
    }
}

