package com.stremio.mobile.player

import android.content.Context
import android.net.Uri
import android.view.SurfaceHolder
import android.view.View
import `is`.xyz.mpv.BaseMPVView
import `is`.xyz.mpv.MPVLib
import java.io.File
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
    private var initialized = false
    private var surfaceReady = false
    private var released = false
    private var fileLoaded = false
    private var loadRequested = false
    private var desiredPaused = false
    private var eofReached = false
    private val addedSubtitleIds = mutableSetOf<String>()
    private var resizeMode = PlayerResizeMode.FIT

    private var currentUri: Uri? = null
    private var currentStartPositionMs: Long = 0L
    private var currentSubtitles: List<ExternalSubtitle> = emptyList()
    private var currentPreferredSubtitleLang: String? = null
    private var currentSubtitleStyle = PlayerSubtitleStyle()

    private val propertyReader = object : MpvTrackPropertyReader {
        override fun getInt(property: String): Int? = runCatching { MPVLib.getPropertyInt(property) }.getOrNull()
        override fun getString(property: String): String? = runCatching { MPVLib.getPropertyString(property) }.getOrNull()
        override fun getBoolean(property: String): Boolean? = runCatching { MPVLib.getPropertyBoolean(property) }.getOrNull()
    }

    private val observer = object : MPVLib.EventObserver {
        override fun eventProperty(property: String) {
            if (property == "track-list") publishState()
        }

        override fun eventProperty(property: String, value: Long) {
            publishState()
        }

        override fun eventProperty(property: String, value: Boolean) {
            if (property == "eof-reached") eofReached = value
            publishState()
        }

        override fun eventProperty(property: String, value: String) {
            publishState()
        }

        override fun eventProperty(property: String, value: Double) {
            publishState()
        }

        override fun event(eventId: Int) {
            when (eventId) {
                MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> {
                    fileLoaded = true
                    addMissingExternalSubtitles()
                    publishState(error = null, ended = false)
                }
                MPVLib.MpvEvent.MPV_EVENT_END_FILE -> {
                    if (released) return
                    val duration = mutableRuntimeState.value.durationMs
                    val position = mutableRuntimeState.value.positionMs
                    val reachedEnd = eofReached || (duration > 0 && duration - position <= 1_500)
                    if (reachedEnd) {
                        publishState(error = null, ended = true)
                    } else {
                        publishState(error = "Playback failed", ended = false)
                    }
                }
                MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> publishState(error = null, ended = false)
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
        view?.destroy()
        copyMpvAssets(appContext)
        return StremioMpvView(
            context = context,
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
        currentStartPositionMs = startPositionMs
        currentSubtitles = subtitles
        currentPreferredSubtitleLang = preferredSubtitleLang
        fileLoaded = false
        loadRequested = false
        eofReached = false
        addedSubtitleIds.clear()
        mutableRuntimeState.value = PlayerRuntimeState(isBuffering = true)
        loadIfReady()
    }

    override fun retry() {
        currentStartPositionMs = mutableRuntimeState.value.positionMs
        fileLoaded = false
        loadRequested = false
        eofReached = false
        addedSubtitleIds.clear()
        mutableRuntimeState.value = mutableRuntimeState.value.copy(error = null, ended = false, isBuffering = true)
        loadIfReady(force = true)
    }

    override fun play() {
        desiredPaused = false
        if (!initialized) return
        MPVLib.setPropertyBoolean("pause", false)
        publishState()
    }

    override fun pause() {
        desiredPaused = true
        if (!initialized) return
        MPVLib.setPropertyBoolean("pause", true)
        publishState()
    }

    override fun seekTo(positionMs: Long) {
        if (!initialized) return
        MPVLib.command(arrayOf("seek", (positionMs.coerceAtLeast(0L) / 1000.0).toString(), "absolute+keyframes"))
        publishState()
    }

    override fun seekToExact(positionMs: Long) {
        if (!initialized) return
        MPVLib.command(arrayOf("seek", (positionMs.coerceAtLeast(0L) / 1000.0).toString(), "absolute+exact"))
        publishState()
    }

    override fun setPlaybackSpeed(speed: Float) {
        if (!initialized) return
        MPVLib.setPropertyDouble("speed", speed.toDouble())
        publishState()
    }

    override fun setResizeMode(mode: PlayerResizeMode) {
        resizeMode = mode
        applyResizeMode()
    }

    override fun selectAudioTrack(id: String) {
        val parsed = MpvTrackId.parse(id) ?: return
        if (parsed.kind != "audio" || !initialized) return
        MPVLib.setPropertyInt("aid", parsed.mpvId)
        publishState()
    }

    override fun selectSubtitleTrack(id: String) {
        if (id.startsWith(EXTERNAL_SUB_PREFIX)) {
            val externalId = id.removePrefix(EXTERNAL_SUB_PREFIX)
            val sub = currentSubtitles.firstOrNull { it.id == externalId } ?: return
            if (initialized && addedSubtitleIds.add(sub.id)) {
                runMpvSubAdd(sub, select = true)
            }
            publishState()
            return
        }
        val parsed = MpvTrackId.parse(id) ?: return
        if (parsed.kind != "sub" || !initialized) return
        MPVLib.setPropertyInt("sid", parsed.mpvId)
        publishState()
    }

    override fun disableSubtitles() {
        if (!initialized) return
        MPVLib.setPropertyString("sid", "no")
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
        if (fileLoaded) addMissingExternalSubtitles()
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
        scope.cancel()
        runCatching { MPVLib.removeObserver(observer) }
        view?.destroy()
        view = null
        initialized = false
        mutableRuntimeState.value = PlayerRuntimeState()
    }

    private fun loadIfReady(force: Boolean = false) {
        val uri = currentUri ?: return
        if (!initialized || !surfaceReady) return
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
        MPVLib.command(command)
        MPVLib.setPropertyBoolean("pause", desiredPaused)
        publishState(error = null, ended = false)
    }

    private fun addMissingExternalSubtitles() {
        if (!initialized) return
        currentSubtitles.forEach { subtitle ->
            // Only eagerly load local subtitle files on startup; remote addon subtitles are
            // exposed in subtitleTracks and fetched via sub-add on demand when selected.
            if (!subtitle.local) return@forEach
            if (!addedSubtitleIds.add(subtitle.id)) return@forEach
            val select = currentPreferredSubtitleLang != null &&
                LanguageCatalog.matches(subtitle.lang, currentPreferredSubtitleLang)
            runMpvSubAdd(subtitle, select = select || subtitle.local)
        }
    }

    private fun runMpvSubAdd(subtitle: ExternalSubtitle, select: Boolean) {
        val baseLabel = subtitle.label?.takeIf { it.isNotBlank() } ?: subtitle.lang
        val label = if (subtitle.source != null) "$baseLabel (${subtitle.source})" else baseLabel
        val subPath = if (subtitle.url.startsWith("file://", ignoreCase = true)) {
            Uri.parse(subtitle.url).path ?: subtitle.url
        } else {
            subtitle.url
        }
        MPVLib.command(
            arrayOf(
                "sub-add",
                subPath,
                if (select) "select" else "auto",
                label,
                subtitle.lang,
            )
        )
    }

    private fun applyResizeMode() {
        if (!initialized) return
        val properties = MpvResizeMapper.properties(resizeMode)
        MPVLib.setPropertyBoolean("keepaspect", properties.keepAspect)
        MPVLib.setPropertyDouble("panscan", properties.panscan)
    }

    private fun applySubtitleStyle() {
        if (!initialized) return
        val style = currentSubtitleStyle
        MPVLib.setPropertyDouble("sub-scale", style.sizePercent / 100.0)
        MPVLib.setPropertyDouble("sub-pos", 100.0 - ((style.offsetPercent / 100.0) * 30.0))
        MPVLib.setPropertyDouble("sub-delay", style.delayMs / 1000.0)
        runCatching { MPVLib.setPropertyString("sub-color", style.textColor) }
        runCatching { MPVLib.setPropertyString("sub-back-color", style.backgroundColor) }
        runCatching { MPVLib.setPropertyString("sub-border-color", style.outlineColor) }
        runCatching {
            MPVLib.setPropertyString("sub-ass-override", if (style.assStyling) "no" else "force")
        }
    }

    private fun publishState(
        error: String? = mutableRuntimeState.value.error,
        ended: Boolean = mutableRuntimeState.value.ended,
    ) {
        if (!initialized) return

        val durationMs = (runCatching { MPVLib.getPropertyDouble("duration/full") }.getOrNull() ?: 0.0)
            .coerceAtLeast(0.0)
            .times(1000.0)
            .toLong()
        val positionMs = (runCatching { MPVLib.getPropertyDouble("time-pos/full") }.getOrNull() ?: 0.0)
            .coerceAtLeast(0.0)
            .times(1000.0)
            .toLong()
        val paused = runCatching { MPVLib.getPropertyBoolean("pause") }.getOrNull() ?: true
        val buffering = runCatching { MPVLib.getPropertyBoolean("paused-for-cache") }.getOrNull() ?: false
        val speed = (runCatching { MPVLib.getPropertyDouble("speed") }.getOrNull() ?: 1.0).toFloat()
        val (audioTracks, parsedSubtitleTracks) = MpvTrackParser.parse(propertyReader)
        val loadedSubtitles = parsedSubtitleTracks.map { enrichSubtitleTrack(it) }
        val unloadedExternalSubtitles = currentSubtitles
            .filter { it.id !in addedSubtitleIds }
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
        val sid = runCatching { MPVLib.getPropertyString("sid") }.getOrNull()

        val width = runCatching { MPVLib.getPropertyInt("width") }.getOrNull() ?: 0
        val height = runCatching { MPVLib.getPropertyInt("height") }.getOrNull() ?: 0
        val fps = runCatching { MPVLib.getPropertyDouble("container-fps") }.getOrNull()?.toFloat() ?: 0f

        mutableRuntimeState.value = PlayerRuntimeState(
            isPlaying = !paused && !buffering && error == null && !ended,
            isBuffering = buffering || (!fileLoaded && error == null && !ended),
            positionMs = positionMs,
            durationMs = durationMs,
            bufferedPositionMs = durationMs,
            speed = speed,
            audioTracks = audioTracks,
            subtitleTracks = subtitleTracks,
            subtitlesDisabled = sid == "no" || subtitleTracks.none { it.selected },
            error = error,
            ended = ended,
            videoWidth = width,
            videoHeight = height,
            videoFrameRate = fps,
        )
    }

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
