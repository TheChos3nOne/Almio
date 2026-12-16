package com.stremio.mobile.partysync

import com.stremio.mobile.data.model.DownloadItemEntity
import com.stremio.mobile.data.model.StreamOption
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.math.max
import kotlin.math.roundToLong

object PartySyncMediaSanitizer {
    private val HEX_40_RE = Regex("^[a-fA-F0-9]{40}$")
    private val CREDENTIALS_RE = Regex("^[a-zA-Z0-9+.-]+://[^/@\\s]+:[^/@\\s]+@")
    private val DEBRID_OR_PRIVATE_URL_RE = Regex(
        "(?:real-?debrid|alldebrid|premiumize|debrid-?link|torbox|offcloud|easydebrid|put\\.io|easynews|/resolve/|/debrid/|[?&](?:api[_-]?key|token|auth|key|pass|password|rd|ad|pm|tb)=|(?:realdebrid|alldebrid|premiumize|debridlink|torbox|offcloud|easydebrid)=)",
        RegexOption.IGNORE_CASE,
    )
    private val HASH_WITH_IDX_RE = Regex("([a-fA-F0-9]{40})/(\\d{1,6})(?:/|\$|\\?)")
    private val HASH_ONLY_RE = Regex("\\b([a-fA-F0-9]{40})\\b")

    fun isDebridOrPrivateUrl(raw: String?): Boolean {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        if (CREDENTIALS_RE.containsMatchIn(trimmed)) return true
        val decoded = safeUrlDecode(trimmed)
        return DEBRID_OR_PRIVATE_URL_RE.containsMatchIn(trimmed) ||
            DEBRID_OR_PRIVATE_URL_RE.containsMatchIn(decoded)
    }

    fun extractTorrentFromUrl(raw: String?): Pair<String?, Int?> {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null to null
        val decoded = safeUrlDecode(trimmed)
        val combined = "$trimmed $decoded"
        val withIdx = HASH_WITH_IDX_RE.find(combined)
        if (withIdx != null) {
            val hash = withIdx.groupValues[1].lowercase()
            val idx = withIdx.groupValues[2].toIntOrNull()
            return hash to idx
        }
        val onlyHash = HASH_ONLY_RE.find(combined)
        if (onlyHash != null) {
            return onlyHash.groupValues[1].lowercase() to null
        }
        return null to null
    }

    fun buildDetailPath(contentType: String?, metaId: String?, videoId: String?): String? {
        val t = contentType?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val m = metaId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val v = videoId?.trim()?.takeIf { it.isNotEmpty() }
        val encodedType = safeUrlEncode(t)
        val encodedMeta = safeUrlEncode(m)
        return if (v != null) {
            "/detail/$encodedType/$encodedMeta/${safeUrlEncode(v)}"
        } else {
            "/detail/$encodedType/$encodedMeta"
        }
    }

    fun sanitizeFields(
        title: String?,
        contentType: String?,
        metaId: String?,
        videoId: String?,
        infoHash: String?,
        fileIdx: Int?,
        fileName: String?,
        streamUrl: String?,
        streamName: String?,
        addonBaseUrl: String?,
    ): PartyMediaState? {
        val rawUrl = streamUrl?.trim()?.takeIf {
            it.startsWith("http://", ignoreCase = true) ||
                it.startsWith("https://", ignoreCase = true)
        }
        val (urlHash, urlIdx) = extractTorrentFromUrl(rawUrl)
        val directHash = infoHash?.trim()?.takeIf { HEX_40_RE.matches(it) }?.lowercase()
        val resolvedHash = directHash ?: urlHash
        val resolvedIdx = fileIdx?.takeIf { it >= 0 } ?: urlIdx

        val rawUrlPrivate = isDebridOrPrivateUrl(rawUrl)
        val addonBasePrivate = isDebridOrPrivateUrl(addonBaseUrl)
        val isDebridSanitized = rawUrlPrivate || addonBasePrivate

        val safeUrl = if (resolvedHash == null && rawUrl != null && !isDebridSanitized) rawUrl else null
        val detailPath = buildDetailPath(contentType, metaId, videoId)

        if (resolvedHash == null && safeUrl == null && detailPath == null) {
            return null
        }

        return PartyMediaState(
            title = title?.trim()?.takeIf { it.isNotEmpty() }?.take(160) ?: "Shared Stream",
            contentType = contentType?.trim()?.takeIf { it.isNotEmpty() }?.take(32),
            metaId = metaId?.trim()?.takeIf { it.isNotEmpty() }?.take(128),
            videoId = videoId?.trim()?.takeIf { it.isNotEmpty() }?.take(128),
            streamHash = resolvedHash,
            fileIdx = resolvedIdx,
            fileName = fileName?.trim()?.takeIf { it.isNotEmpty() }?.take(260),
            streamUrl = safeUrl,
            streamName = streamName?.trim()?.takeIf { it.isNotEmpty() }?.take(160),
            detailPath = detailPath,
            playerPath = null,
            isDebridSanitized = isDebridSanitized,
        )
    }

