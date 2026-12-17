package com.stremio.mobile.data.repository

import android.net.Uri
import com.stremio.mobile.core.StremioCore
import com.stremio.mobile.data.model.DownloadItemEntity
import com.stremio.mobile.data.model.OfflineSubtitleEntity
import com.stremio.mobile.data.model.StreamOption
import com.stremio.mobile.player.ExternalSubtitle
import com.stremio.mobile.player.LanguageCatalog
import com.stremio.mobile.player.PlaybackManager
import com.stremio.mobile.player.PlaybackState
import com.stremio.mobile.player.Player
import com.stremio.mobile.player.PlayerEngine
import com.stremio.mobile.player.PlayerSubtitleStyle
import com.stremio.mobile.player.PlayerTrackOption
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

class PlaybackRepository(
    private val core: StremioCore,
    private val playbackManager: PlaybackManager
) {
    val state: StateFlow<PlaybackState> get() = playbackManager.state

    fun getPlayer(): Player? = playbackManager.getPlayer()

    fun attachView(view: android.view.View) = playbackManager.attachView(view)

    fun detachView() = playbackManager.detachView()

    fun release() = playbackManager.release()

    fun play() = playbackManager.play()

    fun pause() = playbackManager.pause()

    fun beginResolving(title: String?) = playbackManager.beginResolving(title)

    fun loadOfflineDownload(
        item: DownloadItemEntity,
        offlineSubtitles: List<OfflineSubtitleEntity>,
        engine: PlayerEngine = PlayerEngine.EXO,
        startPaused: Boolean = false,
        overrideStartPositionMs: Long? = null,
    ): Boolean {
        val videoFile = File(item.localVideoPath)
        if (!videoFile.exists() || videoFile.length() < 512 * 1024L) return false

        val localUri = Uri.fromFile(videoFile)
        runCatching {
            core.loadOfflinePlayer(
                type = item.type,
                metaId = item.metaId,
                videoId = item.videoId,
                localUrl = localUri.toString(),
                filename = item.filenameHint ?: videoFile.name,
            )
        }

        val subtitles = offlineSubtitles.map { it.toExternalSubtitle() }
        val preferredLang = runCatching { core.getSubtitleSettings().language }.getOrNull()
        val settings = runCatching { core.getCtx().profile.settings }.getOrNull()
        val onlineResume = runCatching {
            val state = core.getPlayer().libraryItem?.state
            if (state != null &&
                state.videoId == item.videoId &&
                (state.duration <= 0L || state.timeOffset < (state.duration * 0.95).toLong())
            ) {
                state.timeOffset.coerceAtLeast(0L)
            } else {
                0L
            }
        }.getOrDefault(0L)
        val localResume = if (
            item.watchedCompletedAt != null ||
            (item.durationMs > 0L && item.playbackPositionMs >= (item.durationMs * 0.95).toLong())
        ) {
            0L
        } else {
            item.playbackPositionMs.coerceAtLeast(0L)
        }
        val startPositionMs = overrideStartPositionMs ?: maxOf(localResume, onlineResume)

        playbackManager.load(
            uri = localUri,
            title = item.displayFullTitle,
            startPositionMs = startPositionMs,
            subtitles = subtitles,
            preferredSubtitleLang = preferredLang,
            engine = engine,
            settings = settings,
            startPaused = startPaused,
        )
        return true
    }

    fun loadDirectUri(
        uri: Uri,
        title: String,
        startPositionMs: Long = 0L,
        engine: PlayerEngine = PlayerEngine.EXO,
        startPaused: Boolean = false,
    ): Boolean {
        val preferredLang = runCatching { core.getSubtitleSettings().language }.getOrNull()
        val settings = runCatching { core.getCtx().profile.settings }.getOrNull()
        playbackManager.load(
            uri = uri,
            title = title,
            startPositionMs = startPositionMs,
            subtitles = emptyList(),
            preferredSubtitleLang = preferredLang,
            engine = engine,
            settings = settings,
            startPaused = startPaused,
        )
        return true
    }

    private suspend fun primeCorePlayerForResume(option: com.stremio.mobile.core.CoreStream) {
        runCatching {
            core.loadPlayerModel(option)
            withTimeoutOrNull(CORE_PLAYER_SYNC_TIMEOUT_MS) {
                core.playerFlow().first { player ->
                    StremioCore.selectedMatchesCoreStream(player.selected, option)
                }
            }
        }
    }

    suspend fun resolveAndLoadStream(
        option: StreamOption,
        engine: PlayerEngine = PlayerEngine.EXO,
        displayTitle: String? = null,
    ): Boolean {
        val tramvai = option.core.stream.source as? com.stremio.core.types.resource.Stream.Source.Tramvai
        val url = if (tramvai != null) {
            primeCorePlayerForResume(option.core)
            StremioCore.buildTorrentStreamUrl(
                baseUrl = StremioCore.STREAMING_SERVER_BASE,
                infoHash = tramvai.value.infoHash,
                fileIndex = tramvai.value.fileIdx,
                announce = tramvai.value.announce + StremioCore.DEFAULT_PUBLIC_TRACKERS,
                fileMustInclude = tramvai.value.fileMustInclude,
            )
        } else {
            val immediateDirect = core.directUrl(option.core.stream)?.takeIf { it.isNotBlank() }
            if (immediateDirect != null) {
                primeCorePlayerForResume(option.core)
                immediateDirect
            } else {
                withTimeoutOrNull(TORRENT_RESOLVE_TIMEOUT_MS) {
                    core.resolvePlayableUrl(option.core).first()
                }
            }
        }

        if (url.isNullOrBlank()) {
            return false
        }

        val subtitles = option.core.stream.subtitles.map {
            ExternalSubtitle(
                id = it.id,
                lang = it.lang,
                url = it.url,
                label = it.name,
                source = option.core.addonTitle,
                origin = option.core.addonTitle,
                addonSubtitleId = it.id,
                embedded = false,
            )
        }
        val preferredLang = runCatching { core.getSubtitleSettings().language }.getOrNull()
        val startPositionMs = runCatching { core.getResumePositionMs(option.core.streamRequest) }.getOrDefault(0L)
        val settings = runCatching { core.getCtx().profile.settings }.getOrNull()

        playbackManager.load(
            uri = Uri.parse(url),
            title = displayTitle ?: option.name,
            startPositionMs = startPositionMs,
            subtitles = subtitles,
            preferredSubtitleLang = preferredLang,
            engine = engine,
            settings = settings,
        )
        return true
    }

    fun playerFlow(): Flow<com.stremio.core.models.Player> = core.playerFlow()

    fun extractAddonSubtitles(player: com.stremio.core.models.Player): List<ExternalSubtitle> {
        return player.subtitles.flatMap { loadable ->
            val subtitles = loadable.ready?.subtitles ?: return@flatMap emptyList()
            subtitles.map { subtitle ->
                ExternalSubtitle(
                    id = "${loadable.request.base}:${subtitle.id}",
                    lang = subtitle.lang,
                    url = subtitle.url,
                    label = subtitle.name,
                    source = loadable.title,
                    origin = loadable.title,
                    addonSubtitleId = subtitle.id,
                    embedded = false,
                )
            }
        }
    }

    fun addExternalSubtitleTracks(tracks: List<ExternalSubtitle>) = playbackManager.addExternalSubtitleTracks(tracks)

    fun addLocalSubtitle(track: ExternalSubtitle) = playbackManager.addLocalSubtitle(track)

    fun getPlayerStreamState(): com.stremio.core.models.Player.StreamState? =
        runCatching { core.getPlayer().streamState }.getOrNull()

    fun rememberAudioTrack(track: PlayerTrackOption) {
        runCatching { core.setPlayerAudioTrack(track.id, track.languageCode ?: LanguageCatalog.toCode(track.language)) }
    }

    fun rememberSubtitleTrack(track: PlayerTrackOption) {
        runCatching {
            core.setPlayerSubtitleTrack(
                id = track.id,
                embedded = track.embedded,
                language = track.languageCode ?: LanguageCatalog.toCode(track.language),
            )
        }
    }

    fun rememberSubtitlesDisabled() {
        runCatching { core.clearPlayerSubtitleTrack() }
    }

    fun rememberSubtitleStyle(style: PlayerSubtitleStyle) {
        runCatching {
            core.setPlayerSubtitleSettings(
                delayMs = style.delayMs,
                sizePercent = style.sizePercent.toFloat(),
                offsetPercent = style.offsetPercent.toFloat(),
            )
        }
    }

    fun getNextVideo(): com.stremio.core.types.resource.Video? = runCatching { core.getNextVideo() }.getOrNull()

    fun reportTimeChanged(timeMs: Long, durationMs: Long) = runCatching { core.playerTimeChanged(timeMs, durationMs) }

    fun reportSeek(timeMs: Long, durationMs: Long) = runCatching { core.playerSeek(timeMs, durationMs) }

    fun reportPausedChanged(paused: Boolean) = runCatching { core.playerPausedChanged(paused) }

    fun reportEnded() = runCatching { core.playerEnded() }

    fun reportNextVideo() = runCatching { core.playerNextVideo() }

    fun requestStreamStatistics(infoHash: String, fileIndex: Int) = runCatching { core.requestStreamStatistics(infoHash, fileIndex) }

    fun getStreamStatistics(): com.stremio.core.models.StreamingServer.Statistics? = runCatching { core.getStreamStatistics() }.getOrNull()

    fun getSubtitlePrefs(): Pair<Int, Int> {
        val prefs = runCatching { core.getSubtitleSettings() }.getOrNull()
        return Pair(prefs?.sizePercent ?: 100, prefs?.offsetPercent ?: 0)
    }

    fun updateSubtitlePrefs(sizePercent: Int, offsetPercent: Int) {
        runCatching { core.updateSubtitleSettings(sizePercent = sizePercent, offsetPercent = offsetPercent) }
    }

    private companion object {
        private const val TORRENT_RESOLVE_TIMEOUT_MS = 12_000L
        private const val CORE_PLAYER_SYNC_TIMEOUT_MS = 150L
    }
}
