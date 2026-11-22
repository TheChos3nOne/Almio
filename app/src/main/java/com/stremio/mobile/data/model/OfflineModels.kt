package com.stremio.mobile.data.model

import android.net.Uri
import com.stremio.mobile.player.ExternalSubtitle
import java.io.File
import java.util.Locale

enum class DownloadStatus {
    QUEUED,
    DOWNLOADING,
    PAUSED,
    COMPLETED,
    FAILED;

    val isActive: Boolean
        get() = this == QUEUED || this == DOWNLOADING

    companion object {
        fun fromString(value: String?): DownloadStatus {
            return entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: FAILED
        }
    }
}

enum class DownloadSourceType {
    HTTP,
    TORRENT;

    companion object {
        fun fromString(value: String?): DownloadSourceType {
            return entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: HTTP
        }
    }
}

enum class DownloadTriggerMode(val prefValue: String, val label: String) {
    QUICK_DOWNLOAD("quick", "Quick Download (Auto-select best quality)"),
    ASK_EVERY_TIME("ask", "Ask Every Time (Choose stream manually)");

    companion object {
        fun fromPref(value: String?): DownloadTriggerMode {
            return entries.firstOrNull { it.prefValue.equals(value, ignoreCase = true) } ?: QUICK_DOWNLOAD
        }
    }
}

data class OfflineMediaMetaEntity(
    val metaId: String,
    val type: String,
    val name: String,
    val year: String? = null,
    val runtime: String? = null,
    val imdbRating: String? = null,
    val description: String? = null,
    val genres: List<String> = emptyList(),
    val cast: List<String> = emptyList(),
    val director: List<String> = emptyList(),
    val localPosterPath: String? = null,
    val localBackdropPath: String? = null,
    val remotePosterUrl: String? = null,
    val remoteBackdropUrl: String? = null,
    val episodes: List<EpisodeOption> = emptyList(),
    val updatedAt: Long = System.currentTimeMillis(),
) {
    val bestPosterModel: String?
        get() = localPosterPath?.takeIf { File(it).exists() }?.let { Uri.fromFile(File(it)).toString() }
            ?: remotePosterUrl

    val bestBackdropModel: String?
        get() = localBackdropPath?.takeIf { File(it).exists() }?.let { Uri.fromFile(File(it)).toString() }
            ?: remoteBackdropUrl
            ?: bestPosterModel

    fun toCatalogItem(): CatalogItem {
        return CatalogItem(
            id = metaId,
            type = type,
            name = name,
            poster = bestPosterModel,
            background = bestBackdropModel,
            releaseInfo = year,
            imdbRating = imdbRating,
        )
    }

    fun toMetaDetails(): MetaDetails {
        return MetaDetails(
            item = toCatalogItem(),
            description = description,
            genres = genres,
            cast = cast,
            director = director,
            runtime = runtime,
            year = year,
            trailer = null,
            isLoading = false,
            error = null,
        )
    }
}