    fun fromStreamOption(
        option: StreamOption,
        contentType: String?,
        metaId: String?,
        videoId: String?,
        displayTitle: String?,
        addonBaseUrl: String?,
    ): PartyMediaState? {
        val coreStream = option.core.stream
        val source = coreStream.source
        var infoHash: String? = null
        var fileIdx: Int? = null
        var rawUrl: String? = null

        when (source) {
            is com.stremio.core.types.resource.Stream.Source.Tramvai -> {
                infoHash = source.value.infoHash
                fileIdx = source.value.fileIdx
            }
            is com.stremio.core.types.resource.Stream.Source.Url -> {
                rawUrl = source.value.url
            }
            else -> Unit
        }

        val fileName = coreStream.behaviorHints.filename?.takeIf { it.isNotBlank() }
        return sanitizeFields(
            title = displayTitle ?: option.name,
            contentType = contentType,
            metaId = metaId,
            videoId = videoId,
            infoHash = infoHash,
            fileIdx = fileIdx,
            fileName = fileName,
            streamUrl = rawUrl,
            streamName = option.name,
            addonBaseUrl = addonBaseUrl,
        )
    }

    fun fromDownloadItem(item: DownloadItemEntity): PartyMediaState? {
        return sanitizeFields(
            title = item.displayFullTitle,
            contentType = item.type,
            metaId = item.metaId,
            videoId = item.videoId,
            infoHash = item.infoHash,
            fileIdx = item.fileIndex,
            fileName = item.filenameHint,
            streamUrl = item.streamUrl,
            streamName = item.streamName,
            addonBaseUrl = null,
        )
    }

    fun mediaIdentityKey(media: PartyMediaState?): String {
        if (media == null) return ""
        if (!media.streamHash.isNullOrBlank()) {
            return "hash:${media.streamHash}:${media.fileIdx?.toString() ?: ""}"
        }
        if (!media.streamUrl.isNullOrBlank()) {
            return "url:${media.streamUrl}"
        }
        if (!media.playerPath.isNullOrBlank()) {
            return "path:${media.playerPath}"
        }
        if (!media.detailPath.isNullOrBlank()) {
            return "detail:${media.detailPath}"
        }
        return "video:${media.videoId ?: media.metaId ?: ""}"
    }

    fun estimateTargetPositionMs(playback: PartyPlaybackState, serverNowMs: Long): Long {
        val base = max(0L, playback.positionMs)
        if (!playback.status.equals("playing", ignoreCase = true)) {
            return base
        }
        val elapsed = max(0L, serverNowMs - playback.updatedAtServerMs)
        val rate = if (playback.playbackRate.isFinite() && playback.playbackRate > 0f) {
            playback.playbackRate
        } else {
            1.0f
        }
        return base + (elapsed * rate).roundToLong()
    }

    private fun safeUrlDecode(value: String): String {
        return try {
            URLDecoder.decode(value, "UTF-8")
        } catch (_: Exception) {
            value
        }
    }

    private fun safeUrlEncode(value: String): String {
        return try {
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")
        } catch (_: Exception) {
            value
        }
    }
}
