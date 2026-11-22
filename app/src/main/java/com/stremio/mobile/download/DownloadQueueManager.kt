package com.stremio.mobile.download

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.stremio.core.types.resource.Stream
import com.stremio.mobile.core.StremioCore
import com.stremio.mobile.data.model.CatalogItem
import com.stremio.mobile.data.model.DownloadItemEntity
import com.stremio.mobile.data.model.DownloadSourceType
import com.stremio.mobile.data.model.DownloadStatus
import com.stremio.mobile.data.model.DownloadTriggerMode
import com.stremio.mobile.data.model.EpisodeOption
import com.stremio.mobile.data.model.MetaDetails
import com.stremio.mobile.data.model.OfflineMediaMetaEntity
import com.stremio.mobile.data.model.OfflineSeriesGroup
import com.stremio.mobile.data.model.OfflineSubtitleEntity
import com.stremio.mobile.data.model.StorageStats
import com.stremio.mobile.data.model.StreamOption
import com.stremio.mobile.data.model.isDownloadable
import com.stremio.mobile.data.model.parseSizeBytes
import com.stremio.mobile.player.ExternalSubtitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap

class DownloadQueueManager(
    context: Context,
    val database: OfflineDatabase,
    val storageVolumeManager: StorageVolumeManager,
    private val httpEngine: HttpDownloadEngine,
    private val torrentEngine: TorrentDownloadEngine,
    private val assetBundler: AssetBundler,
    private val core: StremioCore,
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queueMutex = Mutex()
    private val activeJobs = ConcurrentHashMap<String, Job>()

    private val _wifiOnly = MutableStateFlow(prefs.getBoolean(KEY_WIFI_ONLY, false))
    val wifiOnlyFlow: StateFlow<Boolean> = _wifiOnly.asStateFlow()

    private val _triggerMode = MutableStateFlow(
        DownloadTriggerMode.fromPref(prefs.getString(KEY_TRIGGER_MODE, DownloadTriggerMode.QUICK_DOWNLOAD.prefValue))
    )
    val triggerModeFlow: StateFlow<DownloadTriggerMode> = _triggerMode.asStateFlow()

    private val _preferredDownloadQuality = MutableStateFlow(
        prefs.getString(KEY_PREFERRED_QUALITY, "1080p") ?: "1080p"
    )
    val preferredDownloadQualityFlow: StateFlow<String> = _preferredDownloadQuality.asStateFlow()

    private val _smartAutoDeleteWatched = MutableStateFlow(prefs.getBoolean(KEY_SMART_AUTO_DELETE, false))
    val smartAutoDeleteWatchedFlow: StateFlow<Boolean> = _smartAutoDeleteWatched.asStateFlow()

    private val _smartDownloadNextEpisode = MutableStateFlow(prefs.getBoolean(KEY_SMART_NEXT_EPISODE, true))
    val smartDownloadNextEpisodeFlow: StateFlow<Boolean> = _smartDownloadNextEpisode.asStateFlow()

    private val _storageStats = MutableStateFlow(storageVolumeManager.getStorageStats())
    val storageStatsFlow: StateFlow<StorageStats> = _storageStats.asStateFlow()

    val downloadsFlow: StateFlow<List<DownloadItemEntity>> = database.downloadsFlow
    val downloadsByVideoIdFlow: Flow<Map<String, DownloadItemEntity>> = database.downloadsByVideoIdFlow
    val seriesGroupsFlow: Flow<List<OfflineSeriesGroup>> = database.seriesGroupsFlow
    val movieDownloadsFlow: Flow<List<DownloadItemEntity>> = database.movieDownloadsFlow

    private var notificationUpdateListener: (() -> Unit)? = null

    init {
        scope.launch {
            val allItems = database.getAllDownloadItems()
            // Purge any broken/tiny completed downloads (< 512 KB, e.g. WatchHub HTML stubs)
            allItems.filter { it.status == DownloadStatus.COMPLETED && !it.isPlayableOffline }.forEach { bogus ->
                deleteDownload(bogus.videoId)
            }
            // Reset any items left in DOWNLOADING state from a previous killed process back to QUEUED
            val staleDownloading = database.getAllDownloadItems().filter { it.status == DownloadStatus.DOWNLOADING }
            staleDownloading.forEach { item ->
                database.updateDownloadStatus(item.videoId, DownloadStatus.QUEUED)
            }
            refreshStorageStats()
            runSmartCleanupIfEnabled()
            if (database.getAllDownloadItems().any { it.status == DownloadStatus.QUEUED }) {
                pumpQueue()
            }
        }
    }

    fun setNotificationUpdateListener(listener: (() -> Unit)?) {
        notificationUpdateListener = listener
    }

    fun setWifiOnly(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_WIFI_ONLY, enabled).apply()
        _wifiOnly.value = enabled
        scope.launch { pumpQueue() }
    }

    fun setTriggerMode(mode: DownloadTriggerMode) {
        prefs.edit().putString(KEY_TRIGGER_MODE, mode.prefValue).apply()
        _triggerMode.value = mode
    }

    fun setPreferredDownloadQuality(quality: String) {
        prefs.edit().putString(KEY_PREFERRED_QUALITY, quality).apply()
        _preferredDownloadQuality.value = quality
    }

    fun setSmartAutoDeleteWatched(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SMART_AUTO_DELETE, enabled).apply()
        _smartAutoDeleteWatched.value = enabled
        if (enabled) {
            scope.launch { runSmartCleanupIfEnabled() }
        }
    }

    fun setSmartDownloadNextEpisode(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SMART_NEXT_EPISODE, enabled).apply()
        _smartDownloadNextEpisode.value = enabled
    }

    fun refreshStorageStats() {
        _storageStats.value = storageVolumeManager.getStorageStats()
    }

    fun enqueueDownload(
        item: CatalogItem,
        details: MetaDetails?,
        episodes: List<EpisodeOption>,
        selectedEpisode: EpisodeOption?,
        option: StreamOption,
    ) {
        scope.launch {
            val isSeries = item.type.equals("series", ignoreCase = true)
            val videoId = if (isSeries) {
                selectedEpisode?.videoId ?: item.continueWatchingVideoId ?: item.id
            } else {
                item.id
            }

            // Build & persist OfflineMediaMetaEntity
            val existingMeta = database.getMediaMeta(item.id)
            val existingById = existingMeta?.episodes.orEmpty().associateBy { it.videoId }
            val mergedEpisodes = if (episodes.isNotEmpty()) {
                episodes.map { ep ->
                    val prev = existingById[ep.videoId]
                    if (prev?.watched == true && !ep.watched) ep.copy(watched = true) else ep
                }
            } else {
                existingMeta?.episodes.orEmpty()
            }
            val metaEntity = OfflineMediaMetaEntity(
                metaId = item.id,
                type = item.type,
                name = details?.item?.name ?: item.name,
                year = details?.year ?: item.releaseInfo ?: existingMeta?.year,
                runtime = details?.runtime ?: existingMeta?.runtime,
                imdbRating = details?.item?.imdbRating ?: item.imdbRating ?: existingMeta?.imdbRating,
                description = details?.description ?: existingMeta?.description,
                genres = details?.genres?.takeIf { it.isNotEmpty() } ?: existingMeta?.genres.orEmpty(),
                cast = details?.cast?.takeIf { it.isNotEmpty() } ?: existingMeta?.cast.orEmpty(),
                director = details?.director?.takeIf { it.isNotEmpty() } ?: existingMeta?.director.orEmpty(),
                localPosterPath = existingMeta?.localPosterPath,
                localBackdropPath = existingMeta?.localBackdropPath,
                remotePosterUrl = details?.item?.poster ?: item.poster ?: existingMeta?.remotePosterUrl,
                remoteBackdropUrl = details?.item?.background ?: item.background ?: existingMeta?.remoteBackdropUrl,
                episodes = mergedEpisodes,
                updatedAt = System.currentTimeMillis(),
            )
            database.upsertMediaMeta(metaEntity)

            if (!option.isDownloadable) {
                return@launch
            }

            // Inspect Stream source (Url vs Tramvai/Torrent)
            val coreStream = option.core.stream
            val hints = coreStream.behaviorHints
            val filenameHint = hints.filename
            val ext = StorageVolumeManager.inferVideoExtension(filenameHint)
            val targetVideoFile = storageVolumeManager.videoFile(item.id, videoId, ext)

            val sourceType: DownloadSourceType
            var streamUrl: String? = null
            var infoHash: String? = null
            var fileIdx: Int? = null
            var trackers: List<String> = emptyList()
            var fileMustInclude: List<String> = emptyList()

            when (val src = coreStream.source) {
                is Stream.Source.Url -> {
                    sourceType = DownloadSourceType.HTTP
                    streamUrl = src.value.url
                }
                is Stream.Source.Tramvai -> {
                    sourceType = DownloadSourceType.TORRENT
                    infoHash = src.value.infoHash
                    fileIdx = src.value.fileIdx
                    trackers = src.value.announce
                    fileMustInclude = src.value.fileMustInclude
                }
                else -> {
                    return@launch
                }
            }

            val estimatedBytes = hints.videoSize?.takeIf { it > 0L } ?: parseSizeBytes(option.size)
            val requestHeaders = hints.proxyHeaders?.request.orEmpty()
                .mapNotNull { (k, v) -> if (k != null && v != null) k to v else null }
                .toMap()
            val episodeTitle = if (isSeries) {
                selectedEpisode?.title?.takeIf { it.isNotBlank() } ?: "Episode ${selectedEpisode?.episode ?: ""}"
            } else {
                item.name
            }

            val downloadEntity = DownloadItemEntity(
                videoId = videoId,
                metaId = item.id,
                type = item.type,
                title = episodeTitle,
                seriesName = item.name,
                season = selectedEpisode?.season,
                episode = selectedEpisode?.episode,
                status = DownloadStatus.QUEUED,
                sourceType = sourceType,
                streamUrl = streamUrl,
                infoHash = infoHash,
                fileIndex = fileIdx,
                trackers = trackers,
                fileMustInclude = fileMustInclude,
                requestHeaders = requestHeaders,
                streamName = option.name,
                addonTitle = option.addonTitle,
                quality = option.quality,
                bingeGroup = hints.bingeGroup,
                filenameHint = filenameHint,
                localVideoPath = targetVideoFile.absolutePath,
                localThumbPath = null,
                remoteThumbUrl = selectedEpisode?.thumbnail ?: item.background ?: item.poster,
                totalBytes = estimatedBytes,
                downloadedBytes = 0L,
                downloadSpeedBps = 0L,
                etaSeconds = -1L,
                errorReason = null,
                createdAt = System.currentTimeMillis(),
            )

            // Cancel any active job for the same videoId before replacing its download entity
            activeJobs.remove(videoId)?.let { existingJob ->
                existingJob.cancel()
                runCatching { existingJob.join() }
            }
            val prevItem = database.getDownloadItem(videoId)
            if (prevItem != null &&
                (prevItem.infoHash != infoHash || prevItem.streamUrl != streamUrl || prevItem.fileIndex != fileIdx)
            ) {
                storageVolumeManager.deleteVideoFiles(item.id, videoId, prevItem.localVideoPath)
            }

            database.upsertDownloadItem(downloadEntity)
            notifyService()

            // Bundle artwork & external subtitles in parallel
            val streamSubtitles = coreStream.subtitles.map { sub ->
                ExternalSubtitle(
                    id = sub.id,
                    lang = sub.lang,
                    url = sub.url,
                    label = sub.name,
                    source = option.addonTitle,
                    origin = option.addonTitle,
                    addonSubtitleId = sub.id,
                    embedded = false,
                )
            }
            launch {
                assetBundler.bundleAssetsForDownload(
                    meta = metaEntity,
                    item = downloadEntity,
                    streamSubtitles = streamSubtitles,
                    videoHash = hints.videoHash,
                    videoSize = hints.videoSize,
                )
            }

            startForegroundDownloadService()
            pumpQueue()
        }
    }

    fun pauseDownload(videoId: String) {
        scope.launch {
            activeJobs.remove(videoId)?.cancel()
            database.updateDownloadStatus(videoId, DownloadStatus.PAUSED)
            notifyService()
            pumpQueue()
        }
    }

    fun resumeDownload(videoId: String) {
        scope.launch {
            val item = database.getDownloadItem(videoId) ?: return@launch
            if (item.status == DownloadStatus.COMPLETED) return@launch
            database.updateDownloadStatus(videoId, DownloadStatus.QUEUED, errorReason = null)
            notifyService()
            startForegroundDownloadService()
            pumpQueue()
        }
    }

    fun pauseAllDownloads() {
        scope.launch {
            val activeItems = database.getAllDownloadItems().filter { it.status.isActive }
            activeJobs.values.forEach { it.cancel() }
            activeJobs.clear()
            activeItems.forEach { item ->
                database.updateDownloadStatus(item.videoId, DownloadStatus.PAUSED)
            }
            notifyService()
        }
    }

    fun resumeAllDownloads() {
        scope.launch {
            val pausedOrFailed = database.getAllDownloadItems().filter {
                it.status == DownloadStatus.PAUSED || it.status == DownloadStatus.FAILED
            }
            pausedOrFailed.forEach { item ->
                database.updateDownloadStatus(item.videoId, DownloadStatus.QUEUED, errorReason = null)
            }
            notifyService()
            if (pausedOrFailed.isNotEmpty()) {
                startForegroundDownloadService()
                pumpQueue()
            }
        }
    }

    fun deleteDownload(videoId: String) {
        scope.launch {
            activeJobs.remove(videoId)?.cancel()
            val item = database.getDownloadItem(videoId)
            database.deleteDownloadItem(videoId)
            if (item != null) {
                storageVolumeManager.deleteVideoFiles(item.metaId, item.videoId, item.localVideoPath)
            }
            refreshStorageStats()
            notifyService()
            pumpQueue()
        }
    }

    fun deleteSeriesDownloads(metaId: String) {
        scope.launch {
            val items = database.getDownloadsForMeta(metaId)
            items.forEach { item ->
                activeJobs.remove(item.videoId)?.cancel()
            }
            database.deleteSeriesDownloads(metaId)
            items.forEach { item ->
                storageVolumeManager.deleteVideoFiles(item.metaId, item.videoId, item.localVideoPath)
            }
            storageVolumeManager.cleanupMetaDirIfEmpty(metaId)
            refreshStorageStats()
            notifyService()
            pumpQueue()
        }
    }

    fun deleteAllDownloads() {
        scope.launch {
            activeJobs.values.forEach { it.cancel() }
            activeJobs.clear()
            database.deleteAllDownloads()
            storageVolumeManager.deleteAllDownloadsOnDisk()
            refreshStorageStats()
            notifyService()
        }
    }

    fun getCompletedDownload(videoId: String): DownloadItemEntity? {
        val item = database.getDownloadItem(videoId) ?: return null
        return item.takeIf { it.isPlayableOffline }
    }

    fun getOfflineSubtitles(videoId: String): List<OfflineSubtitleEntity> {
        return database.getSubtitlesForVideo(videoId)
    }

    suspend fun pumpQueue() {
        queueMutex.withLock {
            // Check Wi-Fi constraint
            if (_wifiOnly.value && !isConnectedToUnmeteredWifi()) {
                Timber.i("Wi-Fi only enabled and device is not on Wi-Fi; holding queue.")
                return
            }

            // Clean up finished jobs
            val deadKeys = activeJobs.entries.filter { !it.value.isActive }.map { it.key }
            deadKeys.forEach { activeJobs.remove(it) }

            val slotsAvailable = (MAX_CONCURRENT_DOWNLOADS - activeJobs.size).coerceAtLeast(0)
            if (slotsAvailable == 0) return

            val queuedItems = database.getAllDownloadItems()
                .filter { it.status == DownloadStatus.QUEUED && !activeJobs.containsKey(it.videoId) }
                .sortedBy { it.createdAt }
                .take(slotsAvailable)

            for (item in queuedItems) {
                val job = scope.launch {
                    executeDownloadJob(item.videoId)
                }
                activeJobs[item.videoId] = job
            }
        }
    }

    private suspend fun executeDownloadJob(videoId: String) {
        var attempt = 0
        while (attempt < MAX_RETRIES) {
            val currentItem = database.getDownloadItem(videoId) ?: return
            if (currentItem.status == DownloadStatus.PAUSED || currentItem.status == DownloadStatus.COMPLETED) {
                return
            }

            if (_wifiOnly.value && !isConnectedToUnmeteredWifi()) {
                database.updateDownloadStatus(videoId, DownloadStatus.QUEUED, "Waiting for Wi-Fi…")
                notifyService()
                return
            }

            try {
                database.updateDownloadStatus(videoId, DownloadStatus.DOWNLOADING, null)
                notifyService()

                when (currentItem.sourceType) {
                    DownloadSourceType.HTTP -> {
                        httpEngine.download(
                            item = currentItem,
                            onProgressNotification = { notifyService() },
                        )
                    }
                    DownloadSourceType.TORRENT -> {
                        torrentEngine.download(
                            item = currentItem,
                            onProgressNotification = { notifyService() },
                        )
                    }
                }

                refreshStorageStats()
                notifyService()
                break
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                attempt++
                Timber.e(e, "Download attempt %d/%d failed for %s", attempt, MAX_RETRIES, videoId)
                if (attempt >= MAX_RETRIES) {
                    database.updateDownloadStatus(
                        videoId = videoId,
                        status = DownloadStatus.FAILED,
                        errorReason = e.message ?: "Download failed",
                    )
                    notifyService()
                } else {
                    delay(2_500L * attempt)
                }
            }
        }

        activeJobs.remove(videoId)
        notifyService()
        pumpQueue()
    }

    fun runSmartCleanupIfEnabled() {
        if (!_smartAutoDeleteWatched.value) return
        val cutoff = System.currentTimeMillis() - SMART_DELETE_AFTER_MS
        val expired = database.getSmartAutoDeleteCandidates(cutoff)
        expired.forEach { item ->
            Timber.i("Smart Downloads auto-deleting watched item: %s", item.videoId)
            deleteDownload(item.videoId)
        }
    }

    private fun startForegroundDownloadService() {
        runCatching {
            val intent = Intent(appContext, OfflineDownloadService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appContext.startForegroundService(intent)
            } else {
                appContext.startService(intent)
            }
        }.onFailure { error ->
            Timber.w(error, "Could not start OfflineDownloadService")
        }
    }

    private fun notifyService() {
        notificationUpdateListener?.invoke()
    }

    fun isDeviceOnline(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun isConnectedToUnmeteredWifi(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    companion object {
        private const val PREFS_NAME = "stremio_offline_settings"
        private const val KEY_WIFI_ONLY = "wifi_only"
        private const val KEY_TRIGGER_MODE = "trigger_mode"
        private const val KEY_PREFERRED_QUALITY = "preferred_download_quality"
        private const val KEY_SMART_AUTO_DELETE = "smart_auto_delete"
        private const val KEY_SMART_NEXT_EPISODE = "smart_next_episode"
        private const val MAX_CONCURRENT_DOWNLOADS = 2
        private const val MAX_RETRIES = 3
        private const val SMART_DELETE_AFTER_MS = 24L * 60L * 60L * 1000L // 24 hours
    }
}

