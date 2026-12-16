package com.stremio.mobile.player

import android.content.Context
import android.net.Uri
import android.view.SurfaceHolder
import android.view.View
import `is`.xyz.mpv.BaseMPVView
import `is`.xyz.mpv.MPVLib
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MpvStreamPlayer(
    context: Context,
    private val settings: com.stremio.core.types.profile.Profile.Settings? = null
) : Player {
    override val engine: PlayerEngine = PlayerEngine.MPV

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableRuntimeState = MutableStateFlow(PlayerRuntimeState())

    override val runtimeState: StateFlow<PlayerRuntimeState> = mutableRuntimeState

    private var view: StremioMpvView? = null
    @Volatile private var initialized = false
    @Volatile private var surfaceReady = false
    @Volatile private var released = false
    @Volatile private var fileLoaded = false
    @Volatile private var loadRequested = false
    @Volatile private var desiredPaused = false
    @Volatile private var desiredSubtitlesDisabled = false
    @Volatile private var eofReached = false
    @Volatile private var suppressNextEndFile = false
    @Volatile private var resizeMode = PlayerResizeMode.FIT

    @Volatile private var currentUri: Uri? = null
    @Volatile private var currentStartPositionMs: Long = 0L
    @Volatile private var currentSubtitles: List<ExternalSubtitle> = emptyList()
    @Volatile private var currentPreferredSubtitleLang: String? = null
    @Volatile private var currentSubtitleStyle = PlayerSubtitleStyle()
    @Volatile private var pendingExternalSubtitleId: String? = null

    private val addedSubtitleIds = ConcurrentHashMap.newKeySet<String>()
    private val loadingSubtitleIds = ConcurrentHashMap.newKeySet<String>()

    private val trackCacheLock = Any()
    @Volatile private var tracksDirty = true
    private var cachedAudioTracks: List<PlayerTrackOption> = emptyList()
    private var cachedParsedSubtitles: List<PlayerTrackOption> = emptyList()
    private var cachedSid: String? = null
    private var cachedWidth: Int = 0
    private var cachedHeight: Int = 0
    private var cachedFps: Float = 0f

    @Volatile private var cachedPositionMs: Long = 0L
    @Volatile private var cachedDurationMs: Long = 0L
    @Volatile private var cachedBufferedMs: Long = 0L
    @Volatile private var cachedPaused: Boolean = true
    @Volatile private var cachedBuffering: Boolean = false
    @Volatile private var cachedSpeed: Float = 1f
    @Volatile private var lastTimePublishMs: Long = 0L

    private val propertyReader = object : MpvTrackPropertyReader {
        override fun getInt(property: String): Int? =
            if (!initialized || released) null else runCatching { MPVLib.getPropertyInt(property) }.getOrNull()

        override fun getString(property: String): String? =
            if (!initialized || released) null else runCatching { MPVLib.getPropertyString(property) }.getOrNull()

        override fun getBoolean(property: String): Boolean? =
            if (!initialized || released) null else runCatching { MPVLib.getPropertyBoolean(property) }.getOrNull()
    }

    private val observer = object : MPVLib.EventObserver {
        override fun eventProperty(property: String) {
            if (released) return
            if (property == "track-list") {
                tracksDirty = true
                publishState()
            }
        }

        override fun eventProperty(property: String, value: Long) {
            if (released) return
            publishState()
        }

        override fun eventProperty(property: String, value: Boolean) {
            if (released) return
            when (property) {
                "eof-reached" -> eofReached = value
                "pause" -> cachedPaused = value
                "paused-for-cache" -> cachedBuffering = value
            }
            publishState()
        }

        override fun eventProperty(property: String, value: String) {
            if (released) return
            when (property) {
                "sid" -> {
                    cachedSid = value
                    tracksDirty = true
                }
                "aid" -> tracksDirty = true
            }
            publishState()
        }

        override fun eventProperty(property: String, value: Double) {
            if (released) return
            val ms = (value.coerceAtLeast(0.0) * 1000.0).toLong()
            when (property) {
                "time-pos/full" -> {
                    cachedPositionMs = ms
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastTimePublishMs < 200L) return
                    lastTimePublishMs = now
                    publishState()
                }
                "duration/full" -> {
                    cachedDurationMs = ms
                    publishState()
                }
                "demuxer-cache-time" -> {
                    cachedBufferedMs = ms
                }
                "speed" -> {
                    cachedSpeed = value.toFloat().let { if (it.isFinite() && it > 0f) it else 1f }
                    publishState()
                }
                else -> publishState()
            }
        }

        override fun event(eventId: Int) {
            if (released) return
            when (eventId) {
                MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> {
                    suppressNextEndFile = false
                    fileLoaded = true
                    tracksDirty = true
                    if (desiredSubtitlesDisabled && initialized && !released) {
                        runCatching { MPVLib.setPropertyString("sid", "no") }
                    }
                    scope.launch(Dispatchers.IO) {
                        addMissingExternalSubtitles()
                        val pendingId = pendingExternalSubtitleId
                        if (pendingId != null && !desiredSubtitlesDisabled) {
                            val sub = currentSubtitles.firstOrNull { it.id == pendingId }
                            if (sub != null) {
                                loadExternalSubtitleAsync(sub)
                            }
                        }
                    }
                    publishState(error = null, ended = false)
                }
                MPVLib.MpvEvent.MPV_EVENT_END_FILE -> {
                    if (released) return
                    if (suppressNextEndFile) {
                        suppressNextEndFile = false
                        return
                    }
                    val duration = maxOf(cachedDurationMs, mutableRuntimeState.value.durationMs)
                    val position = maxOf(cachedPositionMs, mutableRuntimeState.value.positionMs)
                    val reachedEnd = eofReached || (duration > 0 && duration - position <= 1_500)
                    if (reachedEnd) {
                        publishState(error = null, ended = true)
                    } else {
                        publishState(error = "Playback failed", ended = false)
                    }
                }
                MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                    tracksDirty = true
                    publishState(error = null, ended = false)
                }
            }
        }
    }

    init {
        MPVLib.addObserver(observer)
        scope.launch {
            while (isActive) {
                publishState()
                delay(250)
            }
        }
    }

    override fun createView(context: Context): View {
        val currentView = view
        if (currentView != null) {
            if (initialized && fileLoaded) {
                val pos = mutableRuntimeState.value.positionMs
                if (pos > 0L) currentStartPositionMs = pos
            }
            initialized = false
            surfaceReady = false
            fileLoaded = false
            loadRequested = false
            eofReached = false
            suppressNextEndFile = false
            addedSubtitleIds.clear()
            loadingSubtitleIds.clear()
            tracksDirty = true
            runCatching { currentView.destroy() }
            view = null
        }
        copyMpvAssets(appContext)
        return StremioMpvView(
            context = appContext,
            settings = settings,
            onSurfaceReady = {
                surfaceReady = true
                applyResizeMode()
                loadIfReady()
            },
            onSurfaceDestroyed = {
                surfaceReady = false
            },
        ).also { mpvView ->
            view = mpvView
            mpvView.initialize(
                configDir = appContext.filesDir.absolutePath,
                cacheDir = appContext.cacheDir.absolutePath,
            )
            initialized = true
            applyResizeMode()
            applySubtitleStyle()
            if (desiredSubtitlesDisabled) {
                runCatching { MPVLib.setPropertyString("sid", "no") }
            }
            loadIfReady()
        }
    }

    override fun load(
        uri: Uri,
        startPositionMs: Long,
        subtitles: List<ExternalSubtitle>,
        preferredSubtitleLang: String?,
        settings: com.stremio.core.types.profile.Profile.Settings?,
    ) {
        currentUri = uri
        currentStartPositionMs = startPositionMs.coerceAtLeast(0L)
        currentSubtitles = subtitles.distinctBy { it.id }
        currentPreferredSubtitleLang = preferredSubtitleLang
        desiredSubtitlesDisabled = false
        pendingExternalSubtitleId = null
        if (fileLoaded) {
            suppressNextEndFile = true
        }
        fileLoaded = false
        loadRequested = false
        eofReached = false
        cachedPositionMs = 0L
        cachedDurationMs = 0L
        cachedBufferedMs = 0L
        cachedPaused = desiredPaused
        cachedBuffering = true
        cachedSid = null
        addedSubtitleIds.clear()
        loadingSubtitleIds.clear()
        synchronized(trackCacheLock) {
            cachedAudioTracks = emptyList()
            cachedParsedSubtitles = emptyList()
            cachedWidth = 0
            cachedHeight = 0
            cachedFps = 0f
            tracksDirty = true
        }
        mutableRuntimeState.value = PlayerRuntimeState(isBuffering = true)
        loadIfReady()
    }

    override fun retry() {
        val currentPos = maxOf(cachedPositionMs, mutableRuntimeState.value.positionMs)
        if (currentPos > 0L) {
            currentStartPositionMs = currentPos
        }
        if (fileLoaded) {
            suppressNextEndFile = true
        }
        fileLoaded = false
        loadRequested = false
        eofReached = false
        pendingExternalSubtitleId = null
        addedSubtitleIds.clear()
        loadingSubtitleIds.clear()
        tracksDirty = true
        mutableRuntimeState.value = mutableRuntimeState.value.copy(error = null, ended = false, isBuffering = true)
        loadIfReady(force = true)
    }

    override fun play() {
        desiredPaused = false
        cachedPaused = false
        if (!initialized || released) return
        runCatching { MPVLib.setPropertyBoolean("pause", false) }
        publishState()
    }

    override fun pause() {
        desiredPaused = true
        cachedPaused = true
        if (!initialized || released) return
        runCatching { MPVLib.setPropertyBoolean("pause", true) }
        publishState()
    }

    override fun seekTo(positionMs: Long) {
        val clampedMs = positionMs.coerceAtLeast(0L)
        currentStartPositionMs = clampedMs
        cachedPositionMs = clampedMs
        if (!initialized || released) return
        runCatching { MPVLib.command(arrayOf("seek", (clampedMs / 1000.0).toString(), "absolute+keyframes")) }
        publishState()
    }

    override fun seekToExact(positionMs: Long) {
        val clampedMs = positionMs.coerceAtLeast(0L)
        currentStartPositionMs = clampedMs
        cachedPositionMs = clampedMs
        if (!initialized || released) return
        runCatching { MPVLib.command(arrayOf("seek", (clampedMs / 1000.0).toString(), "absolute+exact")) }
        publishState()
    }

    override fun setPlaybackSpeed(speed: Float) {
        cachedSpeed = speed
        if (!initialized || released) return
        runCatching { MPVLib.setPropertyDouble("speed", speed.toDouble()) }
        publishState()
    }

    override fun setResizeMode(mode: PlayerResizeMode) {
        resizeMode = mode
        applyResizeMode()
    }

    override fun selectAudioTrack(id: String) {
        val parsed = MpvTrackId.parse(id) ?: return
        if (parsed.kind != "audio" || !initialized || released) return
        runCatching { MPVLib.setPropertyInt("aid", parsed.mpvId) }
        tracksDirty = true
        publishState()
    }

    override fun selectSubtitleTrack(id: String) {
        desiredSubtitlesDisabled = false
        if (id.startsWith(EXTERNAL_SUB_PREFIX)) {
            val externalId = id.removePrefix(EXTERNAL_SUB_PREFIX)
            val sub = currentSubtitles.firstOrNull { it.id == externalId } ?: return
            if (!initialized || released) return
            if (!fileLoaded) {
                pendingExternalSubtitleId = sub.id
                return
            }
            pendingExternalSubtitleId = sub.id
            if (sub.id in addedSubtitleIds) {
                val loadedTrack = synchronized(trackCacheLock) { cachedParsedSubtitles }
                    .firstOrNull { track ->
                        !track.embedded &&
                            LanguageCatalog.matches(sub.lang, track.language) &&
                            (sub.label == null || track.label.contains(sub.label, ignoreCase = true))
                    }
                loadedTrack?.let { MpvTrackId.parse(it.id) }?.let { parsed ->
                    runCatching { MPVLib.setPropertyInt("sid", parsed.mpvId) }
                    tracksDirty = true
                    publishState()
                }
                return
            }
            scope.launch(Dispatchers.IO) {
                loadExternalSubtitleAsync(sub)
            }
            return
        }
        pendingExternalSubtitleId = null
        val parsed = MpvTrackId.parse(id) ?: return
        if (parsed.kind != "sub" || !initialized || released) return
        runCatching { MPVLib.setPropertyInt("sid", parsed.mpvId) }
        tracksDirty = true
        publishState()
    }

    override fun disableSubtitles() {
        desiredSubtitlesDisabled = true
        pendingExternalSubtitleId = null
        if (!initialized || released) return
        runCatching { MPVLib.setPropertyString("sid", "no") }
        tracksDirty = true
        publishState()
    }

    override fun setSubtitleStyle(style: PlayerSubtitleStyle) {
        currentSubtitleStyle = style
        applySubtitleStyle()
    }

    override fun addExternalSubtitleTracks(tracks: List<ExternalSubtitle>) {
        val unique = (currentSubtitles + tracks)
            .distinctBy { it.id }
        if (unique.size == currentSubtitles.size) return
        currentSubtitles = unique
        tracksDirty = true
        if (fileLoaded && initialized && !released) {
            scope.launch(Dispatchers.IO) { addMissingExternalSubtitles() }
        }
        publishState()
    }

    override fun addLocalSubtitle(track: ExternalSubtitle) {
        val localTrack = track.copy(
            lang = track.lang.ifBlank { LanguageCatalog.LOCAL_SUBTITLES_LANGUAGE },
            origin = "LOCAL",
            embedded = false,
            local = true,
        )
        addExternalSubtitleTracks(listOf(localTrack))
    }

    override fun release() {
        released = true
        initialized = false
        surfaceReady = false
        fileLoaded = false
        loadRequested = false
        pendingExternalSubtitleId = null
        runCatching { MPVLib.removeObserver(observer) }
        scope.cancel()
        runCatching { view?.destroy() }
        view = null
        addedSubtitleIds.clear()
        loadingSubtitleIds.clear()
        mutableRuntimeState.value = PlayerRuntimeState()
    }

    private fun loadIfReady(force: Boolean = false) {
        val uri = currentUri ?: return
        if (!initialized || released || !surfaceReady) return
        if (!force && (fileLoaded || loadRequested)) return

        loadRequested = true
        val targetPath = if (uri.scheme.equals("file", ignoreCase = true)) {
            uri.path ?: uri.toString()
        } else {
            uri.toString()
        }
        val startSeconds = currentStartPositionMs / 1000.0
        val command = if (startSeconds > 0.0) {
            arrayOf("loadfile", targetPath, "replace", "-1", "start=$startSeconds")
        } else {
            arrayOf("loadfile", targetPath, "replace")
        }
        runCatching {
            MPVLib.command(command)
            MPVLib.setPropertyBoolean("pause", desiredPaused)
        }
        publishState(error = null, ended = false)
    }

    private fun loadExternalSubtitleAsync(sub: ExternalSubtitle) {
        if (!initialized || released || !fileLoaded) return
        if (sub.id in addedSubtitleIds) return
        if (!loadingSubtitleIds.add(sub.id)) return
        try {
            if (!initialized || released || !fileLoaded) return
            val shouldSelect = pendingExternalSubtitleId == sub.id || !desiredSubtitlesDisabled
            val ok = runMpvSubAdd(sub, select = shouldSelect)
            if (ok && initialized && !released && fileLoaded) {
                addedSubtitleIds.add(sub.id)
                tracksDirty = true
                publishState()
            } else if (!ok && initialized && !released) {
                val transientMessage = "Could not load subtitles"
                publishState(error = transientMessage)
                scope.launch {
                    delay(3_500L)
                    if (mutableRuntimeState.value.error == transientMessage) {
                        publishState(error = null)
                    }
                }
            }
        } finally {
            loadingSubtitleIds.remove(sub.id)
        }
    }

    private fun addMissingExternalSubtitles() {
        if (!initialized || released || !fileLoaded) return
        val snapshot = currentSubtitles
        snapshot.forEach { subtitle ->
            if (!initialized || released || !fileLoaded) return
            // Only eagerly load local subtitle files on startup; remote addon subtitles are
            // exposed in subtitleTracks and fetched via sub-add on demand when selected.
            if (!subtitle.local) return@forEach
            if (subtitle.id in addedSubtitleIds) return@forEach
            if (!loadingSubtitleIds.add(subtitle.id)) return@forEach
            try {
                val select = !desiredSubtitlesDisabled &&
                    (currentPreferredSubtitleLang != null &&
                        LanguageCatalog.matches(subtitle.lang, currentPreferredSubtitleLang) || subtitle.local)
                val ok = runMpvSubAdd(subtitle, select = select)
                if (ok && initialized && !released && fileLoaded) {
                    addedSubtitleIds.add(subtitle.id)
                    tracksDirty = true
                }
            } finally {
                loadingSubtitleIds.remove(subtitle.id)
            }
        }
        if (tracksDirty) {
            publishState()
        }
    }

    private fun runMpvSubAdd(subtitle: ExternalSubtitle, select: Boolean): Boolean {
        if (!initialized || released) return false
        val baseLabel = subtitle.label?.takeIf { it.isNotBlank() } ?: subtitle.lang
        val label = if (subtitle.source != null) "$baseLabel (${subtitle.source})" else baseLabel
        val candidates = buildList {
            if (subtitle.url.isNotBlank()) add(subtitle.url)
            if (!subtitle.fallbackUrl.isNullOrBlank() && subtitle.fallbackUrl != subtitle.url) {
                add(subtitle.fallbackUrl)
            }
        }
        for (rawUrl in candidates) {
            if (!initialized || released) return false
            val subPath = if (rawUrl.startsWith("file://", ignoreCase = true)) {
                Uri.parse(rawUrl).path ?: rawUrl
            } else {
                rawUrl
            }
            val succeeded = runCatching {
                MPVLib.command(
                    arrayOf(
                        "sub-add",
                        subPath,
                        if (select) "select" else "auto",
                        label,
                        subtitle.lang,
                    )
                )
                true
            }.getOrDefault(false)
            if (succeeded) return true
        }
        return false
    }

    private fun applyResizeMode() {
        if (!initialized || released) return
        val properties = MpvResizeMapper.properties(resizeMode)
        runCatching {
            MPVLib.setPropertyBoolean("keepaspect", properties.keepAspect)
            MPVLib.setPropertyDouble("panscan", properties.panscan)
        }
    }

    private fun applySubtitleStyle() {
        if (!initialized || released) return
        val style = currentSubtitleStyle
        runCatching {
            MPVLib.setPropertyDouble("sub-scale", style.sizePercent / 100.0)
            MPVLib.setPropertyDouble("sub-pos", 100.0 - ((style.offsetPercent / 100.0) * 30.0))
            MPVLib.setPropertyDouble("sub-delay", style.delayMs / 1000.0)
            MPVLib.setPropertyString("sub-color", style.textColor)
            MPVLib.setPropertyString("sub-back-color", style.backgroundColor)
            MPVLib.setPropertyString("sub-border-color", style.outlineColor)
            MPVLib.setPropertyString("sub-ass-override", if (style.assStyling) "no" else "force")
        }
    }

    private fun publishState(
        error: String? = mutableRuntimeState.value.error,
        ended: Boolean = mutableRuntimeState.value.ended,
    ) {
        if (!initialized || released) return

        val (audioTracks, loadedSubtitles, sid, width, height, fps) = synchronized(trackCacheLock) {
            if (tracksDirty) {
                tracksDirty = false
                val (audio, subs) = MpvTrackParser.parse(propertyReader)
                cachedAudioTracks = audio
                cachedParsedSubtitles = subs.map { enrichSubtitleTrack(it) }
                cachedSid = runCatching { MPVLib.getPropertyString("sid") }.getOrNull()
                cachedWidth = runCatching { MPVLib.getPropertyInt("width") }.getOrNull() ?: 0
                cachedHeight = runCatching { MPVLib.getPropertyInt("height") }.getOrNull() ?: 0
                cachedFps = runCatching { MPVLib.getPropertyDouble("container-fps") }.getOrNull()?.toFloat() ?: 0f
            }
            TrackSnapshot(
                audioTracks = cachedAudioTracks,
                loadedSubtitles = cachedParsedSubtitles,
                sid = cachedSid,
                width = cachedWidth,
                height = cachedHeight,
                fps = cachedFps,
            )
        }

        val addedSnapshot = addedSubtitleIds.toSet()
        val unloadedExternalSubtitles = currentSubtitles
            .filter { it.id !in addedSnapshot }
            .map { sub ->
                val base = sub.label?.takeIf { it.isNotBlank() } ?: sub.lang.uppercase()
                val label = if (sub.source != null) "$base (${sub.source})" else base
                PlayerTrackOption(
                    id = "$EXTERNAL_SUB_PREFIX${sub.id}",
                    type = PlayerTrackType.SUBTITLE,
                    label = label,
                    language = sub.lang,
                    selected = false,
                    languageCode = LanguageCatalog.toCode(sub.lang),
                    origin = sub.origin,
                    url = sub.url,
                    fallbackUrl = sub.fallbackUrl,
                    addonSubtitleId = sub.addonSubtitleId,
                    embedded = false,
                    local = sub.local,
                    exclusive = sub.exclusive,
                )
            }
        val subtitleTracks = loadedSubtitles + unloadedExternalSubtitles

        val durationMs = cachedDurationMs
        val positionMs = cachedPositionMs
        val cacheTimeMs = cachedBufferedMs
        val bufferedPositionMs = if (cacheTimeMs > 0L) {
            cacheTimeMs.coerceIn(positionMs, durationMs.coerceAtLeast(cacheTimeMs))
        } else {
            positionMs
        }
        val paused = cachedPaused
        val buffering = cachedBuffering
        val speed = cachedSpeed

        mutableRuntimeState.value = PlayerRuntimeState(
            isPlaying = !paused && !buffering && error == null && !ended,
            isBuffering = buffering || (!fileLoaded && error == null && !ended),
            positionMs = positionMs,
            durationMs = durationMs,
            bufferedPositionMs = bufferedPositionMs,
            speed = speed,
            audioTracks = audioTracks,
            subtitleTracks = subtitleTracks,
            subtitlesDisabled = desiredSubtitlesDisabled || sid == "no" || subtitleTracks.none { it.selected },
            error = error,
            ended = ended,
            videoWidth = width,
            videoHeight = height,
            videoFrameRate = fps,
        )
    }

    private data class TrackSnapshot(
        val audioTracks: List<PlayerTrackOption>,
        val loadedSubtitles: List<PlayerTrackOption>,
        val sid: String?,
        val width: Int,
        val height: Int,
        val fps: Float,
    )

    private fun enrichSubtitleTrack(track: PlayerTrackOption): PlayerTrackOption {
        if (track.embedded) return track
        val external = currentSubtitles.firstOrNull { subtitle ->
            LanguageCatalog.matches(subtitle.lang, track.language) &&
                (subtitle.label == null || track.label.contains(subtitle.label, ignoreCase = true))
        } ?: currentSubtitles.firstOrNull { subtitle ->
            LanguageCatalog.matches(subtitle.lang, track.language)
        } ?: return track

        return track.copy(
            origin = external.origin,
            url = external.url,
            fallbackUrl = external.fallbackUrl,
            addonSubtitleId = external.addonSubtitleId,
            local = external.local,
            exclusive = external.exclusive,
        )
    }
    private class StremioMpvView(
        context: Context,
        private val settings: com.stremio.core.types.profile.Profile.Settings?,
        private val onSurfaceReady: () -> Unit,
        private val onSurfaceDestroyed: () -> Unit,
    ) : BaseMPVView(context, null) {
        override fun initOptions() {
            setVo("gpu")
            MPVLib.setOptionString("profile", "fast")
            MPVLib.setOptionString("gpu-context", "android")
            MPVLib.setOptionString("opengl-es", "yes")

            val hardwareDecoding = settings?.hardwareDecoding ?: true
            if (hardwareDecoding) {
                MPVLib.setOptionString("hwdec", "mediacodec,mediacodec-copy")
                MPVLib.setOptionString("hwdec-codecs", "h264,hevc,mpeg4,mpeg2video,vp8,vp9,av1")
            } else {
                MPVLib.setOptionString("hwdec", "no")
            }

            val audioPassthrough = settings?.audioPassthrough ?: false
            if (audioPassthrough) {
                MPVLib.setOptionString("audio-spdif", "ac3,dts,eac3,truehd,dts-hd")
            } else {
                MPVLib.setOptionString("audio-spdif", "")
            }

            val surroundSound = settings?.surroundSound ?: false
            if (surroundSound) {
                MPVLib.setOptionString("audio-channels", "auto-safe")
            } else {
                MPVLib.setOptionString("audio-channels", "stereo")
            }

            MPVLib.setOptionString("ao", "audiotrack,opensles")
            MPVLib.setOptionString("audio-set-media-role", "yes")
            MPVLib.setOptionString("tls-verify", "yes")
            MPVLib.setOptionString("tls-ca-file", "${context.filesDir.absolutePath}/cacert.pem")
            MPVLib.setOptionString("input-default-bindings", "yes")
            MPVLib.setOptionString(
                "stream-lavf-o",
                "reconnect=1,reconnect_on_network_error=1,reconnect_on_http_error=%23%408,429,500,502,503,504,reconnect_delay_max=15",
            )
            MPVLib.setOptionString("cache", "yes")
            MPVLib.setOptionString("demuxer-readahead-secs", "60")
            MPVLib.setOptionString("demuxer-max-bytes", "${96 * 1024 * 1024}")
            MPVLib.setOptionString("demuxer-max-back-bytes", "${32 * 1024 * 1024}")
        }

        override fun postInitOptions() {
            MPVLib.setOptionString("save-position-on-quit", "no")
        }

        override fun observeProperties() {
            MPVLib.observeProperty("time-pos/full", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
            MPVLib.observeProperty("duration/full", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
            MPVLib.observeProperty("demuxer-cache-time", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
            MPVLib.observeProperty("pause", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
            MPVLib.observeProperty("paused-for-cache", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
            MPVLib.observeProperty("eof-reached", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
            MPVLib.observeProperty("speed", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
            MPVLib.observeProperty("sid", MPVLib.MpvFormat.MPV_FORMAT_STRING)
            MPVLib.observeProperty("aid", MPVLib.MpvFormat.MPV_FORMAT_STRING)
            MPVLib.observeProperty("track-list", MPVLib.MpvFormat.MPV_FORMAT_NONE)
        }

        override fun surfaceCreated(holder: SurfaceHolder) {
            super.surfaceCreated(holder)
            onSurfaceReady()
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            onSurfaceDestroyed()
            super.surfaceDestroyed(holder)
        }
    }
    companion object {
        private const val EXTERNAL_SUB_PREFIX = "ext:"
    }
}

private fun copyMpvAssets(context: Context) {
    val outFile = File(context.filesDir, "cacert.pem")
    val assetManager = context.assets
    assetManager.open("cacert.pem").use { input ->
        if (outFile.exists() && outFile.length() == input.available().toLong()) {
            return
        }
        outFile.outputStream().use { output -> input.copyTo(output) }
    }
}
