package com.stremio.mobile.presentation.viewmodel

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stremio.core.runtime.RuntimeEvent
import com.stremio.core.runtime.msg.Event
import com.stremio.mobile.core.CoreStream
import com.stremio.mobile.core.StremioCore
import com.stremio.mobile.core.extensions.use
import com.stremio.mobile.core.utils.parseStreamDescription
import com.stremio.mobile.data.model.*
import com.stremio.mobile.data.repository.*
import com.stremio.mobile.download.DownloadQueueManager
import com.stremio.mobile.download.StorageVolumeManager
import com.stremio.mobile.download.TorrentDownloadEngine
import com.stremio.mobile.download.WatchProgressSyncManager
import com.stremio.mobile.partysync.PartyMediaState
import com.stremio.mobile.partysync.PartySyncController
import com.stremio.mobile.partysync.PartySyncMediaSanitizer
import com.stremio.mobile.partysync.PartyUiState
import com.stremio.mobile.player.PlaybackState
import com.stremio.mobile.player.ExternalSubtitle
import com.stremio.mobile.player.LanguageCatalog
import com.stremio.mobile.player.PlayerEngine
import com.stremio.mobile.player.PlayerSubtitleStyle
import com.stremio.mobile.player.PlayerTrackOption
import com.stremio.mobile.core.theme.AppFont
import timber.log.Timber
import com.stremio.mobile.presentation.state.*
import com.stremio.mobile.server.StreamingServerController
import com.stremio.mobile.server.StreamingServerState
import com.stremio.mobile.server.formatServerErrorMessage
import com.stremio.mobile.update.ApkInstaller
import com.stremio.mobile.update.UpdateInfo
import com.stremio.mobile.update.UpdateRepository
import com.stremio.mobile.update.UpdateState

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