data class DownloadItemEntity(
    val videoId: String,
    val metaId: String,
    val type: String,
    val title: String,
    val seriesName: String,
    val season: Int? = null,
    val episode: Int? = null,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val sourceType: DownloadSourceType = DownloadSourceType.HTTP,
    val streamUrl: String? = null,
    val infoHash: String? = null,
    val fileIndex: Int? = null,
    val trackers: List<String> = emptyList(),
    val fileMustInclude: List<String> = emptyList(),
    val requestHeaders: Map<String, String> = emptyMap(),
    val streamName: String = "",
    val addonTitle: String = "",
    val quality: String? = null,
    val bingeGroup: String? = null,
    val filenameHint: String? = null,
    val localVideoPath: String,
    val localThumbPath: String? = null,
    val remoteThumbUrl: String? = null,
    val totalBytes: Long = 0L,
    val downloadedBytes: Long = 0L,
    val downloadSpeedBps: Long = 0L,
    val etaSeconds: Long = -1L,
    val errorReason: String? = null,
    val playbackPositionMs: Long = 0L,
    val durationMs: Long = 0L,
    val watchedCompletedAt: Long? = null,
    val needsProgressSync: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val completedAt: Long? = null,
) {
    val progressFraction: Float
        get() = when {
            status == DownloadStatus.COMPLETED -> 1f
            totalBytes > 0L -> (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }

    val progressPercent: Int
        get() = (progressFraction * 100f).toInt().coerceIn(0, 100)

    val watchProgressFraction: Float
        get() = if (durationMs > 0L) {
            (playbackPositionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }

    val displayEpisodeCode: String?
        get() = if ((season ?: 0) > 0 && (episode ?: 0) > 0) {
            String.format(Locale.US, "S%02dE%02d", season, episode)
        } else {
            null
        }

    val displayFullTitle: String
        get() = if (type == "series") {
            val epCode = displayEpisodeCode
            if (epCode != null) "$seriesName · $epCode · $title" else "$seriesName · $title"
        } else {
            title
        }

    val bestThumbModel: String?
        get() = localThumbPath?.takeIf { File(it).exists() }?.let { Uri.fromFile(File(it)).toString() }
            ?: remoteThumbUrl

    val isPlayableOffline: Boolean
        get() {
            if (status != DownloadStatus.COMPLETED || localVideoPath.isBlank()) return false
            val f = File(localVideoPath)
            return f.exists() && f.length() >= MIN_VALID_VIDEO_BYTES
        }

    companion object {
        const val MIN_VALID_VIDEO_BYTES = 512L * 1024L // 512 KB minimum for a valid video file
    }
}

val StreamOption.isDownloadable: Boolean
    get() = when (val src = core.stream.source) {
        is com.stremio.core.types.resource.Stream.Source.Url -> {
            val url = src.value.url.trim()
            (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) &&
                !url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
        }
        is com.stremio.core.types.resource.Stream.Source.Tramvai -> {
            src.value.infoHash.trim().length == 40
        }
        else -> false
    }

data class OfflineSubtitleEntity(
    val id: String,
    val videoId: String,
    val languageCode: String,
    val label: String,
    val sourceAddon: String,
    val format: String,
    val localFilePath: String,
    val remoteUrl: String,
) {
    fun toExternalSubtitle(): ExternalSubtitle {
        val file = File(localFilePath)
        val uriStr = if (file.exists()) Uri.fromFile(file).toString() else remoteUrl
        return ExternalSubtitle(
            id = "offline:$id",
            lang = languageCode,
            url = uriStr,
            label = label,
            source = "$sourceAddon · Offline",
            origin = "OFFLINE",
            addonSubtitleId = id,
            embedded = false,
            local = false,
        )
    }
}

data class OfflineSeriesGroup(
    val metaId: String,
    val seriesName: String,
    val posterModel: String?,
    val backdropModel: String?,
    val meta: OfflineMediaMetaEntity?,
    val episodes: List<DownloadItemEntity>,
) {
    val completedCount: Int
        get() = episodes.count { it.status == DownloadStatus.COMPLETED }

    val activeCount: Int
        get() = episodes.count { it.status.isActive || it.status == DownloadStatus.PAUSED }

    val totalBytes: Long
        get() = episodes.sumOf { if (it.status == DownloadStatus.COMPLETED) it.downloadedBytes.coerceAtLeast(it.totalBytes) else it.downloadedBytes }
}

data class StorageStats(
    val totalSpaceBytes: Long = 0L,
    val freeSpaceBytes: Long = 0L,
    val usedByDownloadsBytes: Long = 0L,
    val storagePath: String = "",
) {
    val usedByOtherBytes: Long
        get() = (totalSpaceBytes - freeSpaceBytes - usedByDownloadsBytes).coerceAtLeast(0L)
}

fun formatBytesHuman(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
        bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
        else -> "$bytes B"
    }
}

fun formatSpeedHuman(bps: Long): String {
    if (bps <= 0L) return "0 KB/s"
    return "${formatBytesHuman(bps)}/s"
}

fun formatEtaHuman(seconds: Long): String {
    if (seconds < 0L) return "Calculating…"
    if (seconds == 0L) return "Almost done"
    val hrs = seconds / 3600
    val mins = (seconds % 3600) / 60
    val secs = seconds % 60
    return when {
        hrs > 0 -> "${hrs}h ${mins}m left"
        mins > 0 -> "${mins}m ${secs}s left"
        else -> "${secs}s left"
    }
}

data class TorrentFamily(
    val metaId: String,
    val season: Int? = null,
    val addonTitle: String? = null,
    val quality: String? = null,
    val bingeGroup: String? = null,
    val releaseGroup: String? = null,
    val hasDualAudio: Boolean = false,
    val isDirectOrDebrid: Boolean = false,
    val sampleStreamName: String = "",
    val sampleDescription: String = "",
)

fun extractReleaseGroup(name: String?, description: String?): String? {
    val text = "${name ?: ""} ${description ?: ""}"
    val bracketMatch = Regex("\\[([a-zA-Z0-9_.-]+)\\]").find(text)
    if (bracketMatch != null) {
        val group = bracketMatch.groupValues[1]
        val skip = listOf("1080p", "720p", "2160p", "4k", "dual audio", "hevc", "av1", "x264", "x265", "aac", "10bit", "hdr", "repack")
        if (group.lowercase() !in skip) return group
    }
    return null
}

fun isDualAudio(name: String?, description: String?): Boolean {
    val text = "${name ?: ""} ${description ?: ""}".lowercase()
    return text.contains("dual") || text.contains("multi-audio") || text.contains("multi audio") || text.contains("dub")
}

fun StreamOption.toTorrentFamily(metaId: String, season: Int?): TorrentFamily {
    val isDirect = core.stream.source !is com.stremio.core.types.resource.Stream.Source.Tramvai
    val fullDesc = description ?: cleanDescription ?: ""
    return TorrentFamily(
        metaId = metaId,
        season = season,
        addonTitle = addonTitle.takeIf { it.isNotBlank() },
        quality = quality,
        bingeGroup = core.stream.behaviorHints.bingeGroup.takeIf { !it.isNullOrBlank() },
        releaseGroup = extractReleaseGroup(name, fullDesc),
        hasDualAudio = isDualAudio(name, fullDesc),
        isDirectOrDebrid = isDirect,
        sampleStreamName = name,
        sampleDescription = fullDesc,
    )
}

