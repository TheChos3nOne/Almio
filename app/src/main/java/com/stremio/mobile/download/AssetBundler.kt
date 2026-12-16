package com.stremio.mobile.download

import android.net.Uri
import com.stremio.mobile.core.StremioCore
import com.stremio.mobile.data.model.DownloadItemEntity
import com.stremio.mobile.data.model.OfflineMediaMetaEntity
import com.stremio.mobile.data.model.OfflineSubtitleEntity
import com.stremio.mobile.player.ExternalSubtitle
import com.stremio.mobile.player.LanguageCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

class AssetBundler(
    private val storageVolumeManager: StorageVolumeManager,
    private val database: OfflineDatabase,
    private val core: StremioCore,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()

    fun startBundling(
        meta: OfflineMediaMetaEntity,
        item: DownloadItemEntity,
        streamSubtitles: List<ExternalSubtitle> = emptyList(),
        videoHash: String? = null,
        videoSize: Long? = null,
    ) {
        val prev = activeJobs.remove(item.videoId)
        prev?.cancel()
        val job = scope.launch {
            try {
                prev?.let { runCatching { it.join() } }
                bundleAssetsForDownload(
                    meta = meta,
                    item = item,
                    streamSubtitles = streamSubtitles,
                    videoHash = videoHash,
                    videoSize = videoSize,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.w(t, "Asset bundling failed for %s", item.videoId)
            }
        }
        activeJobs[item.videoId] = job
        job.invokeOnCompletion {
            activeJobs.remove(item.videoId, job)
        }
    }

    suspend fun cancelAndJoin(videoId: String) {
        val job = activeJobs[videoId] ?: return
        job.cancel()
        runCatching { job.join() }
        activeJobs.remove(videoId, job)
    }

    suspend fun cancelAndJoinAll() {
        val jobs = activeJobs.entries.toList()
        jobs.forEach { (_, job) -> job.cancel() }
        jobs.forEach { (id, job) ->
            runCatching { job.join() }
            activeJobs.remove(id, job)
        }
    }

    suspend fun bundleAssetsForDownload(
        meta: OfflineMediaMetaEntity,
        item: DownloadItemEntity,
        streamSubtitles: List<ExternalSubtitle> = emptyList(),
        videoHash: String? = null,
        videoSize: Long? = null,
    ) = withContext(Dispatchers.IO) {
        coroutineContext.ensureActive()
        if (database.getDownloadItem(item.videoId) == null) return@withContext

        // 1. Cache Poster & Backdrop images locally
        var localPoster = meta.localPosterPath?.takeIf { File(it).exists() }
        if (localPoster == null && !meta.remotePosterUrl.isNullOrBlank()) {
            val posterTarget = storageVolumeManager.posterFile(meta.metaId)
            if (downloadBinaryAsset(meta.remotePosterUrl, posterTarget)) {
                localPoster = posterTarget.absolutePath
            }
        }

        coroutineContext.ensureActive()
        var localBackdrop = meta.localBackdropPath?.takeIf { File(it).exists() }
        if (localBackdrop == null && !meta.remoteBackdropUrl.isNullOrBlank()) {
            val backdropTarget = storageVolumeManager.backdropFile(meta.metaId)
            if (downloadBinaryAsset(meta.remoteBackdropUrl, backdropTarget)) {
                localBackdrop = backdropTarget.absolutePath
            }
        }

        coroutineContext.ensureActive()
        if ((localPoster != null || localBackdrop != null) && database.getDownloadItem(item.videoId) != null) {
            database.updateMediaMetaArtwork(
                metaId = meta.metaId,
                localPosterPath = localPoster,
                localBackdropPath = localBackdrop,
            )
        }

        // 2. Cache Episode Thumbnail if available
        if (!item.remoteThumbUrl.isNullOrBlank()) {
            val thumbTarget = storageVolumeManager.thumbFile(item.metaId, item.videoId)
            if (downloadBinaryAsset(item.remoteThumbUrl, thumbTarget) && database.getDownloadItem(item.videoId) != null) {
                database.updateVideoThumbPath(item.videoId, thumbTarget.absolutePath)
            }
        }

        coroutineContext.ensureActive()
        // 3. Fetch & Bundle Subtitles for Offline Playback
        runCatching {
            bundleSubtitlesForVideo(
                item = item,
                streamSubtitles = streamSubtitles,
                videoHash = videoHash,
                videoSize = videoSize,
            )
        }.onFailure { error ->
            if (error is CancellationException) throw error
            Timber.w(error, "Subtitle bundling encountered non-fatal error for %s", item.videoId)
        }
    }

    private suspend fun bundleSubtitlesForVideo(
        item: DownloadItemEntity,
        streamSubtitles: List<ExternalSubtitle>,
        videoHash: String?,
        videoSize: Long?,
    ) {
        coroutineContext.ensureActive()
        val preferredLang = runCatching { core.getSubtitleSettings().language }.getOrNull()
        val candidateTracks = mutableListOf<ExternalSubtitle>()
        candidateTracks.addAll(streamSubtitles)

        // Discover subtitle addon endpoints from user's installed addons + OpenSubtitles v3 fallback
        val subtitleAddonBases = discoverSubtitleAddonBases()
        for ((addonName, baseUrl) in subtitleAddonBases) {
            coroutineContext.ensureActive()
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
            .groupBy { LanguageCatalog.toCode(it.lang) ?: it.lang.lowercase(Locale.ROOT).take(3) }

        val prioritizedLangs = buildList {
            preferredLang?.let { LanguageCatalog.toCode(it) ?: it.lowercase(Locale.ROOT) }?.let { add(it) }
            add(LanguageCatalog.DEFAULT_SUBTITLES_LANGUAGE)
            groupedByLang.keys.take(6).forEach { key ->
                add(LanguageCatalog.toCode(key) ?: key.lowercase(Locale.ROOT))
            }
        }.distinct()

        val seenUrls = mutableSetOf<String>()
        val savedEntities = mutableListOf<OfflineSubtitleEntity>()
        for (langKey in prioritizedLangs) {
            coroutineContext.ensureActive()
            val matchingTracks = groupedByLang.entries
                .filter { (k, _) -> k.equals(langKey, ignoreCase = true) || LanguageCatalog.matches(k, langKey) }
                .flatMap { it.value }
                .distinctBy { it.url }
                .filter { it.url !in seenUrls }
                .take(MAX_SUBS_PER_LANGUAGE)

            matchingTracks.forEachIndexed { index, track ->
                coroutineContext.ensureActive()
                if (database.getDownloadItem(item.videoId) == null) return
                seenUrls.add(track.url)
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
                        ?.takeIf { it.isNotBlank() } ?: track.lang.uppercase(Locale.ROOT)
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

        if (savedEntities.isNotEmpty() && database.getDownloadItem(item.videoId) != null) {
            database.upsertSubtitles(savedEntities)
        }
    }

    private fun discoverSubtitleAddonBases(): List<Pair<String, String>> {
        val bases = mutableListOf<Pair<String, String>>()
        // Primary: read persisted profile addons JSON (always contains user's installed addons)
        runCatching {
            val profileJson = core.getPersistedProfileJson() ?: return@runCatching
            val addonsArr = JSONObject(profileJson).optJSONArray("addons") ?: return@runCatching
            for (i in 0 until addonsArr.length()) {
                val addonObj = addonsArr.optJSONObject(i) ?: continue
                val transportUrl = addonObj.optString("transportUrl")
                val manifest = addonObj.optJSONObject("manifest") ?: continue
                val resourcesArr = manifest.optJSONArray("resources") ?: continue
                var hasSubtitles = false
                for (r in 0 until resourcesArr.length()) {
                    val entry = resourcesArr.opt(r)
                    val resName = when (entry) {
                        is String -> entry
                        is JSONObject -> entry.optString("name")
                        else -> ""
                    }
                    if (resName.equals("subtitles", ignoreCase = true)) {
                        hasSubtitles = true
                        break
                    }
                }
                if (hasSubtitles) {
                    val base = transportUrl.substringBeforeLast("/manifest.json").trimEnd('/')
                    if (base.startsWith("http://", ignoreCase = true) || base.startsWith("https://", ignoreCase = true)) {
                        val name = manifest.optString("name").ifBlank { "Subtitles" }
                        bases.add(name to base)
                    }
                }
            }
        }

        // Secondary fallback: inspect Field.ADDONS only if it is currently showing installed addons
        if (bases.isEmpty()) {
            runCatching {
                val addonsState = core.getAddons()
                val req = addonsState.selected?.request
                if (req?.base.isNullOrEmpty() && req?.path?.type.isNullOrEmpty()) {
                    val content = addonsState.catalog?.content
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
            }
        }

        if (bases.none { it.second.contains("opensubtitles", ignoreCase = true) }) {
            bases.add("OpenSubtitles v3" to "https://opensubtitles-v3.strem.io")
        }
        return bases.distinctBy { it.second }.take(4)
    }

    private suspend fun fetchSubtitlesFromAddon(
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

        val activeConn = AtomicReference<HttpURLConnection?>()
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                val conn = activeConn.getAndSet(null)
                if (conn != null) {
                    Thread({ runCatching { conn.disconnect() } }, "SubFetchCancel").start()
                }
            }
        }

        return try {
            coroutineContext.ensureActive()
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 8_000
                setRequestProperty("Accept", "application/json")
            }
            activeConn.set(conn)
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
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyList()
        } finally {
            cancelHandle?.dispose()
            runCatching { activeConn.getAndSet(null)?.disconnect() }
        }
    }

    private suspend fun downloadBinaryAsset(urlStr: String, targetFile: File): Boolean {
        val activeConn = AtomicReference<HttpURLConnection?>()
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                val conn = activeConn.getAndSet(null)
                if (conn != null) {
                    Thread({ runCatching { conn.disconnect() } }, "AssetDownloadCancel").start()
                }
            }
        }
        var tmpFile: File? = null
        return try {
            coroutineContext.ensureActive()
            targetFile.parentFile?.mkdirs()
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 15_000
                instanceFollowRedirects = true
            }
            activeConn.set(conn)
            if (conn.responseCode !in 200..299) return false
            val tmp = File(targetFile.parentFile, "${targetFile.name}.${UUID.randomUUID()}.tmp")
            tmpFile = tmp
            conn.inputStream.use { input ->
                tmp.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            coroutineContext.ensureActive()
            if (tmp.exists() && tmp.length() > 0L) {
                if (targetFile.exists()) targetFile.delete()
                if (!tmp.renameTo(targetFile)) {
                    tmp.copyTo(targetFile, overwrite = true)
                    tmp.delete()
                }
                true
            } else {
                tmp.delete()
                false
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: IOException) {
            coroutineContext.ensureActive()
            false
        } catch (_: Exception) {
            false
        } finally {
            cancelHandle?.dispose()
            runCatching {
                if (tmpFile?.exists() == true) {
                    tmpFile.delete()
                }
            }
            runCatching { activeConn.getAndSet(null)?.disconnect() }
        }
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

