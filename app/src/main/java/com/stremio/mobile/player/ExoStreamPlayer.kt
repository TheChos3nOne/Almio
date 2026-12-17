package com.stremio.mobile.player

import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.view.View
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.text.Subtitle
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

@OptIn(UnstableApi::class)
class ExoStreamPlayer(
    context: Context,
    private val settings: com.stremio.core.types.profile.Profile.Settings? = null
) : Player {
    override val engine: PlayerEngine = PlayerEngine.EXO

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableRuntimeState = MutableStateFlow(PlayerRuntimeState())

    override val runtimeState: StateFlow<PlayerRuntimeState> = mutableRuntimeState

    private val exoPlayer = run {
        val httpDataSourceFactory = OkHttpDataSource.Factory(sharedHttpClient)
        val dataSourceFactory = DefaultDataSource.Factory(appContext, httpDataSourceFactory)
        val mediaSourceFactory = DefaultMediaSourceFactory(appContext)
            .setDataSourceFactory(dataSourceFactory)

        val hardwareDecoding = settings?.hardwareDecoding ?: true
        val renderersFactory = object : DefaultRenderersFactory(appContext) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): androidx.media3.exoplayer.audio.AudioSink {
                val audioPassthrough = settings?.audioPassthrough ?: false
                val surroundSound = settings?.surroundSound ?: false
                val audioCapabilities = when {
                    audioPassthrough -> androidx.media3.exoplayer.audio.AudioCapabilities.getCapabilities(context)
                    surroundSound -> androidx.media3.exoplayer.audio.AudioCapabilities(
                        intArrayOf(android.media.AudioFormat.ENCODING_PCM_16BIT),
                        8,
                    )
                    else -> androidx.media3.exoplayer.audio.AudioCapabilities(
                        intArrayOf(android.media.AudioFormat.ENCODING_PCM_16BIT),
                        2,
                    )
                }
                return androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                    .setAudioCapabilities(audioCapabilities)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .build()
            }
        }.setEnableDecoderFallback(true)

        if (!hardwareDecoding) {
            renderersFactory.setMediaCodecSelector { mimeType, requiresSecure, requiresTunneling ->
                val decoders = androidx.media3.exoplayer.mediacodec.MediaCodecSelector.DEFAULT
                    .getDecoderInfos(mimeType, requiresSecure, requiresTunneling)
                decoders.filter { info ->
                    val name = info.name.lowercase()
                    name.startsWith("omx.google.") || name.startsWith("c2.android.") || name.contains(".sw.") || name.endsWith(".sw")
                }
            }
        }

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 20_000,
                /* maxBufferMs = */ 60_000,
                /* bufferForPlaybackMs = */ 500,
                /* bufferForPlaybackAfterRebufferMs = */ 1_500,
            )
            .setTargetBufferBytes(64 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .setBackBuffer(15_000, true)
            .build()

        ExoPlayer.Builder(appContext)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(mediaSourceFactory)
            .setRenderersFactory(renderersFactory)
            .build()
            .apply {
                setSeekParameters(SeekParameters.CLOSEST_SYNC)
            }
    }

    private var playerView: PlayerView? = null
    private var currentUri: Uri? = null
    private var currentStartPositionMs: Long = 0L
    private var hasPlaybackProgressed: Boolean = false
    private var availableExternalSubtitles: List<ExternalSubtitle> = emptyList()
    private var attachedExternalSubtitle: ExternalSubtitle? = null
    private var selectedExternalSubtitleId: String? = null
    private var currentPreferredSubtitleLang: String? = null
    private var currentSubtitleStyle = PlayerSubtitleStyle()
    private var externalSubtitleJob: Job? = null
    private var tailPrefetchJob: Job? = null
    private var activeSidecarSubtitle: Subtitle? = null
    private var lastRenderedSidecarCues: List<Cue>? = null

    private val listener = object : androidx.media3.common.Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            publishState()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == androidx.media3.common.Player.STATE_READY || exoPlayer.currentPosition > 0L) {
                hasPlaybackProgressed = true
            }
            if (playbackState == androidx.media3.common.Player.STATE_READY) {
                tailPrefetchJob?.cancel()
                tailPrefetchJob = null
            }
            publishState(ended = playbackState == androidx.media3.common.Player.STATE_ENDED)
        }

        override fun onPlayerError(error: PlaybackException) {
            publishState(error = error.message ?: "Playback failed")
        }

        override fun onTracksChanged(tracks: Tracks) {
            publishState()
        }

        override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) {
            publishState()
        }

        override fun onCues(cueGroup: CueGroup) {
            if (activeSidecarSubtitle != null) {
                renderSidecarCues(force = true)
                playerView?.post { renderSidecarCues(force = true) }
            }
        }
    }

    init {
        exoPlayer.addListener(listener)
        scope.launch {
            var tickCount = 0
            while (isActive) {
                renderSidecarCues()
                if (tickCount % 3 == 0) {
                    publishState()
                }
                tickCount += 1
                delay(100)
            }
        }
    }

    override fun createView(context: Context): View {
        return PlayerView(context).apply {
            useController = false
            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
            resizeMode = playerView?.resizeMode ?: AspectRatioFrameLayout.RESIZE_MODE_FIT
            player = exoPlayer
            // Re-register after binding PlayerView so our listener runs after PlayerView.ComponentListener.
            exoPlayer.removeListener(listener)
            exoPlayer.addListener(listener)
            playerView = this
            applySubtitleStyleToView()
            renderSidecarCues(force = true)
        }
    }

    override fun load(
        uri: Uri,
        startPositionMs: Long,
        subtitles: List<ExternalSubtitle>,
        preferredSubtitleLang: String?,
        settings: com.stremio.core.types.profile.Profile.Settings?,
    ) {
        externalSubtitleJob?.cancel()
        externalSubtitleJob = null
        tailPrefetchJob?.cancel()
        tailPrefetchJob = null
        activeSidecarSubtitle = null
        lastRenderedSidecarCues = null
        currentUri = uri
        currentStartPositionMs = startPositionMs.coerceAtLeast(0L)
        hasPlaybackProgressed = false
        availableExternalSubtitles = subtitles.distinctBy { it.id }
        attachedExternalSubtitle = null
        selectedExternalSubtitleId = null
        currentPreferredSubtitleLang = preferredSubtitleLang

        val mediaItem = buildMediaItem(uri, null)
        exoPlayer.setMediaItem(mediaItem, startPositionMs)
        exoPlayer.prepare()
        startLocalTorrentTailPrefetch(uri)
        publishState(error = null, ended = false)
    }

    override fun retry() {
        mutableRuntimeState.value = mutableRuntimeState.value.copy(error = null, ended = false)
        currentUri?.let { uri ->
            val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
            val resumePosition = if (hasPlaybackProgressed || pos > 0L) pos else currentStartPositionMs.coerceAtLeast(0L)
            exoPlayer.setMediaItem(buildMediaItem(uri, attachedExternalSubtitle), resumePosition)
        }
        exoPlayer.prepare()
        exoPlayer.play()
    }

    fun reportNonFatalError(message: String?) {
        if (message == null) return
        publishState(error = message, ended = false)
    }

    override fun play() {
        exoPlayer.play()
        publishState()
    }

    override fun pause() {
        exoPlayer.pause()
        publishState()
    }

    override fun seekTo(positionMs: Long) {
        val targetMs = positionMs.coerceAtLeast(0L)
        hasPlaybackProgressed = true
        currentStartPositionMs = targetMs
        exoPlayer.setSeekParameters(SeekParameters.CLOSEST_SYNC)
        exoPlayer.seekTo(targetMs)
        publishState()
    }

    override fun seekToExact(positionMs: Long) {
        val targetMs = positionMs.coerceAtLeast(0L)
        hasPlaybackProgressed = true
        currentStartPositionMs = targetMs
        exoPlayer.setSeekParameters(SeekParameters.EXACT)
        exoPlayer.seekTo(targetMs)
        publishState()
    }

    override fun setPlaybackSpeed(speed: Float) {
        exoPlayer.setPlaybackSpeed(speed)
        publishState()
    }

    override fun setResizeMode(mode: PlayerResizeMode) {
        playerView?.resizeMode = when (mode) {
            PlayerResizeMode.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            PlayerResizeMode.STRETCH -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            PlayerResizeMode.ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        }
    }

    override fun selectAudioTrack(id: String) {
        val parsed = ExoTrackId.parse(id) ?: return
        if (parsed.type != PlayerTrackType.AUDIO) return
        selectTrack(parsed, C.TRACK_TYPE_AUDIO)
    }

    override fun selectSubtitleTrack(id: String) {
        if (id.startsWith(EXTERNAL_SUB_PREFIX)) {
            val externalId = id.removePrefix(EXTERNAL_SUB_PREFIX)
            val sub = availableExternalSubtitles.firstOrNull { it.id == externalId } ?: return
            if (selectedExternalSubtitleId == sub.id && activeSidecarSubtitle != null) {
                setExoTextTrackDisabled(disabled = true, clearOverrides = false)
                renderSidecarCues(force = true)
                publishState()
                return
            }
            loadExternalSubtitleSidecar(sub)
            return
        }
        val parsed = ExoTrackId.parse(id) ?: return
        if (parsed.type != PlayerTrackType.SUBTITLE) return
        externalSubtitleJob?.cancel()
        externalSubtitleJob = null
        activeSidecarSubtitle = null
        lastRenderedSidecarCues = null
        attachedExternalSubtitle = null
        selectedExternalSubtitleId = null
        enableTextTracks()
        selectTrack(parsed, C.TRACK_TYPE_TEXT)
        playerView?.subtitleView?.setCues(exoPlayer.currentCues.cues)
    }

    override fun disableSubtitles() {
        externalSubtitleJob?.cancel()
        externalSubtitleJob = null
        activeSidecarSubtitle = null
        lastRenderedSidecarCues = null
        attachedExternalSubtitle = null
        selectedExternalSubtitleId = null
        setExoTextTrackDisabled(disabled = true, clearOverrides = true)
        playerView?.subtitleView?.setCues(emptyList())
        publishState()
    }

    override fun setSubtitleStyle(style: PlayerSubtitleStyle) {
        currentSubtitleStyle = style
        applySubtitleStyleToView()
        renderSidecarCues(force = true)
    }

    override fun addExternalSubtitleTracks(tracks: List<ExternalSubtitle>) {
        val unique = (availableExternalSubtitles + tracks)
            .distinctBy { it.id }
        if (unique.size == availableExternalSubtitles.size) return
        availableExternalSubtitles = unique
        // Publish newly discovered external subtitles to UI without interrupting active playback.
        publishState()
    }

    override fun addLocalSubtitle(track: ExternalSubtitle) {
        currentPreferredSubtitleLang = LanguageCatalog.LOCAL_SUBTITLES_LANGUAGE
        val localTrack = track.copy(
            lang = track.lang.ifBlank { LanguageCatalog.LOCAL_SUBTITLES_LANGUAGE },
            origin = "LOCAL",
            embedded = false,
            local = true,
        )
        availableExternalSubtitles = (availableExternalSubtitles + localTrack).distinctBy { it.id }
        loadExternalSubtitleSidecar(localTrack)
    }

    override fun release() {
        externalSubtitleJob?.cancel()
        externalSubtitleJob = null
        tailPrefetchJob?.cancel()
        tailPrefetchJob = null
        activeSidecarSubtitle = null
        lastRenderedSidecarCues = null
        attachedExternalSubtitle = null
        selectedExternalSubtitleId = null
        scope.cancel()
        playerView?.player = null
        playerView = null
        exoPlayer.removeListener(listener)
        exoPlayer.release()
        mutableRuntimeState.value = PlayerRuntimeState()
    }

    private fun startLocalTorrentTailPrefetch(uri: Uri) {
        tailPrefetchJob?.cancel()
        tailPrefetchJob = null
        val uriString = uri.toString()
        if (!isLocalStreamingServerUri(uriString)) return

        tailPrefetchJob = scope.launch(Dispatchers.IO) {
            // Let ExoPlayer's byte-0 request reach stream-server first so cold add_torrent runs once.
            delay(100)
            if (!isActive) return@launch
            val request = Request.Builder()
                .url(uriString)
                .header("Range", "bytes=-2097152")
                .build()
            val call = sharedHttpClient.newCall(request)
            val completionHandle = coroutineContext[Job]?.invokeOnCompletion { call.cancel() }
            try {
                runCatching {
                    call.execute().use { response ->
                        if (response.isSuccessful) {
                            response.body?.byteStream()?.read()
                        }
                    }
                }
            } finally {
                completionHandle?.dispose()
            }
        }
    }

    private fun loadExternalSubtitleSidecar(sub: ExternalSubtitle) {
        externalSubtitleJob?.cancel()
        activeSidecarSubtitle = null
        lastRenderedSidecarCues = null
        selectedExternalSubtitleId = sub.id
        attachedExternalSubtitle = null
        setExoTextTrackDisabled(disabled = true, clearOverrides = true)
        playerView?.subtitleView?.setCues(emptyList())
        publishState()

        externalSubtitleJob = scope.launch {
            val result = withContext(Dispatchers.IO) {
                ExternalSubtitleParser.loadResultFromUri(
                    context = appContext,
                    okHttpClient = subtitleHttpClient,
                    url = sub.url,
                    fallbackUrl = sub.fallbackUrl,
                )
            }
            if (!isActive || selectedExternalSubtitleId != sub.id) return@launch
            when (result) {
                is ExternalSubtitleParser.LoadResult.Parsed -> {
                    activeSidecarSubtitle = result.subtitle
                    renderSidecarCues(force = true)
                    publishState()
                }
                is ExternalSubtitleParser.LoadResult.UnsupportedFormat -> {
                    // Fallback for exotic subtitle formats not handled by the lightweight sidecar parser.
                    attachedExternalSubtitle = sub.copy(url = result.workingUrl)
                    enableTextTracks()
                    rebuildMediaItemPreservingPlayback()
                }
                is ExternalSubtitleParser.LoadResult.FetchFailed -> {
                    selectedExternalSubtitleId = null
                    attachedExternalSubtitle = null
                    val transientMessage = "Could not load subtitles"
                    publishState(error = transientMessage)
                    launch {
                        delay(3_500L)
                        if (mutableRuntimeState.value.error == transientMessage) {
                            publishState(error = null)
                        }
                    }
                }
            }
        }
    }

    private fun renderSidecarCues(force: Boolean = false) {
        val subtitle = activeSidecarSubtitle ?: return
        val subtitleView = playerView?.subtitleView ?: return
        val adjustedMs = exoPlayer.currentPosition - currentSubtitleStyle.delayMs
        val cues = if (adjustedMs < 0L) emptyList() else subtitle.getCues(adjustedMs * 1000L)
        if (force || cues != lastRenderedSidecarCues) {
            lastRenderedSidecarCues = cues
            subtitleView.setCues(cues)
        }
    }

    private fun applySubtitleStyleToView() {
        playerView?.subtitleView?.let { subView ->
            val style = currentSubtitleStyle
            subView.setApplyEmbeddedFontSizes(false)
            subView.setApplyEmbeddedStyles(false)
            subView.setFractionalTextSize(0.0533f * (style.sizePercent / 100f))

            val textColor = parseSubtitleColor(style.textColor, Color.WHITE)
            val backgroundColor = parseSubtitleColor(style.backgroundColor, Color.TRANSPARENT)
            val outlineColor = parseSubtitleColor(style.outlineColor, Color.BLACK)
            subView.setStyle(
                CaptionStyleCompat(
                    textColor,
                    backgroundColor,
                    Color.TRANSPARENT,
                    if (Color.alpha(outlineColor) == 0) {
                        CaptionStyleCompat.EDGE_TYPE_NONE
                    } else {
                        CaptionStyleCompat.EDGE_TYPE_OUTLINE
                    },
                    outlineColor,
                    null,
                )
            )

            val maxPaddingPx = with(subView.resources.displayMetrics) { 150 * density }
            val bottomPadding = ((style.offsetPercent / 100f) * maxPaddingPx).toInt()
            subView.setPadding(subView.paddingLeft, subView.paddingTop, subView.paddingRight, bottomPadding)
        }
    }

    private fun rebuildMediaItemPreservingPlayback() {
        val uri = currentUri ?: return
        val position = exoPlayer.currentPosition.coerceAtLeast(0L)
        val wasPlaying = exoPlayer.isPlaying || exoPlayer.playWhenReady
        val speed = exoPlayer.playbackParameters.speed
        exoPlayer.setMediaItem(buildMediaItem(uri, attachedExternalSubtitle), position)
        exoPlayer.prepare()
        exoPlayer.setPlaybackSpeed(speed)
        if (wasPlaying) {
            exoPlayer.play()
        } else {
            exoPlayer.pause()
        }
        publishState(error = null, ended = false)
    }

    private fun buildMediaItem(
        uri: Uri,
        activeExternal: ExternalSubtitle?,
    ): MediaItem {
        val subtitleConfigs = if (activeExternal != null) {
            val baseLabel = activeExternal.label ?: activeExternal.lang
            val label = if (activeExternal.source != null) "$baseLabel (${activeExternal.source})" else baseLabel
            listOf(
                MediaItem.SubtitleConfiguration.Builder(Uri.parse(activeExternal.url))
                    .setId(activeExternal.id)
                    .setMimeType(inferSubtitleMime(activeExternal.url))
                    .setLanguage(activeExternal.lang)
                    .setLabel(label)
                    .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                    .build()
            )
        } else {
            emptyList()
        }
        return MediaItem.Builder()
            .setUri(uri)
            .setSubtitleConfigurations(subtitleConfigs)
            .build()
    }

    private fun selectTrack(parsed: ExoTrackId, media3Type: Int) {
        val group = exoPlayer.currentTracks.groups.getOrNull(parsed.groupIndex) ?: return
        if (group.type != media3Type || parsed.trackIndex !in 0 until group.length) return
        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
            .buildUpon()
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, parsed.trackIndex))
            .build()
        publishState()
    }

    private fun enableTextTracks() {
        setExoTextTrackDisabled(disabled = false, clearOverrides = false)
    }

    private fun setExoTextTrackDisabled(disabled: Boolean, clearOverrides: Boolean) {
        val disabledTypes = exoPlayer.trackSelectionParameters.disabledTrackTypes.toMutableSet()
        if (disabled) {
            disabledTypes.add(C.TRACK_TYPE_TEXT)
        } else {
            disabledTypes.remove(C.TRACK_TYPE_TEXT)
        }
        val builder = exoPlayer.trackSelectionParameters
            .buildUpon()
            .setDisabledTrackTypes(disabledTypes)
        if (clearOverrides) {
            builder.clearOverridesOfType(C.TRACK_TYPE_TEXT)
        }
        exoPlayer.trackSelectionParameters = builder.build()
    }

    private fun publishState(
        error: String? = mutableRuntimeState.value.error,
        ended: Boolean = exoPlayer.playbackState == androidx.media3.common.Player.STATE_ENDED,
    ) {
        val videoFormat = exoPlayer.videoFormat
        val videoWidth = videoFormat?.width ?: 0
        val videoHeight = videoFormat?.height ?: 0
        val videoFrameRate = videoFormat?.frameRate ?: 0f
        val subtitlesDisabled = selectedExternalSubtitleId == null &&
            exoPlayer.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)

        mutableRuntimeState.value = PlayerRuntimeState(
            isPlaying = exoPlayer.isPlaying,
            isBuffering = exoPlayer.playbackState == androidx.media3.common.Player.STATE_BUFFERING,
            positionMs = exoPlayer.currentPosition.coerceAtLeast(0L),
            durationMs = if (exoPlayer.duration == C.TIME_UNSET) 0L else exoPlayer.duration.coerceAtLeast(0L),
            bufferedPositionMs = exoPlayer.bufferedPosition.coerceAtLeast(0L),
            speed = exoPlayer.playbackParameters.speed,
            audioTracks = getTrackOptions(C.TRACK_TYPE_AUDIO),
            subtitleTracks = getTrackOptions(C.TRACK_TYPE_TEXT),
            subtitlesDisabled = subtitlesDisabled,
            error = error,
            ended = ended,
            videoWidth = videoWidth,
            videoHeight = videoHeight,
            videoFrameRate = videoFrameRate,
        )
    }

    private fun getTrackOptions(trackType: Int): List<PlayerTrackOption> {
        val options = mutableListOf<PlayerTrackOption>()
        val subtitlesDisabled = selectedExternalSubtitleId == null &&
            exoPlayer.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        val attached = attachedExternalSubtitle
        for ((groupIndex, group) in exoPlayer.currentTracks.groups.withIndex()) {
            if (group.type != trackType) continue
            for (trackIndex in 0 until group.length) {
                val format = group.getTrackFormat(trackIndex)
                if (trackType == C.TRACK_TYPE_TEXT && attached != null &&
                    (format.id == attached.id || group.mediaTrackGroup.id == attached.id)
                ) {
                    continue
                }
                val lang = LanguageCatalog.toCode(format.language)
                val label = format.label
                    ?: lang?.uppercase(Locale.ROOT)
                    ?: if (trackType == C.TRACK_TYPE_AUDIO) {
                        "Track ${options.size + 1}"
                    } else {
                        "Subtitles ${options.size + 1}"
                    }
                val optionType = if (trackType == C.TRACK_TYPE_AUDIO) PlayerTrackType.AUDIO else PlayerTrackType.SUBTITLE
                val isSelected = if (trackType == C.TRACK_TYPE_TEXT) {
                    !subtitlesDisabled && selectedExternalSubtitleId == null && group.isTrackSelected(trackIndex)
                } else {
                    group.isTrackSelected(trackIndex)
                }
                options.add(
                    PlayerTrackOption(
                        id = ExoTrackId(
                            type = optionType,
                            groupIndex = groupIndex,
                            trackIndex = trackIndex,
                        ).encode(),
                        type = optionType,
                        label = label,
                        language = format.language,
                        selected = isSelected,
                        languageCode = lang,
                        origin = if (trackType == C.TRACK_TYPE_TEXT) "EMBEDDED" else "AUDIO",
                        url = null,
                        fallbackUrl = null,
                        addonSubtitleId = null,
                        embedded = trackType == C.TRACK_TYPE_TEXT,
                        local = false,
                        exclusive = false,
                    )
                )
            }
        }
        if (trackType == C.TRACK_TYPE_TEXT) {
            availableExternalSubtitles.forEach { sub ->
                val lang = LanguageCatalog.toCode(sub.lang)
                options.add(
                    PlayerTrackOption(
                        id = "$EXTERNAL_SUB_PREFIX${sub.id}",
                        type = PlayerTrackType.SUBTITLE,
                        label = buildExternalSubtitleLabel(sub),
                        language = sub.lang,
                        selected = selectedExternalSubtitleId == sub.id,
                        languageCode = lang,
                        origin = sub.origin,
                        url = sub.url,
                        fallbackUrl = sub.fallbackUrl,
                        addonSubtitleId = sub.addonSubtitleId,
                        embedded = false,
                        local = sub.local,
                        exclusive = sub.exclusive,
                    )
                )
            }
        }
        return options
    }

    private fun buildExternalSubtitleLabel(subtitle: ExternalSubtitle): String {
        val base = subtitle.label?.takeIf { it.isNotBlank() } ?: subtitle.lang.uppercase(Locale.ROOT)
        return if (subtitle.source != null) "$base (${subtitle.source})" else base
    }

    companion object {
        private const val EXTERNAL_SUB_PREFIX = "ext:"

        internal fun isLocalStreamingServerUri(uriString: String?): Boolean {
            val raw = uriString?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            val lower = raw.lowercase(Locale.ROOT)
            val isLocalServer = lower.startsWith("http://127.0.0.1:11470/") ||
                lower.startsWith("http://localhost:11470/")
            if (!isLocalServer) return false
            val query = lower.substringAfter('?', "")
            if (query.isEmpty()) return true
            return query.split('&').none { param ->
                param == "download=1" || param == "download=true" || param == "download=yes"
            }
        }

        private val sharedHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(90, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .followRedirects(true)
                .followSslRedirects(true)
                .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
                .build()
        }

        private val subtitleHttpClient: OkHttpClient by lazy {
            sharedHttpClient.newBuilder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()
        }
    }
}

/** Addon subtitle URLs rarely carry a useful Content-Type; guess from the file extension. */
private fun inferSubtitleMime(url: String): String {
    val path = url.substringBefore('?').substringBefore('#')
    return when {
        path.endsWith(".vtt", ignoreCase = true) -> MimeTypes.TEXT_VTT
        path.endsWith(".ass", ignoreCase = true) || path.endsWith(".ssa", ignoreCase = true) -> MimeTypes.TEXT_SSA
        else -> MimeTypes.APPLICATION_SUBRIP
    }
}

private fun parseSubtitleColor(value: String?, fallback: Int): Int {
    val raw = value?.trim()?.takeIf { it.isNotBlank() } ?: return fallback
    return runCatching {
        when {
            raw.length == 9 && raw.startsWith("#") -> {
                val alpha = raw.substring(1, 3)
                val rgb = raw.substring(3)
                Color.parseColor("#$alpha$rgb")
            }
            raw.length == 7 && raw.startsWith("#") -> Color.parseColor(raw)
            else -> Color.parseColor(raw)
        }
    }.getOrDefault(fallback)
}