class MainViewModel(
    private val authRepository: AuthRepository,
    private val boardRepository: BoardRepository,
    private val catalogRepository: CatalogRepository,
    private val addonRepository: AddonRepository,
    private val playbackRepository: PlaybackRepository,
    private val updateRepository: UpdateRepository,
    private val apkInstaller: ApkInstaller,
    private val serverController: StreamingServerController,
    private val downloadQueueManager: DownloadQueueManager,
    private val watchProgressSyncManager: WatchProgressSyncManager,
    private val partySyncController: PartySyncController,
    private val core: StremioCore,
    appContext: Context,
) : ViewModel() {
    private val appContext = appContext.applicationContext
    private val latestIntentUri = MutableStateFlow<String?>(null)
    private val account = MutableStateFlow(authRepository.accountFromCore())
    private var authInFlight = false
    private val selectedSection = MutableStateFlow(MainSection.Home)
    private val searchQuery = MutableStateFlow("")
    private val searchResults = MutableStateFlow(CatalogShelf(title = "Search", isLoading = false))
    private val searchShelves = MutableStateFlow<List<CatalogShelf>>(emptyList())
    private val isSearchOpen = MutableStateFlow(false)
    private val searchHistoryPrefs by lazy {
        this.appContext.getSharedPreferences("stremio_search_history", Context.MODE_PRIVATE)
    }
    private val searchHistory = MutableStateFlow(loadSearchHistory())
    private val library = MutableStateFlow(CatalogShelf(title = "Library", isLoading = false))
    private val addons = MutableStateFlow(AddonsUiState())
    private val selectedAddonDetails = MutableStateFlow<AddonDetailsUiState?>(null)
    private val nextVideo = MutableStateFlow<com.stremio.core.types.resource.Video?>(null)
    private val showNextVideoPopup = MutableStateFlow(false)
    private val showNoSeedsBanner = MutableStateFlow(false)
    private val noSeedsReason = MutableStateFlow<String?>(null)
    private val selectedDetails = MutableStateFlow<MetaDetails?>(null)
    private val continueWatching = MutableStateFlow(CatalogShelf(title = "Continue Watching"))
    private val boardShelves = MutableStateFlow<List<CatalogShelf>>(emptyList())
    private val requestedRequests = mutableSetOf<String>()
    private val restoredWatchHistoryMetaIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    @Volatile
    private var cachedBoard: com.stremio.core.models.CatalogsWithExtra? = null

    private val discoverCatalogRequest = MutableStateFlow<com.stremio.core.types.addon.ResourceRequest?>(null)
    private val discoverCatalogTitle = MutableStateFlow<String?>(null)
    private val discoverCatalog = MutableStateFlow(CatalogShelf(title = "Discover", isLoading = false))
    private val discoverCatalogWithFilters = MutableStateFlow<com.stremio.core.models.CatalogWithFilters?>(null)
    private val libraryWithFilters = MutableStateFlow<com.stremio.core.models.LibraryWithFilters?>(null)
    private val isDiscoverSeeAll = MutableStateFlow(false)
    private val profileSettings = MutableStateFlow<com.stremio.core.types.profile.Profile.Settings?>(null)
    private val serverSettings = MutableStateFlow<com.stremio.core.models.StreamingServer.Settings?>(null)
    private val isAutoStartOnBoot = MutableStateFlow(authRepository.isAutoStartOnBoot())
    private val isServerInForeground = MutableStateFlow(authRepository.isServerInForeground())
    private val isMobileDataWarning = MutableStateFlow(authRepository.isMobileDataWarning())
    private val isKeepScreenOn = MutableStateFlow(authRepository.isKeepScreenOn())
    private val isAnalyticsEnabled = MutableStateFlow(authRepository.isAnalyticsEnabled())
    private val showAnalyticsDisclosure = MutableStateFlow(false)
    private val _updateState = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val updateState: StateFlow<UpdateState> = _updateState
    private val isAutoUpdateEnabled = MutableStateFlow(authRepository.isAutoUpdateEnabled())
    private val isTraktAuthenticated = MutableStateFlow(false)
    private val isSeedingEnabled = MutableStateFlow(true)
    private val minSeedsThreshold = MutableStateFlow(authRepository.getMinSeedsThreshold())
    private val minDownloadSpeedBps = MutableStateFlow(authRepository.getMinDownloadSpeedBps())
    private val preferredQuality = MutableStateFlow(authRepository.getPreferredQuality())
    private val globalUiStyle = MutableStateFlow(authRepository.getGlobalUiStyle())
    private val playerUiStyle = MutableStateFlow(authRepository.getPlayerUiStyle())
    private val glassEffectsMode = MutableStateFlow(authRepository.getGlassEffectsMode())
    private val isAutoSwitchOnDeadStream = MutableStateFlow(authRepository.isAutoSwitchOnDeadStream())
    private val globalGlassAlpha = MutableStateFlow(authRepository.getGlobalGlassAlpha())
    private val adaptiveGlassContrast = MutableStateFlow(authRepository.isAdaptiveGlassContrastEnabled())
    private val glassHapticsEnabled = MutableStateFlow(authRepository.getGlassHapticsEnabled())
    private val hapticsIntensity = MutableStateFlow(authRepository.getHapticsIntensity())
    private val liquidGlassTuning = MutableStateFlow(authRepository.getLiquidGlassTuning())
    private val selectedFont = MutableStateFlow(authRepository.getSelectedFont())
    private val pendingMobileDataStream = MutableStateFlow<StreamOption?>(null)

    private var lastServerActivityMs: Long = System.currentTimeMillis()
    private val IDLE_TIMEOUT_MS = 5 * 60 * 1000L // 5 minutes
    private val UPDATE_CHECK_INTERVAL_MS = 24 * 60 * 60 * 1000L

    private val serverPingStatus = MutableStateFlow("Not checked")
    private val isPingLoading = MutableStateFlow(false)

    private val configPath = File(this.appContext.filesDir, "stream-server").absolutePath
    private val cachePath = File(this.appContext.cacheDir, "stream-server").absolutePath

    private val streams = MutableStateFlow(StreamsUiState())
    val streamsState: StateFlow<StreamsUiState> = streams

    private val isRestoringSession = MutableStateFlow(
        run {
            val authKey = authRepository.getSavedAuthKey()
            !authKey.isNullOrBlank() && authKey != "mock_auth_key" && !authRepository.isAuthenticated()
        }
    )
    val sessionRestoring: StateFlow<Boolean> = isRestoringSession

    val playbackState: StateFlow<PlaybackState> = playbackRepository.state

    private val playerOpen = MutableStateFlow(false)
    val isPlayerOpen: StateFlow<Boolean> = playerOpen
    val partySyncState: StateFlow<PartyUiState> = partySyncController.uiState

    private var streamsJob: Job? = null
    private var playJob: Job? = null
    private var searchJob: Job? = null
    private var detailsJob: Job? = null
    private var addonDetailsJob: Job? = null
    private var nextVideoJob: Job? = null
    private var subtitleObserverJob: Job? = null
    private var lastPlayedOption: StreamOption? = null
    private val failedStreamKeys = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private var dismissedNextVideoId: String? = null
    private var lastTimeReportMs = 0L
    private var noSeedsPollJob: Job? = null
    private var unhealthySinceMs: Long? = null
    private val hasSavedAccount = MutableStateFlow(!authRepository.getSavedAuthKey().isNullOrBlank())
    private val showAuthFlow = MutableStateFlow(false)
    private var activeOfflineDownload: DownloadItemEntity? = null
    private var smartNextEpisodeTriggeredForVideoId: String? = null
    private var cachedSeriesEpisodesJson: String? = null
    private var seasonPreviewJob: Job? = null
    private var seasonDownloadJob: Job? = null
    private val episodeDownloadJobs = mutableMapOf<String, Job>()
    private var updateDownloadJob: Job? = null
    private var updateCheckJob: Job? = null
    private var lastHandledIntentUri: String? = null

    @Suppress("UNCHECKED_CAST")
    val uiState: StateFlow<MainUiState> = combine(
        listOf(
            serverController.state,
            serverPingStatus,
            isPingLoading,
            latestIntentUri,
            account,
            selectedSection,
            searchQuery,
            searchResults,
            library,
            addons,
            selectedDetails,
            continueWatching,
            boardShelves,
            discoverCatalogRequest,
            discoverCatalogTitle,
            discoverCatalog,
            discoverCatalogWithFilters,
            libraryWithFilters,
            isDiscoverSeeAll,
            searchShelves,
            profileSettings,
            serverSettings,
            isAutoStartOnBoot,
            isServerInForeground,
            isMobileDataWarning,
            isKeepScreenOn,
            isTraktAuthenticated,
            isSeedingEnabled,
            isSearchOpen,
            selectedAddonDetails,
            nextVideo,
            showNextVideoPopup,
            minSeedsThreshold,
            minDownloadSpeedBps,
            preferredQuality,
            globalUiStyle,
            glassEffectsMode,
            isAutoSwitchOnDeadStream,
            showNoSeedsBanner,
            noSeedsReason,
            globalGlassAlpha,
            adaptiveGlassContrast,
            glassHapticsEnabled,
            hapticsIntensity,
            liquidGlassTuning,
            selectedFont,
            pendingMobileDataStream,
            isAnalyticsEnabled,
            showAnalyticsDisclosure,
            _updateState,
            isAutoUpdateEnabled,
            playerUiStyle,
            watchProgressSyncManager.isOnlineFlow,
            hasSavedAccount,
            downloadQueueManager.downloadsFlow,
            downloadQueueManager.downloadsByVideoIdFlow,
            downloadQueueManager.seriesGroupsFlow,
            downloadQueueManager.movieDownloadsFlow,
            downloadQueueManager.storageStatsFlow,
            downloadQueueManager.wifiOnlyFlow,
            downloadQueueManager.triggerModeFlow,
            downloadQueueManager.preferredDownloadQualityFlow,
            downloadQueueManager.smartAutoDeleteWatchedFlow,
            downloadQueueManager.smartDownloadNextEpisodeFlow,
            searchHistory,
            showAuthFlow,
        )
    ) { values ->
        MainUiState(
            server = values[0] as StreamingServerState,
            selectedFont = values[45] as AppFont,
            showMobileDataWarning = values[46] != null,
            isAnalyticsEnabled = values[47] as Boolean,
            showAnalyticsDisclosure = values[48] as Boolean,
            updateState = values[49] as UpdateState,
            isAutoUpdateEnabled = values[50] as Boolean,
            serverPingStatus = values[1] as String,
            isPingLoading = values[2] as Boolean,
            serverVersion = "0.1.8",
            serverConfigPath = configPath,
            serverCachePath = cachePath,
            latestIntentUri = values[3] as String?,
            account = values[4] as AccountUiState,
            selectedSection = values[5] as MainSection,
            searchQuery = values[6] as String,
            searchResults = values[7] as CatalogShelf,
            searchShelves = values[19] as List<CatalogShelf>,
            library = values[8] as CatalogShelf,
            addons = values[9] as AddonsUiState,
            selectedDetails = values[10] as MetaDetails?,
            continueWatching = values[11] as CatalogShelf,
            boardShelves = values[12] as List<CatalogShelf>,
            discoverCatalogRequest = values[13] as com.stremio.core.types.addon.ResourceRequest?,
            discoverCatalogTitle = values[14] as String?,
            discoverCatalog = values[15] as CatalogShelf,
            discoverCatalogWithFilters = values[16] as com.stremio.core.models.CatalogWithFilters?,
            libraryWithFilters = values[17] as com.stremio.core.models.LibraryWithFilters?,
            isDiscoverSeeAll = values[18] as Boolean,
            profileSettings = values[20] as com.stremio.core.types.profile.Profile.Settings?,
            serverSettings = values[21] as com.stremio.core.models.StreamingServer.Settings?,
            isAutoStartOnBoot = values[22] as Boolean,
            isServerInForeground = values[23] as Boolean,
            isMobileDataWarning = values[24] as Boolean,
            isKeepScreenOn = values[25] as Boolean,
            isTraktAuthenticated = values[26] as Boolean,
            isSeedingEnabled = values[27] as Boolean,
            isSearchOpen = values[28] as Boolean,
            selectedAddonDetails = values[29] as AddonDetailsUiState?,
            nextVideo = values[30] as com.stremio.core.types.resource.Video?,
            showNextVideoPopup = values[31] as Boolean,
            minSeedsThreshold = values[32] as Int,
            minDownloadSpeedBps = values[33] as Long,
            preferredQuality = values[34] as String,
            globalUiStyle = values[35] as String,
            playerUiStyle = values[51] as String,
            glassEffectsMode = values[36] as String,
            isAutoSwitchOnDeadStream = values[37] as Boolean,
            showNoSeedsBanner = values[38] as Boolean,
            noSeedsReason = values[39] as String?,
            globalGlassAlpha = values[40] as Float,
            adaptiveGlassContrast = values[41] as Boolean,
            glassHapticsEnabled = values[42] as Boolean,
            hapticsIntensity = values[43] as String,
            liquidGlassTuning = values[44] as LiquidGlassTuning,
            isDeviceOnline = values[52] as Boolean,
            hasSavedAccount = values[53] as Boolean,
            downloads = values[54] as List<DownloadItemEntity>,
            downloadsByVideoId = values[55] as Map<String, DownloadItemEntity>,
            seriesDownloadGroups = values[56] as List<OfflineSeriesGroup>,
            movieDownloads = values[57] as List<DownloadItemEntity>,
            storageStats = values[58] as StorageStats,
            downloadWifiOnly = values[59] as Boolean,
            downloadTriggerMode = values[60] as DownloadTriggerMode,
            preferredDownloadQuality = values[61] as String,
            smartAutoDeleteWatched = values[62] as Boolean,
            smartDownloadNextEpisode = values[63] as Boolean,
            searchHistory = values[64] as List<String>,
            showAuthFlow = values[65] as Boolean,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = MainUiState(),
    )

    init {
        if (!watchProgressSyncManager.isOnlineFlow.value && downloadQueueManager.downloadsFlow.value.isNotEmpty()) {
            selectedSection.value = MainSection.Downloads
        }
        observeBoard()
        observeContinueWatching()
        observeDiscover()
        observeLibrary()
        observeAddons()
        refreshLibrary()
        observeCoreAuth()
        observeStreamingServer()
        restoreCoreSession()

        startServer() // Always start the streaming server on app startup

        viewModelScope.launch {
            delay(2_000L)
            maybeAutoCheckForUpdates()
        }

        viewModelScope.launch {
            while (true) {
                delay(60_000L)
                stopServerIfIdle()
            }
        }
        viewModelScope.launch {
            playerOpen.collect { open ->
                partySyncController.setPlayerOpen(open)
            }
        }
        viewModelScope.launch {
            partySyncController.guestMediaLoadRequests.collect { media ->
                handlePartyGuestMediaRequest(media)
            }
        }
        viewModelScope.launch {
            partySyncController.guestExitPlayerRequests.collect { reason ->
                if (playerOpen.value) {
                    closePlayer()
                    partySyncController.showNoticeBanner(reason, 3200L)
                }
            }
        }
    }

    private fun observeCoreAuth() {
        viewModelScope.launch {
            authRepository.getAccountStateFlow().collect { accountState ->
                account.value = accountState
                if (accountState.isAuthenticated && accountState.authKey != null) {
                    isRestoringSession.value = false
                    showAuthFlow.value = false
                    authInFlight = false
                    authRepository.saveAuthKeyAndEmail(accountState.authKey, accountState.email ?: "")
                    hasSavedAccount.value = true
                    refreshLibrary()
                    val email = accountState.email
                    if (!email.isNullOrBlank()) {
                        val hashedEmail = sha256(email)
                        com.posthog.PostHog.identify(hashedEmail)
                    }
                }
            }
        }
        viewModelScope.launch {
            authRepository.getProfileSettingsFlow().collect { settings ->
                profileSettings.value = settings
            }
        }
        viewModelScope.launch {
            authRepository.getTraktAuthFlow().collect { traktAuth ->
                if (traktAuth && !isTraktAuthenticated.value) {
                    com.posthog.PostHog.capture(event = "Trakt Authenticated")
                }
                isTraktAuthenticated.value = traktAuth
            }
        }
        viewModelScope.launch {
            core.events.collect { runtimeEvent ->
                val inner = runtimeEvent.event
                if (inner is RuntimeEvent.Event.CoreEvent && inner.value.type is Event.Type.Error && authInFlight) {
                    authInFlight = false
                    val message = (inner.value.type as Event.Type.Error).value.error
                    account.value = account.value.copy(isLoading = false, error = message)
                }
            }
        }
    }

    private fun observeStreamingServer() {
        viewModelScope.launch {
            core.streamingServerFlow().collect { server ->
                val content = server.settings.content
                if (content is com.stremio.core.models.LoadableSettings.Content.Ready) {
                    serverSettings.value = content.value
                }
            }
        }
        viewModelScope.launch {
            serverController.state.collect { state ->
                val stateName = when (state) {
                    is StreamingServerState.Ready -> "Ready"
                    is StreamingServerState.Failed -> "Failed"
                    StreamingServerState.Starting -> "Starting"
                    StreamingServerState.Stopped -> "Stopped"
                }
                com.posthog.PostHog.capture(
                    event = "Streaming Server State Changed",
                    properties = mapOf("new_state" to stateName)
                )

                if (state is StreamingServerState.Ready) {
                    core.reloadStreamingServer()
                    fetchStreamingServerSettingsDirectly()
                }
            }
        }
    }

    private suspend fun startServerInternal() {
        lastServerActivityMs = System.currentTimeMillis()
        val wasAlreadyReady = serverController.state.value is StreamingServerState.Ready
        serverController.start()
        when (val state = serverController.state.value) {
            is StreamingServerState.Ready -> {
                val settingsReady = core.getStreamingServer().settings.content is com.stremio.core.models.LoadableSettings.Content.Ready
                if (!wasAlreadyReady || !settingsReady) {
                    core.reloadStreamingServer()
                }
            }
            is StreamingServerState.Failed -> error(state.message)
            StreamingServerState.Starting -> error("Streaming server is still starting")
            StreamingServerState.Stopped -> error("Streaming server did not start")
        }
    }

    private suspend fun stopServerIfIdle() {
        // No-op: Server should run continuously as long as the app is running
    }

    fun fetchStreamingServerSettingsDirectly() {
        viewModelScope.launch {
            val currentState = serverController.state.value
            if (currentState is StreamingServerState.Ready) {
                val url = "${currentState.baseUrl}/settings"
                val settingsObj = withContext(Dispatchers.IO) {
                    try {
                        val connection = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                        connection.use { conn ->
                            conn.requestMethod = "GET"
                            conn.connectTimeout = 3000
                            conn.readTimeout = 3000
                            conn.setRequestProperty("Accept", "application/json")
                            if (conn.responseCode == 200) {
                                val body = conn.inputStream.bufferedReader().use { it.readText() }
                                JSONObject(body).optJSONObject("values")
                            } else {
                                null
                            }
                        }
                    } catch (e: Exception) {
                        Timber.e(e, "Failed to fetch settings directly from server")
                        null
                    }
                }
                if (settingsObj != null) {
                    val current = serverSettings.value
                    val newSettings = com.stremio.core.models.StreamingServer.Settings(
                        appPath = settingsObj.optString("appPath", current?.appPath ?: ""),
                        cacheRoot = settingsObj.optString("cacheRoot", current?.cacheRoot ?: ""),
                        serverVersion = settingsObj.optString("serverVersion", current?.serverVersion ?: ""),
                        remoteHttps = if (settingsObj.has("remoteHttps") && !settingsObj.isNull("remoteHttps")) settingsObj.optString("remoteHttps") else null,
                        transcodeProfile = if (settingsObj.has("transcodeProfile") && !settingsObj.isNull("transcodeProfile")) settingsObj.optString("transcodeProfile") else null,
                        cacheSize = if (settingsObj.has("cacheSize") && !settingsObj.isNull("cacheSize")) settingsObj.optDouble("cacheSize") else null,
                        proxyStreamsEnabled = settingsObj.optBoolean("proxyStreamsEnabled", current?.proxyStreamsEnabled ?: true),
                        btMaxConnections = settingsObj.optLong("btMaxConnections", current?.btMaxConnections ?: 200L),
                        btHandshakeTimeout = StremioCore.sanitizeBtTimeoutMs(
                            settingsObj.optLong("btHandshakeTimeout", current?.btHandshakeTimeout ?: 20_000L),
                            20_000L,
                        ),
                        btRequestTimeout = StremioCore.sanitizeBtTimeoutMs(
                            settingsObj.optLong("btRequestTimeout", current?.btRequestTimeout ?: 10_000L),
                            10_000L,
                        ),
                        btDownloadSpeedSoftLimit = settingsObj.optDouble("btDownloadSpeedSoftLimit", current?.btDownloadSpeedSoftLimit ?: 0.0),
                        btDownloadSpeedHardLimit = settingsObj.optDouble("btDownloadSpeedHardLimit", current?.btDownloadSpeedHardLimit ?: 0.0),
                        btMinPeersForStable = settingsObj.optLong("btMinPeersForStable", current?.btMinPeersForStable ?: 5L)
                    )
                    serverSettings.value = newSettings
                    isSeedingEnabled.value = settingsObj.optBoolean("seedingEnabled", true)
                }
            }
        }
    }

    fun updateProfileSettings(newSettings: com.stremio.core.types.profile.Profile.Settings) {
        val oldSettings = profileSettings.value
        if (oldSettings != null) {
            val changes = mutableMapOf<String, Any>()
            if (oldSettings.playerType != newSettings.playerType) {
                changes["playerType"] = newSettings.playerType ?: ""
            }
            if (oldSettings.subtitlesAutoSelect != newSettings.subtitlesAutoSelect) {
                changes["subtitlesAutoSelect"] = newSettings.subtitlesAutoSelect
            }
            if (oldSettings.subtitlesLanguage != newSettings.subtitlesLanguage) {
                changes["subtitlesLanguage"] = newSettings.subtitlesLanguage ?: ""
            }
            if (oldSettings.subtitlesSize != newSettings.subtitlesSize) {
                changes["subtitlesSize"] = newSettings.subtitlesSize
            }
            if (oldSettings.subtitlesTextColor != newSettings.subtitlesTextColor) {
                changes["subtitlesTextColor"] = newSettings.subtitlesTextColor
            }
            if (oldSettings.subtitlesBackgroundColor != newSettings.subtitlesBackgroundColor) {
                changes["subtitlesBackgroundColor"] = newSettings.subtitlesBackgroundColor
            }
            if (oldSettings.subtitlesOutlineColor != newSettings.subtitlesOutlineColor) {
                changes["subtitlesOutlineColor"] = newSettings.subtitlesOutlineColor
            }
            if (oldSettings.assSubtitlesStyling != newSettings.assSubtitlesStyling) {
                changes["assSubtitlesStyling"] = newSettings.assSubtitlesStyling
            }
            if (oldSettings.audioLanguage != newSettings.audioLanguage) {
                changes["audioLanguage"] = newSettings.audioLanguage ?: ""
            }
            if (oldSettings.audioPassthrough != newSettings.audioPassthrough) {
                changes["audioPassthrough"] = newSettings.audioPassthrough
            }
            if (oldSettings.surroundSound != newSettings.surroundSound) {
                changes["surroundSound"] = newSettings.surroundSound
            }
            if (oldSettings.playInBackground != newSettings.playInBackground) {
                changes["playInBackground"] = newSettings.playInBackground
            }
            if (oldSettings.hardwareDecoding != newSettings.hardwareDecoding) {
                changes["hardwareDecoding"] = newSettings.hardwareDecoding
            }
            if (oldSettings.frameRateMatchingStrategy != newSettings.frameRateMatchingStrategy) {
                changes["frameRateMatchingStrategy"] = newSettings.frameRateMatchingStrategy.name ?: ""
            }
            if (oldSettings.seekTimeDuration != newSettings.seekTimeDuration) {
                changes["seekTimeDuration"] = newSettings.seekTimeDuration
            }
            if (oldSettings.bingeWatching != newSettings.bingeWatching) {
                changes["bingeWatching"] = newSettings.bingeWatching
            }
            if (oldSettings.nextVideoNotificationDuration != newSettings.nextVideoNotificationDuration) {
                changes["nextVideoNotificationDuration"] = newSettings.nextVideoNotificationDuration
            }

            for ((key, value) in changes) {
                com.posthog.PostHog.capture(
                    event = "Setting Changed",
                    properties = mapOf(
                        "setting_name" to key,
                        "new_value" to value
                    )
                )
            }
        }
        viewModelScope.launch {
            authRepository.updateSettings(newSettings)
        }
    }

    fun updateStreamingServerSettings(newSettings: com.stremio.core.models.StreamingServer.Settings) {
        viewModelScope.launch {
            serverSettings.value = newSettings

            val currentState = serverController.state.value
            if (currentState is StreamingServerState.Ready) {
                val url = "${currentState.baseUrl}/settings"
                val posted = withContext(Dispatchers.IO) {
                    try {
                        val payloadObj = JSONObject().apply {
                            put("appPath", newSettings.appPath)
                            put("cacheRoot", newSettings.cacheRoot)
                            put("serverVersion", newSettings.serverVersion)
                            put("remoteHttps", newSettings.remoteHttps ?: JSONObject.NULL)
                            put("transcodeProfile", newSettings.transcodeProfile ?: JSONObject.NULL)
                            put("cacheSize", newSettings.cacheSize ?: JSONObject.NULL)
                            put("proxyStreamsEnabled", newSettings.proxyStreamsEnabled)
                            put("btMaxConnections", newSettings.btMaxConnections)
                            put("btHandshakeTimeout", newSettings.btHandshakeTimeout)
                            put("btRequestTimeout", newSettings.btRequestTimeout)
                            put("btDownloadSpeedSoftLimit", newSettings.btDownloadSpeedSoftLimit)
                            put("btDownloadSpeedHardLimit", newSettings.btDownloadSpeedHardLimit)
                            put("btMinPeersForStable", newSettings.btMinPeersForStable)
                            put("seedingEnabled", isSeedingEnabled.value)
                        }

                        val connection = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                        connection.use { conn ->
                            conn.requestMethod = "POST"
                            conn.connectTimeout = 3000
                            conn.readTimeout = 3000
                            conn.doOutput = true
                            conn.setRequestProperty("Content-Type", "application/json")
                            conn.setRequestProperty("Accept", "application/json")

                            conn.outputStream.use { os ->
                                os.write(payloadObj.toString().toByteArray(Charsets.UTF_8))
                            }

                            val responseCode = conn.responseCode
                            if (responseCode == 200) {
                                Timber.d("Successfully updated settings directly on server")
                                true
                            } else {
                                Timber.e("Failed to update settings directly on server: response code %d", responseCode)
                                false
                            }
                        }
                    } catch (e: Exception) {
                        Timber.e(e, "Error posting settings to server")
                        false
                    }
                }
                if (posted) {
                    core.reloadStreamingServer()
                }
            } else {
                core.updateStreamingServerSettings(newSettings)
            }
        }
    }

    fun setSeedingEnabled(enabled: Boolean) {
        viewModelScope.launch {
            isSeedingEnabled.value = enabled
            val currentSettings = serverSettings.value
            if (currentSettings != null) {
                updateStreamingServerSettings(currentSettings)
            }
        }
    }

    fun isAutoStartOnBoot(): Boolean = authRepository.isAutoStartOnBoot()
    fun setAutoStartOnBoot(enabled: Boolean) {
        authRepository.setAutoStartOnBoot(enabled)
        isAutoStartOnBoot.value = enabled
    }

    fun isServerInForeground(): Boolean = authRepository.isServerInForeground()
    fun setServerInForeground(enabled: Boolean) {
        val current = authRepository.isServerInForeground()
        if (current != enabled) {
            authRepository.setServerInForeground(enabled)
            isServerInForeground.value = enabled
            
            val packageManager = appContext.packageManager
            val intent = packageManager.getLaunchIntentForPackage(appContext.packageName)
            if (intent != null) {
                val componentName = intent.component
                val mainIntent = Intent.makeRestartActivityTask(componentName)
                val restarted = runCatching {
                    appContext.startActivity(mainIntent)
                    true
                }.getOrDefault(false)
                if (restarted) {
                    Runtime.getRuntime().exit(0)
                }
            }
        }
    }

    fun isMobileDataWarning(): Boolean = authRepository.isMobileDataWarning()
    fun setMobileDataWarning(enabled: Boolean) {
        authRepository.setMobileDataWarning(enabled)
        isMobileDataWarning.value = enabled
    }

    fun getSelectedFont(): AppFont = authRepository.getSelectedFont()
    fun setSelectedFont(font: AppFont) {
        authRepository.setSelectedFont(font)
        selectedFont.value = font
    }

    fun isKeepScreenOn(): Boolean = authRepository.isKeepScreenOn()
    fun setKeepScreenOn(enabled: Boolean) {
        authRepository.setKeepScreenOn(enabled)
        isKeepScreenOn.value = enabled
    }

    fun isAnalyticsEnabled(): Boolean = authRepository.isAnalyticsEnabled()
    fun setAnalyticsEnabled(enabled: Boolean) {
        authRepository.setAnalyticsEnabled(enabled)
        isAnalyticsEnabled.value = enabled
        
        if (enabled) {
            com.posthog.PostHog.optIn()
        } else {
            com.posthog.PostHog.optOut()
        }
    }

    fun setAutoUpdateEnabled(enabled: Boolean) {
        authRepository.setAutoUpdateEnabled(enabled)
        isAutoUpdateEnabled.value = enabled
        if (enabled) {
            maybeAutoCheckForUpdates()
        }
    }

    private fun maybeAutoCheckForUpdates() {
        if (!isAutoUpdateEnabled.value) return
        val lastCheckMs = authRepository.getLastUpdateCheckMs()
        if (System.currentTimeMillis() - lastCheckMs < UPDATE_CHECK_INTERVAL_MS) return
        checkForUpdates(manual = false)
    }

    fun checkForUpdates(manual: Boolean) {
        if (updateCheckJob?.isActive == true || _updateState.value is UpdateState.Downloading) return
        updateCheckJob = viewModelScope.launch {
            if (!manual) {
                if (!isAutoUpdateEnabled.value) return@launch
                val lastCheckMs = authRepository.getLastUpdateCheckMs()
                if (System.currentTimeMillis() - lastCheckMs < UPDATE_CHECK_INTERVAL_MS) return@launch
            }

            com.posthog.PostHog.capture(
                event = "Update Check Started",
                properties = mapOf("manual" to manual)
            )

            _updateState.value = UpdateState.Checking
            when (val result = runCatching { updateRepository.check() }.getOrElse { error ->
                UpdateState.Error(error.message ?: "Update check failed.")
            }) {
                is UpdateState.Available -> {
                    authRepository.setLastUpdateCheckMs(System.currentTimeMillis())
                    com.posthog.PostHog.capture(
                        event = "Update Check Finished",
                        properties = mapOf(
                            "status" to "Available",
                            "version" to result.info.tagName,
                            "manual" to manual
                        )
                    )
                    if (!manual && authRepository.getIgnoredUpdateVersion() == result.info.tagName) {
                        _updateState.value = UpdateState.Idle
                    } else {
                        _updateState.value = result
                    }
                }
                is UpdateState.UpToDate -> {
                    authRepository.setLastUpdateCheckMs(System.currentTimeMillis())
                    com.posthog.PostHog.capture(
                        event = "Update Check Finished",
                        properties = mapOf(
                            "status" to "UpToDate",
                            "manual" to manual
                        )
                    )
                    _updateState.value = result
                }
                is UpdateState.Error -> {
                    com.posthog.PostHog.capture(
                        event = "Update Check Finished",
                        properties = mapOf(
                            "status" to "Error",
                            "error_message" to result.message,
                            "manual" to manual
                        )
                    )
                    if (manual) {
                        _updateState.value = result
                    } else {
                        Timber.e("Auto update check failed: ${result.message}")
                        _updateState.value = UpdateState.Idle
                    }
                }
                else -> {
                    _updateState.value = result
                }
            }
        }
    }

    fun downloadAndInstallUpdate(info: UpdateInfo) {
        if (updateDownloadJob?.isActive == true || _updateState.value is UpdateState.Downloading) return
        _updateState.value = UpdateState.Downloading(
            bytesRead = 0L,
            totalBytes = null,
            progress = null,
        )
        updateDownloadJob = viewModelScope.launch {
            runCatching {
                val file = updateRepository.download(info) { bytesRead, totalBytes ->
                    _updateState.value = UpdateState.Downloading(
                        bytesRead = bytesRead,
                        totalBytes = totalBytes,
                        progress = totalBytes?.takeIf { it > 0L }?.let { bytesRead.toFloat() / it.toFloat() },
                    )
                }
                installDownloadedUpdate(file)
            }.onFailure { error ->
                Timber.e(error, "Failed to download update")
                _updateState.value = UpdateState.Error(error.message ?: "Update download failed.")
            }
        }
    }

    fun installDownloadedUpdate(file: File) {
        runCatching {
            val needsPermission = apkInstaller.install(file)
            _updateState.value = UpdateState.ReadyToInstall(
                file = file,
                needsUnknownSourcesPermission = needsPermission,
            )
        }.onFailure { error ->
            Timber.e(error, "Failed to launch APK installer")
            _updateState.value = UpdateState.Error(error.message ?: "Could not open the system installer.")
        }
    }

    fun ignoreUpdate(tagName: String) {
        authRepository.setIgnoredUpdateVersion(tagName)
        _updateState.value = UpdateState.Idle
    }

    fun dismissUpdateDialog() {
        _updateState.value = UpdateState.Idle
    }

    fun acknowledgeAnalyticsDisclosure(enableAnalytics: Boolean) {
        authRepository.setAnalyticsDisclosureAcknowledged(true)
        showAnalyticsDisclosure.value = false
        setAnalyticsEnabled(enableAnalytics)
    }

    fun showAnalyticsDisclosure() {
        showAnalyticsDisclosure.value = true
    }

    fun setMinSeedsThreshold(value: Int) {
        authRepository.setMinSeedsThreshold(value)
        minSeedsThreshold.value = value
    }

    fun setMinDownloadSpeedBps(value: Long) {
        authRepository.setMinDownloadSpeedBps(value)
        minDownloadSpeedBps.value = value
    }

    fun setPreferredQuality(value: String) {
        authRepository.setPreferredQuality(value)
        preferredQuality.value = value
    }

    fun setGlobalUiStyle(value: String) {
        authRepository.setGlobalUiStyle(value)
        globalUiStyle.value = authRepository.getGlobalUiStyle()
    }

    fun setPlayerUiStyle(value: String) {
        authRepository.setPlayerUiStyle(value)
        playerUiStyle.value = authRepository.getPlayerUiStyle()
    }

    fun setGlassEffectsMode(value: String) {
        val resolved = when (value) {
            "full" -> "full"
            "static" -> "static"
            else -> "balanced"
        }
        authRepository.setGlassEffectsMode(resolved)
        glassEffectsMode.value = resolved
    }

    fun setGlobalGlassAlpha(value: Float) {
        authRepository.setGlobalGlassAlpha(value)
        globalGlassAlpha.value = value
    }

    fun setAdaptiveGlassContrastEnabled(enabled: Boolean) {
        authRepository.setAdaptiveGlassContrastEnabled(enabled)
        adaptiveGlassContrast.value = enabled
    }

    fun setGlassHapticsEnabled(enabled: Boolean) {
        authRepository.setGlassHapticsEnabled(enabled)
        glassHapticsEnabled.value = enabled
    }

    fun setHapticsIntensity(value: String) {
        authRepository.setHapticsIntensity(value)
        hapticsIntensity.value = value
    }

    fun setLiquidGlassTuning(value: LiquidGlassTuning) {
        val tuning = value.clamped()
        authRepository.setLiquidGlassTuning(tuning)
        liquidGlassTuning.value = tuning
    }

    fun resetLiquidGlassTuning() {
        setLiquidGlassTuning(LiquidGlassTuning())
    }

    fun setAutoSwitchOnDeadStream(enabled: Boolean) {
        authRepository.setAutoSwitchOnDeadStream(enabled)
        isAutoSwitchOnDeadStream.value = enabled
    }

    fun isTraktAuthenticated(): Boolean = authRepository.isTraktAuthenticated()

    fun authenticateTrakt(context: Context) {
        authRepository.authenticateTrakt(context)
    }

    fun logoutTrakt() {
        viewModelScope.launch {
            authRepository.logoutTrakt()
        }
        com.posthog.PostHog.capture(event = "Trakt Logged Out")
    }

    fun installTraktAddon() {
        viewModelScope.launch {
            authRepository.installTraktAddon()
        }
        com.posthog.PostHog.capture(event = "Trakt Addon Installed")
    }

    private fun restoreCoreSession() {
        if (authRepository.isAuthenticated()) {
            isRestoringSession.value = false
            return
        }
        val authKey = authRepository.getSavedAuthKey()
        if (!authKey.isNullOrBlank() && authKey != "mock_auth_key") {
            hasSavedAccount.value = true
            if (!watchProgressSyncManager.isOnlineFlow.value) {
                isRestoringSession.value = false
                viewModelScope.launch {
                    runCatching { authRepository.loginWithToken(authKey) }
                }
                return
            }
            isRestoringSession.value = true
            viewModelScope.launch {
                try {
                    val authError = withTimeoutOrNull(5_000L) {
                        val outcomeDeferred = async(start = CoroutineStart.UNDISPATCHED) {
                            merge(
                                authRepository.getAccountStateFlow()
                                    .filter { it.isAuthenticated }
                                    .map { null as String? },
                                core.events.mapNotNull { runtimeEvent ->
                                    val inner = runtimeEvent.event
                                    if (inner is RuntimeEvent.Event.CoreEvent && inner.value.type is Event.Type.Error) {
                                        (inner.value.type as Event.Type.Error).value.error.ifBlank { "Session expired" }
                                    } else {
                                        null
                                    }
                                },
                            ).first()
                        }
                        if (!authRepository.isAuthenticated()) {
                            runCatching { authRepository.loginWithToken(authKey) }
                        }
                        outcomeDeferred.await()
                    }
                    if (authError != null &&
                        watchProgressSyncManager.isOnlineFlow.value &&
                        !authRepository.isAuthenticated()
                    ) {
                        authRepository.clearSavedSession()
                        hasSavedAccount.value = false
                        account.value = AccountUiState(error = authError)
                    }
                } finally {
                    isRestoringSession.value = false
                }
            }
        } else {
            isRestoringSession.value = false
        }
    }

    private fun observeBoard() {
        viewModelScope.launch {
            boardRepository.getBoardFlow()
                .map { board -> board to boardRepository.extractBoardShelves(board) }
                .flowOn(Dispatchers.Default)
                .collect { (board, shelves) ->
                    cachedBoard = board
                    boardShelves.value = shelves
                    if (board.catalogs.isNotEmpty()) {
                        val toPreload = board.catalogs.take(5)
                            .flatMap { catalog -> catalog.pages.filter { it.content == null } }
                            .map { it.request.toString() }
                            .filter { it !in requestedRequests }
                        if (toPreload.isNotEmpty()) {
                            requestedRequests.addAll(toPreload)
                            boardRepository.loadBoardRange(0, minOf(board.catalogs.size - 1, 4))
                        }
                    }
                }
        }
    }

    fun onShelfVisible(shelfIndex: Int) {
        val board = cachedBoard ?: return
        var currentShelfIdx = 0
        var foundCatalogIdx = -1
        for (cIdx in board.catalogs.indices) {
            val catalog = board.catalogs[cIdx]
            val pageCount = catalog.pages.size
            if (shelfIndex >= currentShelfIdx && shelfIndex < currentShelfIdx + pageCount) {
                foundCatalogIdx = cIdx
                break
            }
            currentShelfIdx += pageCount
        }
        if (foundCatalogIdx != -1) {
            val start = foundCatalogIdx
            val end = minOf(foundCatalogIdx + 2, board.catalogs.size - 1)
            var needLoad = false
            for (i in start..end) {
                if (i in board.catalogs.indices) {
                    val catalog = board.catalogs[i]
                    for (page in catalog.pages) {
                        if (page.content == null) {
                            val reqStr = page.request.toString()
                            if (!requestedRequests.contains(reqStr)) {
                                requestedRequests.add(reqStr)
                                needLoad = true
                            }
                        }
                    }
                }
            }
            if (needLoad) {
                Timber.d("onShelfVisible(%d): catalogIndex=%d. Loading range %d..%d", shelfIndex, foundCatalogIdx, start, end)
                boardRepository.loadBoardRange(start, end)
            }
        }
    }

    private fun observeContinueWatching() {
        viewModelScope.launch {
            boardRepository.getContinueWatchingFlow().collect { cwShelf ->
                continueWatching.value = cwShelf
            }
        }
    }

    private fun observeDiscover() {
        viewModelScope.launch {
            catalogRepository.getDiscoverFlow().collect { discover ->
                discoverCatalogWithFilters.value = discover
                var req = discoverCatalogRequest.value
                if (req == null) {
                    val movieType = discover.selectable.types.find { it.type.lowercase() == "movie" }
                    if (movieType != null) {
                        req = movieType.request
                    } else {
                        req = discover.selected?.request
                    }
                    if (req == null && discover.selectable.types.isNotEmpty()) {
                        req = discover.selectable.types.first().request
                    }
                    if (req != null) {
                        discoverCatalogRequest.value = req
                        discoverCatalogTitle.value = "Discover"
                        catalogRepository.loadDiscover(req)
                    }
                }

                val currentReq = discoverCatalogRequest.value
                if (currentReq != null && (discover.selected?.request == currentReq)) {
                    val items = catalogRepository.extractDiscoverItems(discover)
                    val isLoading = discover.catalog.pages.any { it.content is com.stremio.core.models.LoadablePage.Content.Loading || it.content == null }
                    val error = if (items.isEmpty() && !isLoading) {
                        discover.catalog.pages.mapNotNull {
                            (it.content as? com.stremio.core.models.LoadablePage.Content.Error)?.value?.message
                        }.firstOrNull()
                    } else {
                        null
                    }
                    discoverCatalog.value = CatalogShelf(
                        title = discoverCatalogTitle.value ?: "Discover",
                        items = items,
                        isLoading = isLoading,
                        error = error,
                        seeAllRequest = currentReq
                    )
                }
            }
        }
    }

    private fun observeLibrary() {
        viewModelScope.launch {
            catalogRepository.getLibraryFlow().collect { libraryWithFiltersVal ->
                libraryWithFilters.value = libraryWithFiltersVal
            }
        }
        viewModelScope.launch {
            catalogRepository.getLibraryShelfFlow().collect { shelf ->
                library.value = shelf
            }
        }
    }

    fun openDiscoverCatalog(request: com.stremio.core.types.addon.ResourceRequest, title: String) {
        if (isSearchOpen.value) {
            if (searchQuery.value.trim().length >= 2) {
                recordSearchHistory(searchQuery.value)
            }
            searchJob?.cancel()
            searchJob = null
            isSearchOpen.value = false
        }
        isDiscoverSeeAll.value = true
        discoverCatalogRequest.value = request
        discoverCatalogTitle.value = title
        discoverCatalog.value = CatalogShelf(title = title, isLoading = true, seeAllRequest = request)
        selectedSection.value = MainSection.Discover
        catalogRepository.loadDiscover(request)
    }

    fun closeDiscoverCatalog() {
        isDiscoverSeeAll.value = false
        discoverCatalogRequest.value = null
        discoverCatalogTitle.value = null
        discoverCatalog.value = CatalogShelf(title = "Discover", isLoading = false)
        selectedSection.value = MainSection.Home
    }

    fun openStreams(item: CatalogItem) {
        streamsJob?.cancel()
        failedStreamKeys.clear()
        if (item.type != "series") {
            val completedOffline = downloadQueueManager.getCompletedDownload(item.id)
            if (completedOffline != null && !watchProgressSyncManager.isOnlineFlow.value) {
                playOfflineDownload(completedOffline)
                return
            }
        }
        val rememberedSelection = localContinueWatchingStreamSelection(item)
        if (rememberedSelection != null && watchProgressSyncManager.isOnlineFlow.value) {
            openRememberedContinueWatchingStream(item, rememberedSelection)
            return
        }

        streamsJob = launchStreamsMenuJob(item, forDownloadMode = false)
    }

    private fun openRememberedContinueWatchingStream(item: CatalogItem, rememberedSelection: LocalStreamSelection) {
        val isSeries = item.type == "series"
        streams.value = StreamsUiState(
            forItem = item,
            isOpen = false,
            isLoading = true,
            isSeries = isSeries,
            selectedVideoId = if (isSeries) item.continueWatchingVideoId else null,
        )

        streamsJob = viewModelScope.launch {
            runCatching { startServerInternal() }

            val videoId = if (isSeries) item.continueWatchingVideoId else null
            var latestOptions: List<StreamOption> = emptyList()
            val matchedOption = runCatching {
                withTimeoutOrNull(10_000L) {
                    var found: StreamOption? = null
                    val collector = launch {
                        catalogRepository.getMetaDetailsFlow(
                            type = item.type,
                            id = item.id,
                            videoId = videoId,
                            guessStreamPath = !isSeries,
                        ).collect { details ->
                            if (isSeries && videoId != null) {
                                episodeDisplayInfo(details, videoId)?.let { episode ->
                                    streams.value = streams.value.copy(
                                        selectedEpisodeLabel = episode.label,
                                        releaseDateLabel = episode.releaseDate,
                                    )
                                }
                            }
                            val options = catalogRepository.extractStreams(details, expectedVideoId = videoId)
                                .mapIndexed { index, coreStream -> buildStreamOption(index, coreStream) }
                            if (options.isNotEmpty()) {
                                latestOptions = options
                            }
                            val match = options.firstOrNull { rememberedSelection.matches(it) }
                            if (match != null) {
                                found = match
                                cancel()
                            } else {
                                val allDone = details.streams.isNotEmpty() &&
                                    details.streams.none { it.content is com.stremio.core.models.LoadableStreams.Content.Loading }
                                if (allDone) {
                                    found = null
                                    cancel()
                                }
                            }
                        }
                    }
                    try {
                        collector.join()
                    } finally {
                        collector.cancel()
                    }
                    found
                }
            }.getOrNull()

            if (matchedOption != null) {
                streams.value = streams.value.copy(streams = latestOptions)
                playStream(matchedOption)
            } else {
                streams.value = StreamsUiState()
                streamsJob = launchStreamsMenuJob(item)
            }
        }
    }

    private fun localContinueWatchingStreamSelection(item: CatalogItem): LocalStreamSelection? {
        if (!item.isContinueWatching) return null
        val videoId = continueWatchingVideoKey(item)
        return authRepository.getLocalStreamSelection(item.type, item.id, videoId)
    }

    private fun continueWatchingVideoKey(item: CatalogItem): String {
        return item.continueWatchingVideoId?.takeIf { it.isNotBlank() } ?: item.id
    }

    private fun launchStreamsMenuJob(item: CatalogItem, forDownloadMode: Boolean = false): Job {
        val isSeries = item.type == "series"
        val isOnline = watchProgressSyncManager.isOnlineFlow.value
        val downloadedForSeries = if (isSeries) {
            downloadQueueManager.downloadsFlow.value.filter { it.metaId == item.id }
        } else {
            emptyList()
        }
        val initialSeasons = downloadedForSeries.mapNotNull { it.season }.filter { it > 0 }.distinct().sorted()
        val savedSeason = if (isSeries) getSavedSelectedSeason(item.id) else null
        val initialSeason = savedSeason?.takeIf { initialSeasons.isEmpty() || initialSeasons.contains(it) }
            ?: initialSeasons.firstOrNull()

        streams.value = StreamsUiState(
            forItem = item,
            isOpen = true,
            isLoading = isOnline,
            isSeries = isSeries,
            seasons = initialSeasons,
            selectedSeason = initialSeason,
            forDownloadMode = forDownloadMode,
            error = if (!isSeries && !isOnline) {
                "Device is offline. Connect to the internet to browse remote streams."
            } else {
                null
            },
        )

        return viewModelScope.launch {
            val offlineEpisodes = if (isSeries) {
                withContext(Dispatchers.IO) { parseOfflineEpisodesForSeries(item.id) }
            } else {
                emptyList()
            }
            if (isSeries && offlineEpisodes.isNotEmpty() && streams.value.isOpen && streams.value.forItem?.id == item.id) {
                val offlineSeasons = offlineEpisodes.map { it.season }.filter { it > 0 }.distinct().sorted()
                val chosenSeason = streams.value.selectedSeason
                    ?: savedSeason?.takeIf { offlineSeasons.isEmpty() || offlineSeasons.contains(it) }
                    ?: offlineSeasons.firstOrNull()
                if (streams.value.episodes.isEmpty()) {
                    streams.value = streams.value.copy(
                        episodes = offlineEpisodes,
                        seasons = offlineSeasons,
                        selectedSeason = chosenSeason,
                        isLoading = isOnline,
                    )
                }
            }
            if (!isOnline) {
                if (isSeries && offlineEpisodes.isEmpty() && streams.value.isOpen && streams.value.forItem?.id == item.id) {
                    streams.value = streams.value.copy(
                        isLoading = false,
                        error = "No offline episodes found for this series.",
                    )
                }
                return@launch
            }
            runCatching { startServerInternal() }

            if (isSeries) {
                val collector = launch {
                    catalogRepository.getMetaDetailsFlow(type = item.type, id = item.id, videoId = null, guessStreamPath = false)
                        .collect { details ->
                            val videos = catalogRepository.extractVideos(details)
                            if (videos.isNotEmpty()) {
                                val cachedMeta = withContext(Dispatchers.IO) {
                                    downloadQueueManager.database.getMediaMeta(item.id)
                                }
                                val cachedWatchedIds = cachedMeta?.episodes.orEmpty()
                                    .filter { it.watched }
                                    .map { it.videoId }
                                    .toSet()
                                if (cachedWatchedIds.isNotEmpty() && restoredWatchHistoryMetaIds.add(item.id)) {
                                    val videosToRestore = videos.filter { !it.watched && it.id in cachedWatchedIds }
                                    if (videosToRestore.isNotEmpty()) {
                                        videosToRestore.forEach { v ->
                                            core.markVideoAsWatched(v, true)
                                        }
                                        viewModelScope.launch {
                                            runCatching { core.syncLibrary() }
                                        }
                                    }
                                }
                                val seasons = videos.mapNotNull { it.seriesInfo?.season?.toInt() }.distinct().sorted()
                                val defaultSeason = defaultSeasonForVideos(videos) ?: seasons.firstOrNull()
                                val episodes = videos.map { video ->
                                    EpisodeOption(
                                        videoId = video.id,
                                        season = video.seriesInfo?.season?.toInt() ?: 0,
                                        episode = video.seriesInfo?.episode?.toInt() ?: 0,
                                        title = video.title,
                                        thumbnail = video.thumbnail,
                                        releaseDate = formatReleaseDate(video.released),
                                        watched = video.watched || (video.id in cachedWatchedIds),
                                        isCurrent = video.currentVideo,
                                    )
                                }
                                val chosenSeason = streams.value.selectedSeason
                                    ?: savedSeason?.takeIf { seasons.contains(it) }
                                    ?: defaultSeason
                                if (streams.value.isOpen && streams.value.forItem?.id == item.id) {
                                    streams.value = streams.value.copy(
                                        isLoading = false,
                                        episodes = episodes,
                                        seasons = seasons,
                                        selectedSeason = chosenSeason,
                                        error = null,
                                    )
                                }
                            }
                        }
                }
                try {
                    withTimeoutOrNull(15_000) { collector.join() }
                } finally {
                    collector.cancel()
                }
                if (streams.value.isOpen && streams.value.forItem?.id == item.id && streams.value.isLoading) {
                    streams.value = streams.value.copy(
                        isLoading = false,
                        error = if (streams.value.episodes.isEmpty()) "No episodes found." else null,
                    )
                }
            } else {
                val collector = launch {
                    catalogRepository.getMetaDetailsFlow(type = item.type, id = item.id, videoId = null, guessStreamPath = true)
                        .collect { details ->
                            val options = catalogRepository.extractStreams(details).mapIndexed { index, coreStream ->
                                buildStreamOption(index, coreStream)
                            }
                            if (streams.value.isOpen && streams.value.forItem?.id == item.id) {
                                streams.value = streams.value.copy(
                                    streams = options,
                                    releaseDateLabel = movieReleaseDate(details),
                                    isLoading = options.isEmpty(),
                                )
                            }
                        }
                }
                try {
                    withTimeoutOrNull(30_000) { collector.join() }
                } finally {
                    collector.cancel()
                }
                if (streams.value.isOpen && streams.value.forItem?.id == item.id && streams.value.isLoading) {
                    streams.value = streams.value.copy(
                        isLoading = false,
                        error = if (streams.value.streams.isEmpty()) "No streams found. Install a stream addon to watch." else null,
                    )
                }
            }
        }
    }

    fun selectEpisode(episode: EpisodeOption) {
        val item = streams.value.forItem ?: return
        failedStreamKeys.clear()
        val completedOffline = downloadQueueManager.getCompletedDownload(episode.videoId)
        if (!streams.value.forDownloadMode &&
            completedOffline != null &&
            !watchProgressSyncManager.isOnlineFlow.value
        ) {
            playOfflineDownload(completedOffline)
            return
        }
        streamsJob?.cancel()
        streams.value = streams.value.copy(
            selectedVideoId = episode.videoId,
            selectedEpisodeLabel = episodeDisplayLabel(episode.season, episode.episode, episode.title),
            releaseDateLabel = episode.releaseDate,
            isLoading = watchProgressSyncManager.isOnlineFlow.value,
            streams = emptyList(),
            error = if (!watchProgressSyncManager.isOnlineFlow.value) {
                "This episode is not downloaded for offline playback."
            } else {
                null
            },
        )
        if (!watchProgressSyncManager.isOnlineFlow.value) return
        streamsJob = viewModelScope.launch {
            runCatching { startServerInternal() }
            val collector = launch {
                catalogRepository.getMetaDetailsFlow(type = item.type, id = item.id, videoId = episode.videoId, guessStreamPath = false)
                    .collect { details ->
                        val options = catalogRepository.extractStreams(details, expectedVideoId = episode.videoId)
                            .mapIndexed { index, coreStream ->
                                buildStreamOption(index, coreStream)
                            }
                        if (streams.value.isOpen && streams.value.forItem?.id == item.id && streams.value.selectedVideoId == episode.videoId) {
                            streams.value = streams.value.copy(
                                streams = options,
                                isLoading = options.isEmpty(),
                            )
                        }
                    }
            }
            try {
                withTimeoutOrNull(30_000) { collector.join() }
            } finally {
                collector.cancel()
            }
            if (streams.value.isOpen && streams.value.forItem?.id == item.id && streams.value.selectedVideoId == episode.videoId && streams.value.isLoading) {
                streams.value = streams.value.copy(
                    isLoading = false,
                    error = if (streams.value.streams.isEmpty()) "No streams found. Install a stream addon to watch." else null,
                )
            }
        }
    }

    private val seriesPrefs by lazy {
        appContext.getSharedPreferences("stremio_series_prefs", android.content.Context.MODE_PRIVATE)
    }

    fun getSavedSelectedSeason(metaId: String): Int? {
        val s = seriesPrefs.getInt("season_$metaId", -1)
        return if (s > 0) s else null
    }

    fun saveSelectedSeason(metaId: String, season: Int) {
        seriesPrefs.edit().putInt("season_$metaId", season).apply()
    }

    fun selectSeason(season: Int) {
        val item = streams.value.forItem ?: selectedDetails.value?.item
        if (item != null) {
            saveSelectedSeason(item.id, season)
        }
        streams.value = streams.value.copy(selectedSeason = season)
    }

    fun selectStreamProvider(provider: String?) {
        streams.value = streams.value.copy(selectedProvider = provider)
    }

    fun selectStreamSortCriterion(criterion: StreamSortCriterion) {
        streams.value = streams.value.copy(sortCriterion = criterion)
    }

    fun backToEpisodes() {
        streamsJob?.cancel()
        streamsJob = null
        failedStreamKeys.clear()
        streams.value = streams.value.copy(
            selectedVideoId = null,
            selectedEpisodeLabel = null,
            releaseDateLabel = null,
            streams = emptyList(),
            selectedProvider = null,
            isLoading = false,
            isResolving = false,
            forDownloadMode = false,
            promptTorrentFamilyNotice = false,
            error = null,
        )
    }

    private fun defaultSeasonForVideos(videos: List<com.stremio.core.types.resource.Video>): Int? {
        val currentVideo = videos.firstOrNull { it.currentVideo }
        val lastProgressedVideo = videos
            .filter { it.watched || (it.progress ?: 0.0) > 0.0 }
            .maxWithOrNull(
                compareBy<com.stremio.core.types.resource.Video> { it.seriesInfo?.season ?: 0L }
                    .thenBy { it.seriesInfo?.episode ?: 0L }
            )
        return (currentVideo ?: lastProgressedVideo)?.seriesInfo?.season?.toInt()
    }

    private fun movieReleaseDate(details: com.stremio.core.models.MetaDetails): String? {
        val content = details.metaItem?.content
        return if (content is com.stremio.core.models.LoadableMetaItem.Content.Ready) {
            formatReleaseDate(content.value.released) ?: content.value.releaseInfo
        } else {
            streams.value.forItem?.releaseInfo
        }
    }

    private data class EpisodeDisplayInfo(
        val label: String,
        val releaseDate: String?,
    )

    private fun episodeDisplayInfo(
        details: com.stremio.core.models.MetaDetails,
        videoId: String,
    ): EpisodeDisplayInfo? {
        return catalogRepository.extractVideos(details)
            .firstOrNull { it.id == videoId }
            ?.let { video ->
                EpisodeDisplayInfo(
                    label = episodeDisplayLabel(
                        season = video.seriesInfo?.season?.toInt(),
                        episode = video.seriesInfo?.episode?.toInt(),
                        title = video.title,
                    ) ?: video.title,
                    releaseDate = formatReleaseDate(video.released),
                )
            }
    }

    private fun episodeDisplayLabel(season: Int?, episode: Int?, title: String?): String? {
        val cleanTitle = title?.takeIf { it.isNotBlank() }
        val number = if ((season ?: 0) > 0 && (episode ?: 0) > 0) {
            "S${season}E${episode}"
        } else {
            null
        }
        return listOfNotNull(cleanTitle, number)
            .joinToString(" · ")
            .takeIf { it.isNotBlank() }
    }

    private fun playbackDisplayTitle(): String? {
        val current = streams.value
        val item = current.forItem ?: return null
        return if (current.isSeries) {
            current.selectedEpisodeLabel?.takeIf { it.isNotBlank() } ?: item.name
        } else {
            item.name
        }
    }

    private fun formatReleaseDate(timestamp: pbandk.wkt.Timestamp?): String? {
        val seconds = timestamp?.seconds ?: return null
        if (seconds <= 0L) return null
        return SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).apply {
            timeZone = TimeZone.getDefault()
        }.format(Date(seconds * 1000L))
    }

    private fun buildStreamOption(index: Int, coreStream: CoreStream): StreamOption {
        val filename = coreStream.stream.behaviorHints.filename?.takeIf { it.isNotBlank() }
        val streamDesc = coreStream.stream.description?.takeIf { it.isNotBlank() }
        val rawDescription = when {
            filename != null && streamDesc != null -> {
                if (streamDesc.contains(filename)) streamDesc else "$filename\n$streamDesc"
            }
            filename != null -> filename
            streamDesc != null -> streamDesc
            else -> coreStream.stream.thumbnail
        }
        val parsed = parseStreamDescription(rawDescription)
        val rawQuality = coreStream.stream.name?.let { name ->
            val resolutions = listOf("2160p", "4k", "uhd", "1080p", "fhd", "720p", "480p")
            resolutions.firstOrNull { name.contains(it, ignoreCase = true) }
        }
        val quality = normalizeQuality(rawQuality) ?: normalizeQuality(parsed.cleanDescription)
        return StreamOption(
            key = "$index-${coreStream.addonTitle}-${coreStream.stream.name ?: ""}-${rawDescription ?: ""}",
            name = coreStream.stream.name?.takeIf { it.isNotBlank() } ?: coreStream.addonTitle,
            description = rawDescription,
            addonTitle = coreStream.addonTitle,
            quality = quality,
            core = coreStream,
            seeds = parsed.seeds,
            size = parsed.size,
            origin = parsed.origin,
            cleanDescription = parsed.cleanDescription,
        )
    }

    fun closeStreams() {
        streamsJob?.cancel()
        streamsJob = null
        seasonPreviewJob?.cancel()
        seasonPreviewJob = null
        failedStreamKeys.clear()
        streams.value = StreamsUiState()
    }

    fun playStream(option: StreamOption) {
        if (isMobileDataWarning.value && isUsingMobileData()) {
            pendingMobileDataStream.value = option
        } else {
            proceedWithPlayback(option)
        }
    }

    fun confirmMobileDataPlayback() {
        val option = pendingMobileDataStream.value ?: return
        pendingMobileDataStream.value = null
        proceedWithPlayback(option)
    }

    fun cancelMobileDataPlayback() {
        pendingMobileDataStream.value = null
    }

    private fun isUsingMobileData(): Boolean {
        val connectivityManager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return false
        val activeNetwork = connectivityManager.activeNetwork ?: return false
        val capabilities = connectivityManager.getNetworkCapabilities(activeNetwork) ?: return false
        return capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)
    }

    private fun resetPlaybackTransientState() {
        activeOfflineDownload = null
        smartNextEpisodeTriggeredForVideoId = null
        nextVideo.value = null
        showNextVideoPopup.value = false
        dismissedNextVideoId = null
        lastTimeReportMs = 0L
        showNoSeedsBanner.value = false
        noSeedsReason.value = null
        unhealthySinceMs = null
    }

    private fun proceedWithPlayback(option: StreamOption) {
        playJob?.cancel()
        subtitleObserverJob?.cancel()
        val targetTitle = playbackDisplayTitle() ?: option.name
        val hadStreamsSheetContext = streams.value.isOpen || streams.value.forItem != null
        resetPlaybackTransientState()
        streams.value = streams.value.copy(isResolving = false, isOpen = false, error = null)
        playbackRepository.beginResolving(targetTitle)
        playerOpen.value = true
        playJob = viewModelScope.launch {
            val engine = PlayerEngine.fromProfileValue(profileSettings.value?.playerType)
            if (streamRequiresLocalServer(option)) {
                runCatching { startServerInternal() }
                    .onFailure { error ->
                        val errorMsg = "Streaming server failed to start: ${error.message ?: "Unknown error"}"
                        playbackRepository.release()
                        playerOpen.value = false
                        com.posthog.PostHog.capture(
                            event = "Stream Playback Failed",
                            properties = mapOf(
                                "player_engine" to engine.name,
                                "error_message" to errorMsg
                            )
                        )
                        streams.value = streams.value.copy(
                            isOpen = hadStreamsSheetContext || streams.value.forItem != null,
                            isLoading = false,
                            isResolving = false,
                            error = errorMsg,
                        )
                        return@launch
                    }
            }
            val loaded = playbackRepository.resolveAndLoadStream(
                option = option,
                engine = engine,
                displayTitle = targetTitle,
            )
            if (!loaded) {
                playbackRepository.release()
                playerOpen.value = false
                com.posthog.PostHog.capture(
                    event = "Stream Playback Failed",
                    properties = mapOf(
                        "player_engine" to engine.name,
                        "error_message" to "Could not resolve a playable stream."
                    )
                )
                streams.value = streams.value.copy(
                    isOpen = hadStreamsSheetContext || streams.value.forItem != null,
                    isLoading = false,
                    isResolving = false,
                    error = "Could not resolve a playable stream.",
                )
                return@launch
            }
            com.posthog.PostHog.capture(
                event = "Stream Playback Started",
                properties = mapOf(
                    "stream_type" to option.addonTitle,
                    "player_engine" to engine.name,
                    "is_resolving" to streamRequiresLocalServer(option)
                )
            )
            rememberLocalStreamSelection(option)
            lastPlayedOption = option
            observeAddonSubtitlesForPlayback()
            startHealthWatch(option)
            val currentStreams = streams.value
            val contentType = currentStreams.forItem?.type
                ?: option.core.metaRequest?.path?.type
                ?: option.core.streamRequest.path.type
            val metaId = currentStreams.forItem?.id
                ?: option.core.metaRequest?.path?.id
                ?: option.core.streamRequest.path.id.substringBefore(':')
            val videoId = currentStreams.selectedVideoId
                ?: option.core.streamRequest.path.id
                ?: currentStreams.forItem?.continueWatchingVideoId
                ?: metaId
            val sanitized = PartySyncMediaSanitizer.fromStreamOption(
                option = option,
                contentType = contentType,
                metaId = metaId,
                videoId = videoId,
                displayTitle = targetTitle,
                addonBaseUrl = option.core.streamRequest.base,
            )
            partySyncController.setActiveMedia(sanitized)
        }
    }

    private fun streamRequiresLocalServer(option: StreamOption): Boolean {
        if (option.core.stream.source is com.stremio.core.types.resource.Stream.Source.Tramvai) {
            return true
        }
        val directUrl = runCatching { core.directUrl(option.core.stream) }.getOrNull()
        return directUrl?.startsWith(StremioCore.STREAMING_SERVER_BASE) == true
    }

    private fun rememberLocalStreamSelection(option: StreamOption) {
        val currentStreams = streams.value
        val item = currentStreams.forItem ?: return
        val videoId = currentStreams.selectedVideoId
            ?: item.continueWatchingVideoId
            ?: item.id
        authRepository.rememberLocalStreamSelection(item.type, item.id, videoId, option)
    }

    fun closePlayer() {
        playJob?.cancel()
        playJob = null
        nextVideoJob?.cancel()
        nextVideoJob = null
        subtitleObserverJob?.cancel()
        subtitleObserverJob = null
        noSeedsPollJob?.cancel()
        noSeedsPollJob = null
        failedStreamKeys.clear()
        resetPlaybackTransientState()
        playbackRepository.release()
        playerOpen.value = false

        lastServerActivityMs = 0L
        viewModelScope.launch {
            stopServerIfIdle()
        }
    }

    /** Polls live torrent health for a torrent stream and surfaces a fallback when it's dead/too slow. */
    private fun startHealthWatch(option: StreamOption) {
        noSeedsPollJob?.cancel()
        unhealthySinceMs = null
        val source = option.core.stream.source
        if (source !is com.stremio.core.types.resource.Stream.Source.Tramvai) return
        val infoHash = source.value.infoHash.trim().lowercase()
        val fileIndex = source.value.fileIdx ?: StremioCore.STREAMING_SERVER_AUTO_FILE_INDEX

        noSeedsPollJob = viewModelScope.launch {
            while (true) {
                playbackRepository.requestStreamStatistics(infoHash, fileIndex)
                // Local JNI/HTTP roundtrip to the on-device streaming server; comfortably finishes well under this.
                delay(800)
                val stats = playbackRepository.getStreamStatistics()
                if (stats != null && stats.infoHash.equals(infoHash, ignoreCase = true)) {
                    val tooFewSeeds = stats.peers < minSeedsThreshold.value
                    val tooSlow = minDownloadSpeedBps.value > 0 && stats.downloadSpeed < minDownloadSpeedBps.value
                    val isNearComplete = stats.streamProgress >= 0.95
                    if ((tooFewSeeds || tooSlow) && !isNearComplete) {
                        val since = unhealthySinceMs ?: System.currentTimeMillis().also { unhealthySinceMs = it }
                        if (System.currentTimeMillis() - since >= 20_000) {
                            val reason = if (tooFewSeeds) "No seeds found for this stream." else "This stream is downloading too slowly."
                            if (isAutoSwitchOnDeadStream.value && playNextBestStream()) {
                                return@launch
                            }
                            noSeedsReason.value = reason
                            showNoSeedsBanner.value = true
                        }
                    } else {
                        unhealthySinceMs = null
                        showNoSeedsBanner.value = false
                    }
                }
                delay(2_200)
            }
        }
    }

    /** Switches to the best remaining candidate stream, ranked by seeds then closeness to the preferred quality. Returns false if there was nothing else to try. */
    fun playNextBestStream(): Boolean {
        val current = lastPlayedOption
        current?.key?.let { failedStreamKeys.add(it) }
        val candidates = streams.value.streams.filter {
            it.key != current?.key && it.key !in failedStreamKeys
        }
        val best = candidates.sortedWith(
            compareByDescending<StreamOption> { parseSeedCount(it.seeds) }
                .thenByDescending { qualityScore(it.quality, preferredQuality.value) }
        ).firstOrNull() ?: return false
        showNoSeedsBanner.value = false
        playStream(best)
        return true
    }

    /** Called every ~500ms by [PlayerScreen]'s position tracker. */
    fun onPlayerTick(positionMs: Long, durationMs: Long) {
        lastServerActivityMs = System.currentTimeMillis()
        if (durationMs <= 0) return

        val offlineItem = activeOfflineDownload
        if (positionMs - lastTimeReportMs >= 5_000 || lastTimeReportMs == 0L) {
            lastTimeReportMs = positionMs
            playbackRepository.reportTimeChanged(positionMs, durationMs)
            if (offlineItem != null) {
                watchProgressSyncManager.recordOfflinePlaybackProgress(
                    videoId = offlineItem.videoId,
                    positionMs = positionMs,
                    durationMs = durationMs,
                )
            }
        }

        if (offlineItem != null &&
            offlineItem.type == "series" &&
            downloadQueueManager.smartDownloadNextEpisodeFlow.value &&
            smartNextEpisodeTriggeredForVideoId != offlineItem.videoId &&
            positionMs.toDouble() / durationMs.toDouble() >= 0.85
        ) {
            smartNextEpisodeTriggeredForVideoId = offlineItem.videoId
            maybeAutoDownloadNextEpisode(offlineItem)
        }

        val next = nextVideo.value ?: playbackRepository.getNextVideo()?.also { nextVideo.value = it }
        if (next == null) {
            showNextVideoPopup.value = false
            return
        }

        val notificationDurationMs = profileSettings.value?.nextVideoNotificationDuration ?: return
        if (notificationDurationMs <= 0L) {
            showNextVideoPopup.value = false
            return
        }
        val remainingMs = durationMs - positionMs
        showNextVideoPopup.value = remainingMs in 0..notificationDurationMs && dismissedNextVideoId != next.id
    }

    fun onPlayerSeek(positionMs: Long, durationMs: Long) {
        lastTimeReportMs = positionMs
        playbackRepository.reportSeek(positionMs, durationMs)
        activeOfflineDownload?.let { offlineItem ->
            watchProgressSyncManager.recordOfflinePlaybackProgress(
                videoId = offlineItem.videoId,
                positionMs = positionMs,
                durationMs = durationMs,
            )
        }
    }

    fun onPlayerPausedChanged(paused: Boolean) {
        playbackRepository.reportPausedChanged(paused)
    }

    fun dismissNextVideoPopup() {
        dismissedNextVideoId = nextVideo.value?.id
        showNextVideoPopup.value = false
    }

    /** Called when ExoPlayer reaches the end of the current stream. */
    fun onPlaybackEnded() {
        val validPlaybackReached = lastTimeReportMs > 0L
        if (validPlaybackReached) {
            playbackRepository.reportEnded()
        }
        val offlineItem = activeOfflineDownload
        if (offlineItem != null && validPlaybackReached) {
            val dur = offlineItem.durationMs.takeIf { it > 0L } ?: lastTimeReportMs
            if (dur > 0L) {
                watchProgressSyncManager.recordOfflinePlaybackProgress(
                    videoId = offlineItem.videoId,
                    positionMs = dur,
                    durationMs = dur,
                )
            }
            if (offlineItem.type == "series" &&
                downloadQueueManager.smartDownloadNextEpisodeFlow.value &&
                smartNextEpisodeTriggeredForVideoId != offlineItem.videoId
            ) {
                smartNextEpisodeTriggeredForVideoId = offlineItem.videoId
                maybeAutoDownloadNextEpisode(offlineItem)
            }
        }
        if (partySyncController.isInRoom() && !partySyncController.isHostInRoom()) {
            return
        }
        if (offlineItem != null && validPlaybackReached) {
            viewModelScope.launch {
                val nextOffline = findNextDownloadedEpisode(offlineItem)
                if (profileSettings.value?.bingeWatching == true && nextOffline != null) {
                    playOfflineDownload(nextOffline)
                    return@launch
                }
                val nextOnline = nextVideo.value
                if (profileSettings.value?.bingeWatching == true &&
                    nextOnline != null &&
                    streams.value.forItem != null &&
                    watchProgressSyncManager.isOnlineFlow.value
                ) {
                    playNextVideo(nextOnline)
                } else {
                    closePlayer()
                }
            }
            return
        }
        val next = nextVideo.value
        if (validPlaybackReached &&
            profileSettings.value?.bingeWatching == true &&
            next != null &&
            streams.value.forItem != null &&
            watchProgressSyncManager.isOnlineFlow.value
        ) {
            playNextVideo(next)
        } else {
            closePlayer()
        }
    }

    /** Plays [video] next: re-resolves its streams and auto-picks one, skipping the streams sheet. */
    fun playNextVideo(video: com.stremio.core.types.resource.Video) {
        val item = streams.value.forItem
        if (item == null) {
            closePlayer()
            return
        }
        playbackRepository.reportNextVideo()
        showNextVideoPopup.value = false
        failedStreamKeys.clear()
        streams.value = streams.value.copy(
            selectedVideoId = video.id,
            selectedEpisodeLabel = episodeDisplayLabel(
                season = video.seriesInfo?.season?.toInt(),
                episode = video.seriesInfo?.episode?.toInt(),
                title = video.title,
            ),
            releaseDateLabel = formatReleaseDate(video.released),
            streams = emptyList(),
        )
        nextVideoJob?.cancel()
        nextVideoJob = viewModelScope.launch {
            runCatching { startServerInternal() }
            var started = false
            val collector = launch {
                catalogRepository.getMetaDetailsFlow(type = item.type, id = item.id, videoId = video.id, guessStreamPath = false)
                    .collect { details ->
                        val options = catalogRepository.extractStreams(details, expectedVideoId = video.id)
                            .mapIndexed { index, coreStream -> buildStreamOption(index, coreStream) }
                        if (options.isNotEmpty()) {
                            started = true
                            streams.value = streams.value.copy(streams = options)
                            val preferred = lastPlayedOption?.let { last ->
                                options.firstOrNull { it.addonTitle == last.addonTitle }
                            }
                            playStream(preferred ?: options.first())
                            nextVideoJob?.cancel()
                        }
                    }
            }
            try {
                withTimeoutOrNull(30_000) { collector.join() }
            } finally {
                collector.cancel()
            }
            if (!started) {
                closePlayer()
            }
        }
    }

    fun attachPlayerView(view: android.view.View) = playbackRepository.attachView(view)

    fun detachPlayerView() = playbackRepository.detachView()

    fun getSubtitlePrefs(): Pair<Int, Int> = playbackRepository.getSubtitlePrefs()

    fun updateSubtitlePrefs(sizePercent: Int, offsetPercent: Int) {
        playbackRepository.updateSubtitlePrefs(sizePercent, offsetPercent)
    }

    fun getPlayerStreamState(): com.stremio.core.models.Player.StreamState? =
        playbackRepository.getPlayerStreamState()

    fun rememberAudioTrack(track: PlayerTrackOption) {
        playbackRepository.rememberAudioTrack(track)
    }

    fun rememberSubtitleTrack(track: PlayerTrackOption) {
        playbackRepository.rememberSubtitleTrack(track)
    }

    fun rememberSubtitlesDisabled() {
        playbackRepository.rememberSubtitlesDisabled()
    }

    fun rememberSubtitleStyle(style: PlayerSubtitleStyle) {
        playbackRepository.rememberSubtitleStyle(style)
    }

    fun importLocalSubtitle(uri: Uri) {
        viewModelScope.launch {
            val track = withContext(Dispatchers.IO) { copyLocalSubtitle(uri) } ?: return@launch
            playbackRepository.addLocalSubtitle(track)
        }
    }

    fun getPlayer(): com.stremio.mobile.player.Player? = playbackRepository.getPlayer()

    fun playPlayer() = playbackRepository.play()

    fun pausePlayer() = playbackRepository.pause()

    fun acceptIntent(intent: Intent?) {
        if (intent == null || (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
        val raw = intent.dataString?.trim()?.takeIf { it.isNotBlank() } ?: return
        if (raw == lastHandledIntentUri) return
        lastHandledIntentUri = raw
        latestIntentUri.value = raw

        when {
            raw.startsWith("stremio://", ignoreCase = true) -> handleStremioDeepLink(raw)
            raw.startsWith("magnet:", ignoreCase = true) -> handleMagnetDeepLink(raw)
        }
    }

    private fun handleStremioDeepLink(raw: String) {
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return
        val segments = buildList {
            uri.host?.takeIf { it.isNotBlank() }?.let { add(it) }
            addAll(uri.pathSegments)
        }
        val detailIndex = segments.indexOfFirst { it.equals("detail", ignoreCase = true) }
        if (detailIndex >= 0 && segments.size > detailIndex + 2) {
            val type = Uri.decode(segments[detailIndex + 1])
            val id = Uri.decode(segments[detailIndex + 2])
            if (type.isNotBlank() && id.isNotBlank()) {
                openDetails(
                    CatalogItem(
                        id = id,
                        type = type,
                        name = id,
                        poster = null,
                        background = null,
                        releaseInfo = null,
                        imdbRating = null,
                    )
                )
                return
            }
        }
        installAddonByUrl(raw)
    }

    private fun handleMagnetDeepLink(raw: String) {
        val query = raw.substringAfter('?', "").takeIf { it.isNotBlank() } ?: return
        var infoHash: String? = null
        var displayName: String? = null
        val trackers = mutableListOf<String>()

        for (pair in query.split('&')) {
            val key = Uri.decode(pair.substringBefore('=')).lowercase(Locale.ROOT)
            val value = Uri.decode(pair.substringAfter('=', ""))
            when (key) {
                "xt" -> {
                    val btih = Regex("""urn:btih:([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE).find(value)?.groupValues?.get(1)
                    if (!btih.isNullOrBlank()) {
                        infoHash = when {
                            btih.length == 40 && btih.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' } ->
                                btih.lowercase(Locale.ROOT)
                            btih.length == 32 -> decodeBase32ToHex(btih)
                            else -> null
                        }
                    }
                }
                "dn" -> if (value.isNotBlank()) displayName = value
                "tr" -> if (value.isNotBlank()) trackers.add(value)
            }
        }
        val resolvedHash = infoHash ?: return
        val normalizedTrackers = (StremioCore.normalizeTrackerUrls(trackers) + StremioCore.DEFAULT_PUBLIC_TRACKERS).distinct()
        val engine = PlayerEngine.fromProfileValue(profileSettings.value?.playerType)
        val title = displayName ?: "Magnet Stream"
        val tramvai = com.stremio.core.types.resource.Stream.Tramvai(
            infoHash = resolvedHash,
            fileIdx = null,
            announce = normalizedTrackers,
        )

        playJob?.cancel()
        subtitleObserverJob?.cancel()
        playJob = viewModelScope.launch {
            runCatching { startServerInternal() }
                .onFailure { error ->
                    android.widget.Toast.makeText(
                        appContext,
                        "Streaming server failed: ${error.message ?: "Unknown error"}",
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
            val baseUrl = (serverController.state.value as? StreamingServerState.Ready)?.baseUrl?.trimEnd('/')
                ?: StremioCore.STREAMING_SERVER_BASE
            val guessedIdx = StremioCore.createTorrentOnServer(baseUrl, tramvai)
            val streamUrl = StremioCore.buildTorrentStreamUrl(
                baseUrl = baseUrl,
                infoHash = resolvedHash,
                fileIndex = guessedIdx,
                announce = normalizedTrackers,
            )
            val loaded = playbackRepository.loadDirectUri(
                uri = Uri.parse(streamUrl),
                title = title,
                startPositionMs = 0L,
                engine = engine,
                startPaused = false,
            )
            if (loaded) {
                lastPlayedOption = null
                resetPlaybackTransientState()
                playerOpen.value = true
                partySyncController.setActiveMedia(
                    PartySyncMediaSanitizer.sanitizeFields(
                        title = title,
                        contentType = null,
                        metaId = null,
                        videoId = null,
                        infoHash = resolvedHash,
                        fileIdx = guessedIdx,
                        fileName = displayName,
                        streamUrl = null,
                        streamName = title,
                        addonBaseUrl = null,
                    )
                )
            }
        }
    }

    private fun decodeBase32ToHex(base32: String): String? {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        var buffer = 0
        var bitsLeft = 0
        val out = java.io.ByteArrayOutputStream()
        for (ch in base32.uppercase(Locale.ROOT)) {
            if (ch == '=') break
            val v = alphabet.indexOf(ch)
            if (v < 0) return null
            buffer = (buffer shl 5) or v
            bitsLeft += 5
            if (bitsLeft >= 8) {
                out.write((buffer shr (bitsLeft - 8)) and 0xFF)
                bitsLeft -= 8
            }
        }
        val bytes = out.toByteArray()
        return if (bytes.size == 20) bytes.joinToString("") { "%02x".format(it) } else null
    }

    fun startServer() {
        viewModelScope.launch {
            runCatching { startServerInternal() }
        }
    }

    fun stopServer() {
        viewModelScope.launch {
            serverController.stop()
        }
    }

    fun onAppForegrounded() {
        // No-op for now, symmetry/future use
    }

    fun onAppBackgrounded() {
        viewModelScope.launch {
            stopServerIfIdle()
        }
    }

    fun checkServerWorking() {
        viewModelScope.launch {
            isPingLoading.value = true
            serverPingStatus.value = "Checking..."
            val currentState = serverController.state.value
            if (currentState is StreamingServerState.Ready) {
                val url = "${currentState.baseUrl}/heartbeat"
                val ok = withContext(Dispatchers.IO) {
                    try {
                        val connection = URL(url).openConnection() as HttpURLConnection
                        connection.use { conn ->
                            conn.requestMethod = "GET"
                            conn.connectTimeout = 3000
                            conn.readTimeout = 3000
                            val responseCode = conn.responseCode
                            if (responseCode == 200) {
                                val text = conn.inputStream.bufferedReader().use { it.readText() }
                                text.contains("success")
                            } else {
                                false
                            }
                        }
                    } catch (e: Exception) {
                        false
                    }
                }
                if (ok) {
                    serverPingStatus.value = "Online"
                } else {
                    serverPingStatus.value = "Offline (no response)"
                }
            } else {
                serverPingStatus.value = "Server is not started"
            }
            isPingLoading.value = false
        }
    }

    fun refreshCatalogs() {
        requestedRequests.clear()
        boardRepository.loadBoard()
    }

    fun selectSection(section: MainSection) {
        selectedSection.value = section
        isDiscoverSeeAll.value = false
        if (section == MainSection.Settings) {
            fetchStreamingServerSettingsDirectly()
        }
        if (section == MainSection.Library) {
            refreshLibrary()
        }
        if (section == MainSection.Discover) {
            val discover = catalogRepository.getDiscover()
            var req = discoverCatalogRequest.value
            if (req == null) {
                val movieType = discover.selectable.types.find { it.type.lowercase() == "movie" }
                if (movieType != null) {
                    req = movieType.request
                } else {
                    req = discover.selected?.request
                }
                if (req == null && discover.selectable.types.isNotEmpty()) {
                    req = discover.selectable.types.first().request
                }
            }
            if (req != null) {
                discoverCatalogRequest.value = req
                discoverCatalogTitle.value = "Discover"
                catalogRepository.loadDiscover(req)
            }
        }
    }

    fun search(query: String) {
        searchQuery.value = query
        searchJob?.cancel()
        val trimmed = query.trim()
        if (trimmed.isBlank()) {
            searchResults.value = CatalogShelf(title = "Search", isLoading = false)
            searchShelves.value = emptyList()
            return
        }
        searchResults.value = CatalogShelf(title = "Search", isLoading = true)
        searchShelves.value = emptyList()
        searchJob = viewModelScope.launch {
            delay(300)
            val requestedSearchPages = mutableSetOf<String>()
            var completed = false
            val collector = launch {
                catalogRepository.search(trimmed)
                    .map { board -> board to boardRepository.extractBoardShelves(board).filter { it.items.isNotEmpty() } }
                    .flowOn(Dispatchers.Default)
                    .collect { (board, shelves) ->
                        val activeQueryExtra = board.selected?.extra
                            ?.firstOrNull { it.name == "search" }
                            ?.value
                        if (activeQueryExtra != null && !activeQueryExtra.equals(trimmed, ignoreCase = false)) {
                            return@collect
                        }

                        val toPreload = board.catalogs
                            .flatMap { catalog -> catalog.pages.filter { it.content == null } }
                            .map { it.request.toString() }
                            .filter { it !in requestedSearchPages }
                        if (board.catalogs.isNotEmpty() && toPreload.isNotEmpty()) {
                            requestedSearchPages.addAll(toPreload)
                            catalogRepository.loadSearchRange(0, minOf(board.catalogs.size - 1, 14))
                        }

                        val checkedCatalogs = board.catalogs.take(15)
                        val anyStillLoading = checkedCatalogs.isEmpty() ||
                            checkedCatalogs.any { catalog ->
                                catalog.pages.any {
                                    it.content == null || it.content is com.stremio.core.models.LoadablePage.Content.Loading
                                }
                            }
                        searchShelves.value = shelves
                        val items = shelves.flatMap { it.items }.distinctBy { "${it.type}-${it.id}" }
                        searchResults.value = CatalogShelf(
                            title = "Search",
                            items = items,
                            isLoading = items.isEmpty() && anyStillLoading,
                            error = if (!anyStillLoading && items.isEmpty()) "No results for \"$trimmed\"." else null,
                        )
                        if (!anyStillLoading) {
                            completed = true
                            cancel()
                        }
                    }
            }
            try {
                withTimeoutOrNull(15_000) { collector.join() }
            } finally {
                collector.cancel()
            }
            if (!completed && searchResults.value.isLoading) {
                searchResults.value = searchResults.value.copy(
                    isLoading = false,
                    error = if (searchShelves.value.isEmpty()) "No results for \"$trimmed\"." else null,
                )
            }
            com.posthog.PostHog.capture(
                event = "Content Searched",
                properties = mapOf(
                    "query_length" to trimmed.length,
                    "has_results" to searchResults.value.items.isNotEmpty()
                )
            )
        }
    }

    fun openSearch() {
        isSearchOpen.value = true
    }

    private fun loadSearchHistory(): List<String> {
        val raw = searchHistoryPrefs.getString("recent_queries", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val seen = mutableSetOf<String>()
            buildList {
                for (i in 0 until arr.length()) {
                    val item = arr.optString(i).trim()
                    if (item.isNotBlank() && seen.add(item.lowercase(Locale.ROOT))) add(item)
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun saveSearchHistory(items: List<String>) {
        val arr = JSONArray()
        items.forEach { arr.put(it) }
        searchHistoryPrefs.edit().putString("recent_queries", arr.toString()).apply()
    }

    fun recordSearchHistory(rawQuery: String) {
        val trimmed = rawQuery.trim()
        if (trimmed.length < 2) return
        val updated = buildList {
            add(trimmed)
            searchHistory.value.forEach { existing ->
                if (!existing.equals(trimmed, ignoreCase = true)) {
                    add(existing)
                }
            }
        }.take(15)
        searchHistory.value = updated
        saveSearchHistory(updated)
    }

    fun removeSearchHistoryItem(query: String) {
        val updated = searchHistory.value.filterNot { it.equals(query, ignoreCase = true) }
        searchHistory.value = updated
        saveSearchHistory(updated)
    }

    fun clearSearchHistory() {
        searchHistory.value = emptyList()
        saveSearchHistory(emptyList())
    }

    fun submitSearch(query: String) {
        val trimmed = query.trim()
        if (trimmed.isNotBlank()) {
            recordSearchHistory(trimmed)
            if (searchQuery.value != trimmed) {
                search(trimmed)
            }
        }
    }

    fun clearSearch() {
        val currentQuery = searchQuery.value
        if (currentQuery.trim().length >= 2 && searchResults.value.items.isNotEmpty()) {
            recordSearchHistory(currentQuery)
        }
        searchJob?.cancel()
        searchJob = null
        isSearchOpen.value = false
        searchQuery.value = ""
        searchResults.value = CatalogShelf(title = "Search", isLoading = false)
        searchShelves.value = emptyList()
    }

    fun openDetails(item: CatalogItem) {
        if (isSearchOpen.value && searchQuery.value.trim().length >= 2) {
            recordSearchHistory(searchQuery.value)
        }
        detailsJob?.cancel()
        val isOnline = watchProgressSyncManager.isOnlineFlow.value
        selectedDetails.value = MetaDetails(item = item, isLoading = true)
        detailsJob = viewModelScope.launch {
            val cachedMeta = withContext(Dispatchers.IO) {
                downloadQueueManager.database.getMediaMeta(item.id)
            }
            val fallbackDetails = cachedMeta?.let { buildMetaDetailsFromOfflineEntity(item, it) }
            if (selectedDetails.value?.item?.id != item.id) return@launch
            selectedDetails.value = fallbackDetails?.copy(isLoading = isOnline)
                ?: MetaDetails(item = item, isLoading = isOnline)
            if (!isOnline) {
                return@launch
            }
            catalogRepository.getMetaDetailsFlow(type = item.type, id = item.id, videoId = null, guessStreamPath = false)
                .collect { details ->
                    val metaItem = details.metaItem
                    if (metaItem == null) {
                        selectedDetails.value = fallbackDetails?.copy(isLoading = true)
                            ?: MetaDetails(item = item, isLoading = true)
                        return@collect
                    }
                    when (val content = metaItem.content) {
                        is com.stremio.core.models.LoadableMetaItem.Content.Loading -> {
                            selectedDetails.value = fallbackDetails?.copy(isLoading = true)
                                ?: MetaDetails(item = item, isLoading = true)
                        }
                        is com.stremio.core.models.LoadableMetaItem.Content.Error -> {
                            if (fallbackDetails != null) {
                                selectedDetails.value = fallbackDetails.copy(isLoading = false, error = null)
                            } else {
                                selectedDetails.value = MetaDetails(
                                    item = item,
                                    isLoading = false,
                                    error = content.value.message,
                                )
                            }
                        }
                        is com.stremio.core.models.LoadableMetaItem.Content.Ready -> {
                            val meta = content.value
                            if (meta.id != item.id || meta.type != item.type) return@collect
                            val detailsItem = CatalogItem(
                                id = meta.id,
                                type = meta.type,
                                name = meta.name,
                                poster = meta.poster ?: item.poster,
                                background = meta.background ?: item.background,
                                releaseInfo = meta.releaseInfo ?: item.releaseInfo,
                                imdbRating = item.imdbRating,
                                inCinema = item.inCinema,
                                watched = meta.watched
                            )
                            val genres = meta.links.filter {
                                it.category.equals("genre", ignoreCase = true) || it.category.equals("genres", ignoreCase = true)
                            }.map { it.name }
                            val cast = meta.links.filter {
                                it.category.equals("cast", ignoreCase = true) || it.category.equals("actor", ignoreCase = true)
                            }.map { it.name }.take(8)
                            val director = meta.links.filter {
                                it.category.equals("director", ignoreCase = true) || it.category.equals("directors", ignoreCase = true)
                            }.map { it.name }.take(4)
                            val trailer = meta.trailerStreams.firstOrNull()?.let { catalogRepository.directUrl(it) }

                            selectedDetails.value = MetaDetails(
                                item = detailsItem,
                                description = meta.description,
                                genres = genres,
                                cast = cast,
                                director = director,
                                runtime = meta.runtime,
                                year = meta.releaseInfo ?: detailsItem.releaseInfo,
                                trailer = trailer,
                                inLibrary = meta.inLibrary,
                                isLoading = false,
                            )
                        }
                        else -> {
                            selectedDetails.value = fallbackDetails?.copy(isLoading = true)
                                ?: MetaDetails(item = item, isLoading = true)
                        }
                    }
                }
        }
    }

    private fun buildMetaDetailsFromOfflineEntity(item: CatalogItem, cached: OfflineMediaMetaEntity): MetaDetails {
        val base = cached.toMetaDetails()
        return base.copy(
            item = base.item.copy(
                name = cached.name.ifBlank { item.name },
                poster = base.item.poster ?: item.poster,
                background = base.item.background ?: item.background,
                releaseInfo = base.item.releaseInfo ?: item.releaseInfo,
                imdbRating = base.item.imdbRating ?: item.imdbRating,
            ),
            year = base.year ?: item.releaseInfo,
        )
    }

    fun closeDetails() {
        detailsJob?.cancel()
        detailsJob = null
        selectedDetails.value = null
    }

    fun toggleLibrary(item: CatalogItem) {
        val currentDetails = selectedDetails.value?.takeIf {
            it.item.id == item.id && it.item.type == item.type
        }
        val inLibrary = currentDetails?.inLibrary
            ?: library.value.items.any { it.id == item.id && it.type == item.type }
        if (currentDetails != null) {
            selectedDetails.value = currentDetails.copy(inLibrary = !inLibrary)
        }
        if (inLibrary) {
            catalogRepository.removeFromLibrary(item.id)
            com.posthog.PostHog.capture(
                event = "Library Item Removed",
                properties = mapOf(
                    "item_type" to item.type,
                    "hashed_item_id" to sha256(item.id)
                )
            )
        } else {
            catalogRepository.addToLibrary(item)
            com.posthog.PostHog.capture(
                event = "Library Item Added",
                properties = mapOf(
                    "item_type" to item.type,
                    "hashed_item_id" to sha256(item.id)
                )
            )
        }
    }

    private fun observeAddons() {
        viewModelScope.launch {
            addonRepository.getAddonsFlow().collect { raw ->
                addons.value = addonRepository.extractAddonsUiState(raw)
            }
        }
    }

    fun loadInstalledAddons(type: String? = null) {
        addonRepository.loadInstalledAddons(type)
    }

    /** Applies a filter taken from `state.addons.selectableTypes`/`selectableCatalogs`. */
    fun selectAddonsFilter(request: com.stremio.core.types.addon.ResourceRequest) {
        addonRepository.selectFilter(request)
    }

    fun installAddon(item: AddonItem) {
        addonRepository.installAddon(item)
        com.posthog.PostHog.capture(
            event = "Addon Installed",
            properties = mapOf(
                "addon_id" to sha256(item.id),
                "addon_name" to item.name,
                "addon_version" to (item.version ?: "unknown"),
                "official" to item.official
            )
        )
    }

    fun uninstallAddon(item: AddonItem) {
        addonRepository.uninstallAddon(item)
        com.posthog.PostHog.capture(
            event = "Addon Uninstalled",
            properties = mapOf(
                "addon_id" to sha256(item.id),
                "addon_name" to item.name,
                "addon_version" to (item.version ?: "unknown"),
                "official" to item.official
            )
        )
    }

    fun upgradeAddon(item: AddonItem) {
        addonRepository.upgradeAddon(item)
        com.posthog.PostHog.capture(
            event = "Addon Upgraded",
            properties = mapOf(
                "addon_id" to sha256(item.id),
                "addon_name" to item.name,
                "addon_version" to (item.version ?: "unknown"),
                "official" to item.official
            )
        )
    }

    fun openAddonDetails(transportUrl: String) {
        addonDetailsJob?.cancel()
        selectedAddonDetails.value = AddonDetailsUiState(transportUrl = transportUrl)
        addonDetailsJob = viewModelScope.launch {
            addonRepository.getAddonDetailsFlow(transportUrl).collect { details ->
                addonRepository.extractAddonDetailsUiState(details)?.let { selectedAddonDetails.value = it }
            }
        }
    }

    fun closeAddonDetails() {
        addonDetailsJob?.cancel()
        addonDetailsJob = null
        selectedAddonDetails.value = null
    }

    fun installAddonByUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        val url = if (trimmed.startsWith("stremio://", ignoreCase = true)) {
            "https://" + trimmed.substring("stremio://".length)
        } else {
            trimmed
        }
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) return false
        val isUrl = runCatching { URL(url) }.isSuccess
        if (isUrl) {
            com.posthog.PostHog.capture(
                event = "Custom Addon Detail Opened",
                properties = mapOf(
                    "hashed_url" to sha256(url)
                )
            )
            openAddonDetails(url)
        }
        return isUrl
    }

    fun login(email: String, password: String) {
        authInFlight = true
        account.value = account.value.copy(isLoading = true, error = null)
        viewModelScope.launch {
            runCatching { authRepository.login(email, password) }.onFailure {
                authInFlight = false
                account.value = account.value.copy(isLoading = false, error = it.message ?: "Login failed")
            }
        }
    }

    fun signup(email: String, password: String, marketingConsent: Boolean) {
        authInFlight = true
        account.value = account.value.copy(isLoading = true, error = null)
        viewModelScope.launch {
            runCatching { authRepository.register(email, password, marketingConsent) }.onFailure {
                authInFlight = false
                account.value = account.value.copy(isLoading = false, error = it.message ?: "Sign up failed")
            }
        }
    }

    fun openAuthFlow() {
        showAuthFlow.value = true
    }

    fun closeAuthFlow() {
        showAuthFlow.value = false
    }

    fun logout() {
        if (playerOpen.value) {
            closePlayer()
        }
        streamsJob?.cancel()
        streamsJob = null
        searchJob?.cancel()
        searchJob = null
        detailsJob?.cancel()
        detailsJob = null
        seasonPreviewJob?.cancel()
        seasonPreviewJob = null
        seasonDownloadJob?.cancel()
        seasonDownloadJob = null
        episodeDownloadJobs.values.forEach { it.cancel() }
        episodeDownloadJobs.clear()
        requestedRequests.clear()
        restoredWatchHistoryMetaIds.clear()
        failedStreamKeys.clear()
        selectedDetails.value = null
        streams.value = StreamsUiState()
        isSearchOpen.value = false
        viewModelScope.launch { runCatching { authRepository.logout() } }
        authRepository.clearSavedSession()
        hasSavedAccount.value = false
        account.value = AccountUiState()
        showAuthFlow.value = true
        refreshLibrary()
        com.posthog.PostHog.reset()
    }

    fun clearAccountError() {
        account.value = account.value.copy(error = null)
    }

    fun refreshLibrary() {
        viewModelScope.launch {
            try {
                catalogRepository.syncLibrary()
            } catch (e: Exception) {
                Timber.e(e, "Failed to sync library")
            }
        }
    }

    fun selectLibraryFilter(request: com.stremio.core.models.LibraryWithFilters.LibraryRequest) {
        viewModelScope.launch {
            try {
                catalogRepository.loadLibrary(request)
            } catch (e: Exception) {
                Timber.e(e, "Failed to load library request")
            }
        }
    }

    fun selectDiscoverFilter(request: com.stremio.core.types.addon.ResourceRequest) {
        discoverCatalogRequest.value = request
        discoverCatalog.value = discoverCatalog.value.copy(isLoading = true, seeAllRequest = request)
        viewModelScope.launch {
            try {
                catalogRepository.loadDiscover(request)
            } catch (e: Exception) {
                Timber.e(e, "Failed to load discover request")
            }
        }
    }

    private fun observeAddonSubtitlesForPlayback() {
        subtitleObserverJob?.cancel()
        val seen = mutableSetOf<String>()
        subtitleObserverJob = viewModelScope.launch {
            playbackRepository.playerFlow().collect { player ->
                val newTracks = playbackRepository.extractAddonSubtitles(player)
                    .filter { seen.add(it.id) }
                if (newTracks.isNotEmpty()) {
                    playbackRepository.addExternalSubtitleTracks(newTracks)
                }
            }
        }
    }

    private fun copyLocalSubtitle(uri: Uri): ExternalSubtitle? {
        val displayName = queryDisplayName(uri) ?: "subtitle-${System.currentTimeMillis()}.srt"
        val safeName = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val outDir = File(appContext.cacheDir, "local-subtitles").apply { mkdirs() }
        val outFile = File(outDir, "${System.currentTimeMillis()}-$safeName")
        appContext.contentResolver.openInputStream(uri)?.use { input ->
            outFile.outputStream().use { output -> input.copyTo(output) }
        } ?: return null

        return ExternalSubtitle(
            id = "local:${outFile.name}",
            lang = LanguageCatalog.LOCAL_SUBTITLES_LANGUAGE,
            url = Uri.fromFile(outFile).toString(),
            label = displayName,
            source = "Local",
            origin = "LOCAL",
            embedded = false,
            local = true,
        )
    }

    private fun queryDisplayName(uri: Uri): String? {
        return appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)
                } else {
                    null
                }
            }
    }

    private fun sha256(input: String): String {
        val bytes = input.lowercase().trim().toByteArray(Charsets.UTF_8)
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    // -------------------------------------------------------------------------
    // Offline Downloads & Playback
    // -------------------------------------------------------------------------

    fun playOfflineDownload(item: DownloadItemEntity) {
        playJob?.cancel()
        subtitleObserverJob?.cancel()
        noSeedsPollJob?.cancel()
        failedStreamKeys.clear()
        playJob = viewModelScope.launch {
            val playable = withContext(Dispatchers.IO) { item.isPlayableOffline }
            if (!playable) {
                android.widget.Toast.makeText(
                    appContext,
                    "Offline video file is missing.",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
                if (playerOpen.value) closePlayer()
                return@launch
            }
            val engine = PlayerEngine.fromProfileValue(profileSettings.value?.playerType)
            val subtitles = withContext(Dispatchers.IO) {
                downloadQueueManager.database.getSubtitlesForVideo(item.videoId)
            }
            val loaded = playbackRepository.loadOfflineDownload(
                item = item,
                offlineSubtitles = subtitles,
                engine = engine,
            )
            if (!loaded) {
                Timber.e("Failed to load offline download for videoId=${item.videoId}")
                if (playerOpen.value) closePlayer()
                return@launch
            }
            resetPlaybackTransientState()
            activeOfflineDownload = item
            lastPlayedOption = null
            streams.value = streams.value.copy(isResolving = false, isOpen = false)
            selectedDetails.value = null
            playerOpen.value = true
            partySyncController.setActiveMedia(PartySyncMediaSanitizer.fromDownloadItem(item))
        }
    }

    private val torrentFamilyPrefs by lazy {
        appContext.getSharedPreferences("stremio_torrent_families", Context.MODE_PRIVATE)
    }

    fun getPreferredTorrentFamily(metaId: String, season: Int?): TorrentFamily? {
        val key = "${metaId}:${season ?: 0}"
        val seasonSpecific = torrentFamilyPrefs.getString(key, null)
        val raw = seasonSpecific ?: if (season != null) torrentFamilyPrefs.getString("${metaId}:0", null) else null
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val parts = raw.split("|||")
            if (parts.size >= 8) {
                TorrentFamily(
                    metaId = parts[0],
                    season = parts[1].toIntOrNull(),
                    addonTitle = parts[2].takeIf { it.isNotBlank() },
                    quality = parts[3].takeIf { it.isNotBlank() },
                    bingeGroup = parts[4].takeIf { it.isNotBlank() },
                    releaseGroup = parts[5].takeIf { it.isNotBlank() },
                    hasDualAudio = parts[6].toBooleanStrictOrNull() ?: false,
                    isDirectOrDebrid = parts[7].toBooleanStrictOrNull() ?: false,
                    sampleStreamName = parts.getOrNull(8) ?: "",
                    sampleDescription = parts.getOrNull(9) ?: "",
                )
            } else null
        }.getOrNull()
    }

    fun setPreferredTorrentFamily(family: TorrentFamily) {
        val key = "${family.metaId}:${family.season ?: 0}"
        val serialized = listOf(
            family.metaId,
            family.season?.toString() ?: "0",
            family.addonTitle ?: "",
            family.quality ?: "",
            family.bingeGroup ?: "",
            family.releaseGroup ?: "",
            family.hasDualAudio.toString(),
            family.isDirectOrDebrid.toString(),
            family.sampleStreamName,
            family.sampleDescription,
        ).joinToString("|||")
        torrentFamilyPrefs.edit()
            .putString(key, serialized)
            .putString("${family.metaId}:0", serialized)
            .apply()
    }

    private fun findMatchingStreamForFamily(
        options: List<StreamOption>,
        family: TorrentFamily,
    ): StreamOption? {
        val downloadable = options.filter { it.isDownloadable }
        if (downloadable.isEmpty()) return null

        return downloadable.sortedWith(
            compareByDescending<StreamOption> { opt ->
                // 1. Exact bingeGroup match (Stremio core's native series pack grouping)
                !family.bingeGroup.isNullOrBlank() &&
                    opt.core.stream.behaviorHints.bingeGroup == family.bingeGroup
            }
                .thenByDescending { opt ->
                    // 2. Exact release group match (e.g. [SubsPlease], [Judas], etc.)
                    family.releaseGroup != null && (
                        (opt.description?.contains(family.releaseGroup, ignoreCase = true) == true) ||
                        opt.name.contains(family.releaseGroup, ignoreCase = true)
                    )
                }
                .thenByDescending { opt ->
                    // 3. Audio setup match (dual audio vs original)
                    val optDual = isDualAudio(opt.name, opt.description)
                    if (family.hasDualAudio) optDual else !optDual
                }
                .thenByDescending { opt ->
                    // 4. Same addon provider title
                    !family.addonTitle.isNullOrBlank() && opt.addonTitle.equals(family.addonTitle, ignoreCase = true)
                }
                .thenByDescending { opt ->
                    // 5. Target video quality
                    family.quality != null && opt.quality.equals(family.quality, ignoreCase = true)
                }
                .thenByDescending { opt ->
                    // 6. Direct HTTP/Debrid vs Torrent match
                    val isDirect = opt.core.stream.source !is com.stremio.core.types.resource.Stream.Source.Tramvai
                    isDirect == family.isDirectOrDebrid
                }
                .thenByDescending { opt ->
                    parseSeedCount(opt.seeds)
                }
        ).firstOrNull()
    }

    private fun isExactFamilyMatch(option: StreamOption?, family: TorrentFamily): Boolean {
        if (option == null) return false
        if (!family.bingeGroup.isNullOrBlank() && option.core.stream.behaviorHints.bingeGroup == family.bingeGroup) {
            return true
        }
        if (family.releaseGroup != null) {
            val hasGroup = option.name.contains(family.releaseGroup, ignoreCase = true) ||
                (option.description?.contains(family.releaseGroup, ignoreCase = true) == true)
            if (hasGroup) return true
        }
        return false
    }

    private fun isCompatibleFamilyMatch(option: StreamOption?, family: TorrentFamily): Boolean {
        if (option == null) return false
        val audioMatch = family.hasDualAudio == isDualAudio(option.name, option.description)
        val qualityMatch = family.quality == null || option.quality.equals(family.quality, ignoreCase = true)
        return audioMatch && qualityMatch
    }

    fun downloadStream(option: StreamOption) {
        val currentStreams = streams.value
        val item = currentStreams.forItem ?: selectedDetails.value?.item ?: return
        val isSeries = item.type == "series"
        val videoId = if (isSeries) (currentStreams.selectedVideoId ?: return) else item.id
        val epOpt = if (isSeries) {
            currentStreams.episodes.firstOrNull { it.videoId == videoId }
                ?: EpisodeOption(
                    videoId = videoId,
                    season = 1,
                    episode = 1,
                    title = currentStreams.selectedEpisodeLabel ?: item.name,
                    thumbnail = null,
                    releaseDate = null,
                    watched = false,
                    isCurrent = false,
                )
        } else {
            null
        }

        // Save chosen stream as the preferred torrent family for this series/season
        val family = option.toTorrentFamily(item.id, epOpt?.season)
        setPreferredTorrentFamily(family)

        if (streamRequiresLocalServer(option)) {
            viewModelScope.launch {
                runCatching { startServerInternal() }
            }
        }

        downloadQueueManager.enqueueDownload(
            item = item,
            details = selectedDetails.value,
            episodes = currentStreams.episodes,
            selectedEpisode = epOpt,
            option = option,
        )

        val toastLabel = epOpt?.let { "E${it.episode} - ${it.title}" } ?: item.name
        android.widget.Toast.makeText(
            appContext,
            "Download started: $toastLabel",
            android.widget.Toast.LENGTH_SHORT
        ).show()

        streams.value = streams.value.copy(
            forDownloadMode = false,
            promptTorrentFamilyNotice = false,
        )
        if (isSeries) {
            backToEpisodes()
        } else {
            closeStreams()
        }
    }

    private val streamResolutionMutex = Mutex()

    private suspend fun resolveDownloadableStreams(
        type: String,
        id: String,
        videoId: String?,
        guessStreamPath: Boolean,
        timeoutMs: Long = 18_000L,
        preferredFamily: TorrentFamily? = null,
    ): List<StreamOption> = streamResolutionMutex.withLock {
        coroutineScope {
            var latestDownloadable: List<StreamOption> = emptyList()
            var firstDownloadableAtMs = 0L
            var allAddonsDone = false

            val collectorJob = launch {
                catalogRepository.getMetaDetailsFlow(
                    type = type,
                    id = id,
                    videoId = videoId,
                    guessStreamPath = guessStreamPath,
                ).collect { details ->
                    if (details.metaItem?.request?.path?.id?.let { it == id } == false) return@collect
                    val downloadable = catalogRepository.extractStreams(details, expectedVideoId = videoId)
                        .mapIndexed { index, coreStream -> buildStreamOption(index, coreStream) }
                        .filter { it.isDownloadable }
                    if (downloadable.isNotEmpty()) {
                        latestDownloadable = downloadable
                        if (firstDownloadableAtMs == 0L) {
                            firstDownloadableAtMs = System.currentTimeMillis()
                        }
                    }
                    allAddonsDone = details.streams.isNotEmpty() &&
                        details.streams.none { it.content is com.stremio.core.models.LoadableStreams.Content.Loading }
                }
            }

            withTimeoutOrNull(timeoutMs) {
                while (true) {
                    val hasStreams = latestDownloadable.isNotEmpty()
                    val hasExactFamilyMatch = preferredFamily != null &&
                        latestDownloadable.any { isExactFamilyMatch(it, preferredFamily) }
                    val settleThresholdMs = if (hasExactFamilyMatch) 1_200L else 3_000L
                    val settled = firstDownloadableAtMs > 0L &&
                        (System.currentTimeMillis() - firstDownloadableAtMs) >= settleThresholdMs
                    if (hasStreams && (allAddonsDone || settled)) {
                        break
                    }
                    if (allAddonsDone && !hasStreams) {
                        break
                    }
                    delay(200)
                }
            }
            collectorJob.cancel()
            latestDownloadable
        }
    }

    fun requestMovieDownload(item: CatalogItem) {
        viewModelScope.launch {
            val existing = downloadQueueManager.downloadsFlow.value.firstOrNull { it.videoId == item.id }
                ?: withContext(Dispatchers.IO) { downloadQueueManager.database.getDownloadItem(item.id) }
            if (existing != null) {
                val playable = withContext(Dispatchers.IO) { existing.isPlayableOffline }
                if (playable) {
                    playOfflineDownload(existing)
                    return@launch
                } else if (existing.status == DownloadStatus.COMPLETED) {
                    downloadQueueManager.deleteDownload(item.id)
                }
            }
            streamsJob?.cancel()
            streamsJob = launchStreamsMenuJob(item, forDownloadMode = true)
        }
    }

    fun requestEpisodeDownload(episode: EpisodeOption) {
        val currentStreams = streams.value
        val item = currentStreams.forItem ?: selectedDetails.value?.item ?: return
        // Ignore duplicate tap if already resolving this episode
        if (episode.videoId in currentStreams.resolvingDownloadVideoIds ||
            episodeDownloadJobs[episode.videoId]?.isActive == true
        ) {
            return
        }

        val inMemoryExisting = downloadQueueManager.downloadsFlow.value.firstOrNull { it.videoId == episode.videoId }
        if (inMemoryExisting != null) {
            when (inMemoryExisting.status) {
                DownloadStatus.COMPLETED -> {
                    viewModelScope.launch {
                        val playable = withContext(Dispatchers.IO) { inMemoryExisting.isPlayableOffline }
                        if (playable) {
                            playOfflineDownload(inMemoryExisting)
                        } else {
                            downloadQueueManager.deleteDownload(episode.videoId)
                        }
                    }
                    return
                }
                DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED -> {
                    downloadQueueManager.pauseDownload(episode.videoId)
                    return
                }
                DownloadStatus.PAUSED, DownloadStatus.FAILED -> {
                    downloadQueueManager.resumeDownload(episode.videoId)
                    return
                }
            }
        }

        val isAskEveryTime = downloadQueueManager.triggerModeFlow.value == DownloadTriggerMode.ASK_EVERY_TIME
        val savedFamily = getPreferredTorrentFamily(item.id, episode.season)

        // If Ask Every Time or no torrent family has been chosen yet: PROMPT ONCE!
        if (isAskEveryTime || savedFamily == null || currentStreams.forDownloadMode) {
            streams.value = streams.value.copy(
                forDownloadMode = true,
                promptTorrentFamilyNotice = savedFamily == null,
            )
            selectEpisode(episode)
            return
        }

        // Immediately mark episode as resolving so UI shows instant "Finding stream…" feedback
        streams.value = streams.value.copy(
            resolvingDownloadVideoIds = streams.value.resolvingDownloadVideoIds + episode.videoId
        )

        // We have a chosen torrent family: check for exact/compatible match or prompt
        val job = viewModelScope.launch {
            try {
                runCatching { startServerInternal() }
                val resolvedOptions = resolveDownloadableStreams(
                    type = item.type,
                    id = item.id,
                    videoId = episode.videoId,
                    guessStreamPath = false,
                    timeoutMs = 18_000L,
                    preferredFamily = savedFamily,
                )
                val downloadable = resolvedOptions.filter { it.isDownloadable }
                if (downloadable.isEmpty()) {
                    android.widget.Toast.makeText(
                        appContext,
                        "No downloadable streams found for Episode ${episode.episode}",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                    if (streams.value.isOpen && streams.value.forItem?.id == item.id) {
                        streams.value = streams.value.copy(
                            forDownloadMode = true,
                            promptTorrentFamilyNotice = true,
                        )
                        selectEpisode(episode)
                    }
                    return@launch
                }

                val bestMatch = findMatchingStreamForFamily(downloadable, savedFamily)
                val isExact = isExactFamilyMatch(bestMatch, savedFamily)
                val isCompatible = isCompatibleFamilyMatch(bestMatch, savedFamily)

                if (bestMatch != null && (isExact || isCompatible)) {
                    downloadQueueManager.enqueueDownload(
                        item = item,
                        details = selectedDetails.value,
                        episodes = currentStreams.episodes,
                        selectedEpisode = episode,
                        option = bestMatch,
                    )
                } else {
                    // No exact or compatible match found: inform user and let them choose
                    android.widget.Toast.makeText(
                        appContext,
                        "No exact stream found for your torrent family on Episode ${episode.episode}. Please pick an alternative stream.",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                    if (streams.value.isOpen && streams.value.forItem?.id == item.id) {
                        streams.value = streams.value.copy(
                            forDownloadMode = true,
                            promptTorrentFamilyNotice = true,
                        )
                        selectEpisode(episode)
                    }
                }
            } finally {
                episodeDownloadJobs.remove(episode.videoId)
                streams.value = streams.value.copy(
                    resolvingDownloadVideoIds = streams.value.resolvingDownloadVideoIds - episode.videoId
                )
            }
        }
        episodeDownloadJobs[episode.videoId] = job
    }

    fun downloadSeason(season: Int) {
        val currentStreams = streams.value
        val item = currentStreams.forItem ?: selectedDetails.value?.item ?: return
        val episodesInSeason = currentStreams.episodes
            .filter { it.season == season }
            .sortedBy { it.episode }
        if (episodesInSeason.isEmpty()) return

        seasonPreviewJob?.cancel()
        seasonPreviewJob = viewModelScope.launch {
            val (episodesToDownload, storageStats) = withContext(Dispatchers.IO) {
                val missing = episodesInSeason.filter { ep ->
                    val existing = downloadQueueManager.database.getDownloadItem(ep.videoId)
                    existing == null || !(existing.status == DownloadStatus.COMPLETED && existing.isPlayableOffline)
                }
                missing to StorageVolumeManager(appContext).getStorageStats()
            }
            if (episodesToDownload.isEmpty()) return@launch
            if (streams.value.forItem?.id != item.id && selectedDetails.value?.item?.id != item.id) return@launch

            streams.value = streams.value.copy(
                seasonDownloadConfirmation = SeasonDownloadConfirmationState(
                    season = season,
                    episodesToDownload = episodesToDownload,
                    isLoadingStreams = true,
                    freeSpaceBytes = storageStats.freeSpaceBytes,
                    totalSpaceBytes = storageStats.totalSpaceBytes,
                )
            )

            runCatching { startServerInternal() }
            val refEpisode = episodesToDownload.first()
            val resolvedOptions = resolveDownloadableStreams(
                type = item.type,
                id = item.id,
                videoId = refEpisode.videoId,
                guessStreamPath = false,
                timeoutMs = 16_000L,
            )
            val downloadable = resolvedOptions.filter { it.isDownloadable }
            val savedFamily = getPreferredTorrentFamily(item.id, season)
            val defaultOption = if (savedFamily != null) {
                findMatchingStreamForFamily(downloadable, savedFamily) ?: downloadable.firstOrNull()
            } else {
                pickBestStreamForDownload(downloadable, downloadQueueManager.preferredDownloadQualityFlow.value)
                    ?: downloadable.firstOrNull()
            }

            val conf = streams.value.seasonDownloadConfirmation
            if (conf != null && conf.season == season &&
                (streams.value.forItem?.id == item.id || selectedDetails.value?.item?.id == item.id)
            ) {
                streams.value = streams.value.copy(
                    seasonDownloadConfirmation = conf.copy(
                        availableStreams = downloadable,
                        selectedOption = defaultOption,
                        isLoadingStreams = false,
                    )
                )
            }
        }
    }

    fun selectSeasonDownloadOption(option: StreamOption) {
        val current = streams.value.seasonDownloadConfirmation ?: return
        streams.value = streams.value.copy(
            seasonDownloadConfirmation = current.copy(selectedOption = option)
        )
    }

    fun cancelSeasonDownload() {
        seasonPreviewJob?.cancel()
        seasonPreviewJob = null
        streams.value = streams.value.copy(seasonDownloadConfirmation = null)
    }

    fun confirmSeasonDownload() {
        seasonPreviewJob?.cancel()
        seasonPreviewJob = null
        val conf = streams.value.seasonDownloadConfirmation ?: return
        val chosenOption = conf.selectedOption ?: return
        val currentStreams = streams.value
        val item = currentStreams.forItem ?: selectedDetails.value?.item ?: return

        // Save chosen family for this season & series
        val family = chosenOption.toTorrentFamily(item.id, conf.season)
        setPreferredTorrentFamily(family)
        streams.value = streams.value.copy(seasonDownloadConfirmation = null)

        seasonDownloadJob?.cancel()
        seasonDownloadJob = viewModelScope.launch {
            runCatching { startServerInternal() }
            val missingStreamEpisodes = mutableListOf<Int>()
            val fallbackEpisodes = mutableListOf<Int>()
            var queuedCount = 0

            for (ep in conf.episodesToDownload) {
                val shouldSkip = withContext(Dispatchers.IO) {
                    val existing = downloadQueueManager.database.getDownloadItem(ep.videoId)
                    existing != null &&
                        ((existing.status == DownloadStatus.COMPLETED && existing.isPlayableOffline) ||
                            existing.status == DownloadStatus.DOWNLOADING ||
                            existing.status == DownloadStatus.QUEUED)
                }
                if (shouldSkip) continue
                val options = resolveDownloadableStreams(
                    type = item.type,
                    id = item.id,
                    videoId = ep.videoId,
                    guessStreamPath = false,
                    timeoutMs = 15_000L,
                )
                if (options.isEmpty()) {
                    missingStreamEpisodes.add(ep.episode)
                    continue
                }

                val matched = findMatchingStreamForFamily(options, family)
                val isExact = isExactFamilyMatch(matched, family)
                val isCompatible = isCompatibleFamilyMatch(matched, family)

                val chosen = if (matched != null && (isExact || isCompatible)) {
                    matched
                } else {
                    val fallback = matched ?: pickBestStreamForDownload(
                        options = options,
                        targetQuality = family.quality ?: downloadQueueManager.preferredDownloadQualityFlow.value,
                        preferredBingeGroup = family.bingeGroup,
                        preferredAddonTitle = family.addonTitle,
                    )
                    if (fallback != null) {
                        fallbackEpisodes.add(ep.episode)
                    }
                    fallback
                }

                if (chosen == null) {
                    missingStreamEpisodes.add(ep.episode)
                    continue
                }

                downloadQueueManager.enqueueDownload(
                    item = item,
                    details = selectedDetails.value,
                    episodes = currentStreams.episodes,
                    selectedEpisode = ep,
                    option = chosen,
                )
                queuedCount++
            }

            withContext(Dispatchers.Main) {
                val msg = buildString {
                    append("Season ${conf.season}: $queuedCount episode${if (queuedCount == 1) "" else "s"} queued.")
                    if (missingStreamEpisodes.isNotEmpty()) {
                        append(" Ep ${missingStreamEpisodes.joinToString()} had no streams.")
                    }
                    if (fallbackEpisodes.isNotEmpty()) {
                        append(" (Ep ${fallbackEpisodes.joinToString()} used fallback stream).")
                    }
                }
                android.widget.Toast.makeText(appContext, msg, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    fun toggleEpisodeWatched(episode: EpisodeOption) {
        val currentStreams = streams.value
        val item = currentStreams.forItem ?: selectedDetails.value?.item ?: return
        val newWatched = !episode.watched

        val updatedEpisodes = currentStreams.episodes.map { ep ->
            if (ep.videoId == episode.videoId) ep.copy(watched = newWatched) else ep
        }
        streams.value = currentStreams.copy(episodes = updatedEpisodes)

        val coreMeta = core.getMetaDetails()
        if (coreMeta.selected?.metaPath?.id == item.id) {
            val coreVideos = catalogRepository.extractVideos(coreMeta)
            val matchingVideo = coreVideos.firstOrNull { it.id == episode.videoId }
            if (matchingVideo != null) {
                core.markVideoAsWatched(matchingVideo, newWatched)
                viewModelScope.launch {
                    runCatching { core.syncLibrary() }
                }
            }
        }

        viewModelScope.launch(Dispatchers.IO) {
            val cachedMeta = downloadQueueManager.database.getMediaMeta(item.id)
            if (cachedMeta != null) {
                val updatedCachedEpisodes = cachedMeta.episodes.map { ep ->
                    if (ep.videoId == episode.videoId) ep.copy(watched = newWatched) else ep
                }
                downloadQueueManager.database.upsertMediaMeta(
                    cachedMeta.copy(
                        episodes = updatedCachedEpisodes,
                        updatedAt = System.currentTimeMillis(),
                    )
                )
            }
        }
    }

    fun markSeasonWatched(season: Int, watched: Boolean = true) {
        val currentStreams = streams.value
        val item = currentStreams.forItem ?: selectedDetails.value?.item ?: return

        val updatedEpisodes = currentStreams.episodes.map { ep ->
            if (ep.season == season) ep.copy(watched = watched) else ep
        }
        streams.value = currentStreams.copy(episodes = updatedEpisodes)

        if (core.getMetaDetails().selected?.metaPath?.id == item.id) {
            core.markSeasonAsWatched(season, watched)
            viewModelScope.launch {
                runCatching { core.syncLibrary() }
            }
        }

        viewModelScope.launch(Dispatchers.IO) {
            val cachedMeta = downloadQueueManager.database.getMediaMeta(item.id)
            if (cachedMeta != null) {
                val updatedCachedEpisodes = cachedMeta.episodes.map { ep ->
                    if (ep.season == season) ep.copy(watched = watched) else ep
                }
                downloadQueueManager.database.upsertMediaMeta(
                    cachedMeta.copy(
                        episodes = updatedCachedEpisodes,
                        updatedAt = System.currentTimeMillis(),
                    )
                )
            }
        }
    }

    private fun maybeAutoDownloadNextEpisode(currentOffline: DownloadItemEntity) {
        if (!watchProgressSyncManager.isOnlineFlow.value) return
        val season = currentOffline.season ?: return
        val episode = currentOffline.episode ?: return

        viewModelScope.launch {
            val seriesEpisodes = withContext(Dispatchers.IO) {
                parseOfflineEpisodesForSeries(currentOffline.metaId)
            }
            val nextEp = seriesEpisodes.firstOrNull { it.season == season && it.episode == episode + 1 }
                ?: seriesEpisodes.firstOrNull { it.season == season + 1 && it.episode == 1 }
            val nextVideoId = nextEp?.videoId ?: "${currentOffline.metaId}:$season:${episode + 1}"
            val alreadyTracked = withContext(Dispatchers.IO) {
                downloadQueueManager.database.getDownloadItem(nextVideoId) != null
            }
            if (alreadyTracked) return@launch

            runCatching { startServerInternal() }
            val options = resolveDownloadableStreams(
                type = "series",
                id = currentOffline.metaId,
                videoId = nextVideoId,
                guessStreamPath = false,
                timeoutMs = 18_000L,
            )
            if (options.isEmpty()) return@launch

            val chosen = pickBestStreamForDownload(
                options = options,
                targetQuality = currentOffline.quality ?: downloadQueueManager.preferredDownloadQualityFlow.value,
                preferredBingeGroup = currentOffline.bingeGroup,
                preferredAddonTitle = currentOffline.addonTitle,
            ) ?: return@launch

            val cachedMeta = withContext(Dispatchers.IO) {
                downloadQueueManager.database.getMediaMeta(currentOffline.metaId)
            }
            val catalogItem = cachedMeta?.toCatalogItem() ?: CatalogItem(
                id = currentOffline.metaId,
                type = "series",
                name = currentOffline.seriesName.ifBlank { currentOffline.title },
                poster = null,
                background = null,
                releaseInfo = null,
                imdbRating = null,
            )
            val selectedEp = nextEp ?: EpisodeOption(
                videoId = nextVideoId,
                season = season,
                episode = episode + 1,
                title = "Episode ${episode + 1}",
                thumbnail = null,
                releaseDate = null,
                watched = false,
                isCurrent = false,
            )

            downloadQueueManager.enqueueDownload(
                item = catalogItem,
                details = cachedMeta?.toMetaDetails(),
                episodes = seriesEpisodes,
                selectedEpisode = selectedEp,
                option = chosen,
            )
        }
    }

    private suspend fun findNextDownloadedEpisode(currentOffline: DownloadItemEntity): DownloadItemEntity? {
        if (currentOffline.type != "series") return null
        val curSeason = currentOffline.season ?: return null
        val curEp = currentOffline.episode ?: return null
        val rawCandidates = downloadQueueManager.downloadsFlow.value
            .filter {
                it.metaId == currentOffline.metaId && it.status == DownloadStatus.COMPLETED
            }
            .sortedWith(compareBy<DownloadItemEntity> { it.season ?: 0 }.thenBy { it.episode ?: 0 })
        val orderedAfterCurrent = rawCandidates.filter {
            val s = it.season ?: 0
            val e = it.episode ?: 0
            (s == curSeason && e > curEp) || (s > curSeason)
        }
        if (orderedAfterCurrent.isEmpty()) return null
        return withContext(Dispatchers.IO) {
            orderedAfterCurrent.firstOrNull { it.isPlayableOffline }
        }
    }

    private fun pickBestStreamForDownload(
        options: List<StreamOption>,
        targetQuality: String,
        preferredBingeGroup: String? = null,
        preferredAddonTitle: String? = null,
    ): StreamOption? {
        val downloadable = options.filter { it.isDownloadable }
        if (downloadable.isEmpty()) return null
        return downloadable.sortedWith(
            compareByDescending<StreamOption> { opt ->
                !preferredBingeGroup.isNullOrBlank() &&
                    opt.core.stream.behaviorHints.bingeGroup == preferredBingeGroup
            }
                .thenByDescending { opt ->
                    !preferredAddonTitle.isNullOrBlank() && opt.addonTitle == preferredAddonTitle
                }
                .thenByDescending { opt ->
                    val isDirect = opt.core.stream.source !is com.stremio.core.types.resource.Stream.Source.Tramvai
                    when {
                        isDirect -> 2
                        parseSeedCount(opt.seeds) > 0 -> 2
                        opt.seeds == null -> 1
                        else -> 0
                    }
                }
                .thenByDescending { opt ->
                    qualityScore(opt.quality, targetQuality)
                }
                .thenByDescending { opt ->
                    // Prefer direct HTTP/Debrid links over BitTorrent when quality matches
                    opt.core.stream.source !is com.stremio.core.types.resource.Stream.Source.Tramvai
                }
                .thenByDescending { opt ->
                    parseSeedCount(opt.seeds)
                }
        ).firstOrNull()
    }

    private fun qualityScore(streamQuality: String?, targetQuality: String): Int {
        val q = (streamQuality ?: "").lowercase()
        val target = targetQuality.lowercase()
        val rank = when {
            q.contains("2160") || q.contains("4k") || q.contains("uhd") -> 4
            q.contains("1080") || q.contains("fhd") -> 3
            q.contains("720") || q.contains("hd") -> 2
            q.contains("480") || q.contains("sd") -> 1
            else -> 2
        }
        val targetRank = when {
            target.contains("2160") || target.contains("4k") -> 4
            target.contains("1080") -> 3
            target.contains("720") -> 2
            target.contains("480") -> 1
            else -> 3
        }
        return when {
            rank == targetRank -> 100
            rank < targetRank -> 80 - (targetRank - rank) * 15
            else -> 60 - (rank - targetRank) * 15
        }
    }

    private fun parseSeedCount(seeds: String?): Int {
        if (seeds.isNullOrBlank()) return 0
        val digits = Regex("\\d+").find(seeds)?.value ?: return 0
        return digits.toIntOrNull() ?: 0
    }

    private fun parseOfflineEpisodesForSeries(metaId: String): List<EpisodeOption> {
        val byVideoId = LinkedHashMap<String, EpisodeOption>()
        val cachedMeta = downloadQueueManager.database.getMediaMeta(metaId)
        for (ep in cachedMeta?.episodes.orEmpty()) {
            byVideoId[ep.videoId] = ep
        }
        val downloadedForSeries = downloadQueueManager.downloadsFlow.value.filter { it.metaId == metaId }
        for (dl in downloadedForSeries) {
            val existing = byVideoId[dl.videoId]
            byVideoId[dl.videoId] = EpisodeOption(
                videoId = dl.videoId,
                season = dl.season ?: existing?.season ?: 1,
                episode = dl.episode ?: existing?.episode ?: 1,
                title = dl.title.ifBlank { existing?.title ?: "Episode" },
                thumbnail = dl.bestThumbModel ?: existing?.thumbnail,
                releaseDate = existing?.releaseDate,
                watched = dl.watchedCompletedAt != null || (existing?.watched == true),
                isCurrent = existing?.isCurrent ?: false,
            )
        }
        return byVideoId.values.sortedWith(compareBy<EpisodeOption> { it.season }.thenBy { it.episode })
    }

    fun openSeriesDownloadsDetails(group: OfflineSeriesGroup) {
        val item = group.meta?.toCatalogItem() ?: CatalogItem(
            id = group.metaId,
            type = "series",
            name = group.seriesName,
            poster = group.posterModel,
            background = group.backdropModel,
            releaseInfo = null,
            imdbRating = null,
        )
        openDetails(item)
    }

    fun pauseDownload(videoId: String) = downloadQueueManager.pauseDownload(videoId)

    fun resumeDownload(videoId: String) = downloadQueueManager.resumeDownload(videoId)

    fun deleteDownload(videoId: String) = downloadQueueManager.deleteDownload(videoId)

    fun deleteSeriesDownloads(metaId: String) = downloadQueueManager.deleteSeriesDownloads(metaId)

    fun pauseAllDownloads() = downloadQueueManager.pauseAllDownloads()

    fun resumeAllDownloads() = downloadQueueManager.resumeAllDownloads()

    fun deleteAllDownloads() = downloadQueueManager.deleteAllDownloads()

    fun setDownloadWifiOnly(enabled: Boolean) = downloadQueueManager.setWifiOnly(enabled)

    fun setDownloadTriggerMode(mode: DownloadTriggerMode) = downloadQueueManager.setTriggerMode(mode)

    fun setPreferredDownloadQuality(quality: String) = downloadQueueManager.setPreferredDownloadQuality(quality)

    fun setSmartAutoDeleteWatched(enabled: Boolean) = downloadQueueManager.setSmartAutoDeleteWatched(enabled)

    fun setSmartDownloadNextEpisode(enabled: Boolean) = downloadQueueManager.setSmartDownloadNextEpisode(enabled)

    // -------------------------------------------------------------------------
    // PartySync Watch Together
    // -------------------------------------------------------------------------

    fun openPartySheet() = partySyncController.openSheet()

    fun closePartySheet() = partySyncController.closeSheet()

    fun openPartyChatPopup() = partySyncController.openChatPopup()

    fun closePartyChatPopup() = partySyncController.closeChatPopup()

    fun togglePartyChatPopup() = partySyncController.toggleChatPopup()

    fun createPartyRoom(name: String) = partySyncController.createRoom(name)

    fun joinPartyRoom(code: String, name: String) = partySyncController.joinRoom(code, name)

    fun leavePartyRoom() {
        playJob?.cancel()
        playJob = null
        partySyncController.leaveRoom()
    }

    fun sendPartyChat(text: String) = partySyncController.sendChat(text)

    fun setPartyHostOnlyControl(enabled: Boolean) = partySyncController.setHostOnlyControl(enabled)

    fun transferPartyHost(targetPeerId: String) = partySyncController.transferHost(targetPeerId)

    fun forcePartySync() = partySyncController.forceSyncFromHost()

    fun syncPartyToHost() = partySyncController.syncToHostNow()

    fun updatePartyDisplayName(name: String) = partySyncController.updateDisplayName(name)

    fun updatePartyServerUrl(url: String) = partySyncController.updateServerUrl(url)

    fun resetPartyServerUrl() = partySyncController.resetServerUrl()

    fun onPlayerUserPlayPause(willPause: Boolean, positionMs: Long, speed: Float): Boolean =
        partySyncController.onUserPlayPause(willPause, positionMs, speed)

    fun onPlayerUserSeek(targetPositionMs: Long, speed: Float): Boolean =
        partySyncController.onUserSeek(targetPositionMs, speed)

    fun onPlayerUserSpeed(nextSpeed: Float, positionMs: Long): Boolean =
        partySyncController.onUserSpeedChange(nextSpeed, positionMs)

    private fun handlePartyGuestMediaRequest(media: PartyMediaState) {
        playJob?.cancel()
        subtitleObserverJob?.cancel()
        noSeedsPollJob?.cancel()
        failedStreamKeys.clear()
        playJob = viewModelScope.launch {
            val initialRoom = partySyncState.value.room ?: return@launch
            val engine = PlayerEngine.fromProfileValue(profileSettings.value?.playerType)

            fun computeSyncTiming(): Pair<Boolean, Long>? {
                val latestRoom = partySyncState.value.room ?: return null
                val paused = latestRoom.playback.status != "playing"
                val posMs = PartySyncMediaSanitizer.estimateTargetPositionMs(
                    playback = latestRoom.playback,
                    serverNowMs = System.currentTimeMillis() + partySyncState.value.clockOffsetMs,
                )
                return paused to posMs
            }

            // 1. Prefer matching local offline download (by infoHash/fileIdx, else videoId)
            val matchingDownload = withContext(Dispatchers.IO) {
                val allDownloads = downloadQueueManager.database.getAllDownloadItems()
                    .filter { it.isPlayableOffline }
                allDownloads.firstOrNull { item ->
                    !media.streamHash.isNullOrBlank() &&
                        item.infoHash.equals(media.streamHash, ignoreCase = true) &&
                        (media.fileIdx == null || item.fileIndex == null || item.fileIndex == media.fileIdx)
                } ?: allDownloads.firstOrNull { item ->
                    !media.videoId.isNullOrBlank() && item.videoId == media.videoId
                }
            }

            if (matchingDownload != null) {
                val subtitles = withContext(Dispatchers.IO) {
                    downloadQueueManager.database.getSubtitlesForVideo(matchingDownload.videoId)
                }
                val (startPaused, startPosMs) = computeSyncTiming() ?: return@launch
                val loaded = playbackRepository.loadOfflineDownload(
                    item = matchingDownload,
                    offlineSubtitles = subtitles,
                    engine = engine,
                    startPaused = startPaused,
                    overrideStartPositionMs = startPosMs,
                )
                if (loaded) {
                    resetPlaybackTransientState()
                    activeOfflineDownload = matchingDownload
                    lastPlayedOption = null
                    streams.value = streams.value.copy(isResolving = false, isOpen = false)
                    selectedDetails.value = null
                    partySyncController.setActiveSyncModeLabel("Synced (Offline File)")
                    partySyncController.setActiveMedia(media)
                    playerOpen.value = true
                    return@launch
                }
            }

            // 2. Public BitTorrent P2P stream (safe even when host uses Debrid)
            if (!media.streamHash.isNullOrBlank()) {
                runCatching { startServerInternal() }
                if (partySyncState.value.room?.code != initialRoom.code) return@launch
                val baseUrl = (serverController.state.value as? StreamingServerState.Ready)?.baseUrl?.trimEnd('/')
                if (!baseUrl.isNullOrBlank()) {
                    val matchingAddonTrackers = streams.value.streams
                        .asSequence()
                        .mapNotNull { it.core.stream.source as? com.stremio.core.types.resource.Stream.Source.Tramvai }
                        .filter { it.value.infoHash.equals(media.streamHash, ignoreCase = true) }
                        .flatMap { it.value.announce.asSequence() }
                        .toList()
                    val guestTrackers = (matchingAddonTrackers + StremioCore.DEFAULT_PUBLIC_TRACKERS).distinct()
                    val fileFilters = listOfNotNull(media.fileName?.takeIf { it.isNotBlank() })
                    val guestTorrent = com.stremio.core.types.resource.Stream.Tramvai(
                        infoHash = media.streamHash,
                        fileIdx = media.fileIdx,
                        announce = guestTrackers,
                        fileMustInclude = fileFilters,
                    )
                    val guessedIdx = StremioCore.createTorrentOnServer(
                        baseUrl = baseUrl,
                        torrent = guestTorrent,
                        connectTimeoutMs = 3_000,
                        readTimeoutMs = 5_000,
                    )
                    val (startPaused, startPosMs) = computeSyncTiming() ?: return@launch
                    val fileIdx = media.fileIdx ?: guessedIdx ?: StremioCore.STREAMING_SERVER_AUTO_FILE_INDEX
                    val torrentUrl = StremioCore.buildTorrentStreamUrl(
                        baseUrl = baseUrl,
                        infoHash = media.streamHash,
                        fileIndex = fileIdx,
                        announce = guestTrackers,
                        fileMustInclude = fileFilters,
                    )
                    val loaded = playbackRepository.loadDirectUri(
                        uri = Uri.parse(torrentUrl),
                        title = media.title,
                        startPositionMs = startPosMs,
                        engine = engine,
                        startPaused = startPaused,
                    )
                    if (loaded) {
                        resetPlaybackTransientState()
                        lastPlayedOption = null
                        streams.value = streams.value.copy(isResolving = false, isOpen = false)
                        selectedDetails.value = null
                        partySyncController.setActiveSyncModeLabel(
                            if (media.isDebridSanitized) "Synced (P2P Match)" else "Synced (Stream)",
                        )
                        partySyncController.setActiveMedia(media)
                        playerOpen.value = true
                        return@launch
                    }
                }
            }

            // 3. Direct non-Debrid public HTTP URL
            if (!media.streamUrl.isNullOrBlank()) {
                val (startPaused, startPosMs) = computeSyncTiming() ?: return@launch
                val loaded = playbackRepository.loadDirectUri(
                    uri = Uri.parse(media.streamUrl),
                    title = media.title,
                    startPositionMs = startPosMs,
                    engine = engine,
                    startPaused = startPaused,
                )
                if (loaded) {
                    resetPlaybackTransientState()
                    lastPlayedOption = null
                    streams.value = streams.value.copy(isResolving = false, isOpen = false)
                    selectedDetails.value = null
                    partySyncController.setActiveSyncModeLabel("Synced (Direct)")
                    partySyncController.setActiveMedia(media)
                    playerOpen.value = true
                    return@launch
                }
            }

            // 4. Fallback for Debrid/private links with no infoHash: close player if open and open details so guest picks a stream
            if (!media.metaId.isNullOrBlank()) {
                // Detach playJob before closePlayer() so this coroutine does not self-cancel before openDetails().
                playJob = null
                if (playerOpen.value) {
                    closePlayer()
                }
                partySyncController.closeSheet()
                openDetails(
                    CatalogItem(
                        id = media.metaId,
                        type = media.contentType ?: "movie",
                        name = media.title,
                        poster = null,
                        background = null,
                        releaseInfo = null,
                        imdbRating = null,
                    ),
                )
                partySyncController.showNoticeBanner("Host switched to a private stream — pick a stream to sync", 4000L)
            }
        }
    }
}
