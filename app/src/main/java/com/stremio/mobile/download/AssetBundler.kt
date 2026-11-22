package com.stremio.mobile.download

import android.net.Uri
import com.stremio.mobile.core.StremioCore
import com.stremio.mobile.data.model.DownloadItemEntity
import com.stremio.mobile.data.model.OfflineMediaMetaEntity
import com.stremio.mobile.data.model.OfflineSubtitleEntity
import com.stremio.mobile.player.ExternalSubtitle
import com.stremio.mobile.player.LanguageCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class AssetBundler(
    private val storageVolumeManager: StorageVolumeManager,
    private val database: OfflineDatabase,
    private val core: StremioCore,
) {
    suspend fun bundleAssetsForDownload(
        meta: OfflineMediaMetaEntity,
        item: DownloadItemEntity,
        streamSubtitles: List<ExternalSubtitle> = emptyList(),
        videoHash: String? = null,
        videoSize: Long? = null,
    ) = withContext(Dispatchers.IO) {
        // 1. Cache Poster & Backdrop images locally
        var localPoster = meta.localPosterPath?.takeIf { File(it).exists() }
        if (localPoster == null && !meta.remotePosterUrl.isNullOrBlank()) {
            val posterTarget = storageVolumeManager.posterFile(meta.metaId)
            if (downloadBinaryAsset(meta.remotePosterUrl, posterTarget)) {
                localPoster = posterTarget.absolutePath
            }
        }

        var localBackdrop = meta.localBackdropPath?.takeIf { File(it).exists() }
        if (localBackdrop == null && !meta.remoteBackdropUrl.isNullOrBlank()) {
            val backdropTarget = storageVolumeManager.backdropFile(meta.metaId)
            if (downloadBinaryAsset(meta.remoteBackdropUrl, backdropTarget)) {
                localBackdrop = backdropTarget.absolutePath
            }
        }

        if (localPoster != null || localBackdrop != null) {
            database.updateMediaMetaArtwork(
                metaId = meta.metaId,
                localPosterPath = localPoster,
                localBackdropPath = localBackdrop,
            )
        }

        // 2. Cache Episode Thumbnail if available
        if (!item.remoteThumbUrl.isNullOrBlank()) {
            val thumbTarget = storageVolumeManager.thumbFile(item.metaId, item.videoId)
            if (downloadBinaryAsset(item.remoteThumbUrl, thumbTarget)) {
                database.updateVideoThumbPath(item.videoId, thumbTarget.absolutePath)
            }
        }

        // 3. Fetch & Bundle Subtitles for Offline Playback
        runCatching {
            bundleSubtitlesForVideo(
                item = item,
                streamSubtitles = streamSubtitles,
                videoHash = videoHash,
                videoSize = videoSize,
            )
        }.onFailure { error ->
            Timber.w(error, "Subtitle bundling encountered non-fatal error for %s", item.videoId)
        }
    }

    private fun bundleSubtitlesForVideo(
        item: DownloadItemEntity,
        streamSubtitles: List<ExternalSubtitle>,
        videoHash: String?,
        videoSize: Long?,
    ) {
        val preferredLang = runCatching { core.getSubtitleSettings().language }.getOrNull()
        val candidateTracks = mutableListOf<ExternalSubtitle>()
        candidateTracks.addAll(streamSubtitles)

        // Discover subtitle addon endpoints from user's installed addons + OpenSubtitles v3 fallback
        val subtitleAddonBases = discoverSubtitleAddonBases()
        for ((addonName, baseUrl) in subtitleAddonBases) {
            val fetched = fetchSubtitlesFromAddon(
                baseUrl = baseUrl,
                addonName = addonName,
                type = item.type,
                videoId = item.videoId,
                videoHash = videoHash,
                videoSize = videoSize,
            )
            candidateTracks.addAll(fetched)
        }

        if (candidateTracks.isEmpty()) return

        // Group by normalized language code and prioritize preferred language + English + others
        val groupedByLang = candidateTracks
            .filter { it.url.startsWith("http://") || it.url.startsWith("https://") }
            .distinctBy { it.url }
            .groupBy { LanguageCatalog.toCode(it.lang) ?: it.lang.lowercase().take(3) }

        val prioritizedLangs = buildList {
            preferredLang?.let { LanguageCatalog.toCode(it) ?: it }?.let { add(it) }
            add("en")
            add("eng")
            groupedByLang.keys.take(6).forEach { add(it) }
        }.distinct()

        val savedEntities = mutableListOf<OfflineSubtitleEntity>()
        for (langKey in prioritizedLangs) {
            val matchingTracks = groupedByLang.entries
                .filter { (k, _) -> k.equals(langKey, ignoreCase = true) || LanguageCatalog.matches(k, langKey) }
                .flatMap { it.value }
                .distinctBy { it.url }
                .take(MAX_SUBS_PER_LANGUAGE)

            matchingTracks.forEachIndexed { index, track ->
                val format = inferSubtitleFormat(track.url)
                val safeId = "${item.videoId}_${langKey}_${index}_${track.id.hashCode()}"
                val destFile = storageVolumeManager.subtitleFile(
                    metaId = item.metaId,
                    videoId = item.videoId,
                    subId = safeId,
                    format = format,
                )
                if (downloadBinaryAsset(track.url, destFile) && destFile.length() > 16L) {
                    val code = LanguageCatalog.toCode(track.lang) ?: track.lang
                    val readableLang = runCatching { Locale(code).displayLanguage }.getOrNull()
                        ?.takeIf { it.isNotBlank() } ?: track.lang.uppercase()
                    savedEntities.add(
                        OfflineSubtitleEntity(
                            id = safeId,
                            videoId = item.videoId,
                            languageCode = track.lang,
                            label = track.label?.takeIf { it.isNotBlank() } ?: "$readableLang #${index + 1}",
                            sourceAddon = track.source ?: "Subtitles",
                            format = format,
                            localFilePath = destFile.absolutePath,
                            remoteUrl = track.url,
                        )
                    )
                }
            }
        }

        if (savedEntities.isNotEmpty()) {
            database.upsertSubtitles(savedEntities)
        }
    }

    private fun discoverSubtitleAddonBases(): List<Pair<String, String>> {
        val bases = mutableListOf<Pair<String, String>>()
        runCatching {
            val content = core.getAddons().catalog?.content
            val installed = (content as? com.stremio.core.models.LoadableAddonCatalog.Content.Ready)?.value?.items.orEmpty()
            for (addon in installed) {
                if (!addon.installed) continue
                val manifest = addon.manifest
                val hasSubtitlesResource = manifest.resources.any { res ->
                    res.name.equals("subtitles", ignoreCase = true)
                }
                if (hasSubtitlesResource) {
                    val base = addon.transportUrl.substringBeforeLast("/manifest.json").trimEnd('/')
                    if (base.startsWith("http")) {
                        bases.add(manifest.name to base)
                    }
                }
            }
        }
        if (bases.none { it.second.contains("opensubtitles", ignoreCase = true) }) {
            bases.add("OpenSubtitles v3" to "https://opensubtitles-v3.strem.io")
        }
        return bases.distinctBy { it.second }.take(4)
    }

    private fun fetchSubtitlesFromAddon(
        baseUrl: String,
        addonName: String,
        type: String,
        videoId: String,
        videoHash: String?,
        videoSize: Long?,
    ): List<ExternalSubtitle> {
        val encodedId = Uri.encode(videoId)
        val extraSegments = mutableListOf<String>()
        if (!videoHash.isNullOrBlank()) extraSegments.add("videoHash=${Uri.encode(videoHash)}")
        if (videoSize != null && videoSize > 0L) extraSegments.add("videoSize=$videoSize")
        val extraPath = if (extraSegments.isNotEmpty()) "/${extraSegments.joinToString("&")}" else ""
        val endpoint = "$baseUrl/subtitles/$type/$encodedId$extraPath.json"

        return runCatching {
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 8_000
                setRequestProperty("Accept", "application/json")
            }
            try {
                if (conn.responseCode !in 200..299) return emptyList()
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val root = JSONObject(body)
                val subsArr = root.optJSONArray("subtitles") ?: return emptyList()
                buildList {
                    for (i in 0 until subsArr.length()) {
                        val subObj = subsArr.optJSONObject(i) ?: continue
                        val url = subObj.optString("url").takeIf { it.startsWith("http") } ?: continue
                        val lang = subObj.optString("lang", "en")
                        val id = subObj.optString("id", "$i")
                        val label = subObj.optString("name", "").ifBlank { null }
                        add(
                            ExternalSubtitle(
                                id = "$addonName:$id",
                                lang = lang,
                                url = url,
                                label = label,
                                source = addonName,
                                origin = addonName,
                                addonSubtitleId = id,
                                embedded = false,
                            )
                        )
                    }
                }
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(emptyList())
    }

    private fun downloadBinaryAsset(urlStr: String, targetFile: File): Boolean {
        return runCatching {
            targetFile.parentFile?.mkdirs()
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 15_000
                instanceFollowRedirects = true
            }
            try {
                if (conn.responseCode !in 200..299) return false
                val tmpFile = File("${targetFile.absolutePath}.tmp")
                conn.inputStream.use { input ->
                    tmpFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                if (tmpFile.exists() && tmpFile.length() > 0L) {
                    if (targetFile.exists()) targetFile.delete()
                    if (!tmpFile.renameTo(targetFile)) {
                        tmpFile.copyTo(targetFile, overwrite = true)
                        tmpFile.delete()
                    }
                    true
                } else {
                    tmpFile.delete()
                    false
                }
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)
    }

    private fun inferSubtitleFormat(url: String): String {
        val clean = url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            clean.endsWith(".vtt") -> "vtt"
            clean.endsWith(".ass") -> "ass"
            clean.endsWith(".ssa") -> "ssa"
            else -> "srt"
        }
    }

    companion object {
        private const val MAX_SUBS_PER_LANGUAGE = 3
    }
}

