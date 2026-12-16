package com.stremio.mobile.download

import com.stremio.mobile.core.StremioCore
import java.net.URLEncoder
import com.stremio.mobile.data.model.DownloadItemEntity
import com.stremio.mobile.server.StreamingServerController
import com.stremio.mobile.server.StreamingServerState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class TorrentDownloadEngine(
    private val serverController: StreamingServerController,
    private val httpDownloadEngine: HttpDownloadEngine,
) {
    suspend fun download(
        item: DownloadItemEntity,
        onProgressNotification: () -> Unit,
    ) = withContext(Dispatchers.IO) {
        val infoHash = item.infoHash?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Missing BitTorrent infoHash for ${item.videoId}")

        // Ensure the bundled local BitTorrent streaming server is running and reachable
        serverController.start()
        val readyState = serverController.state.value as? StreamingServerState.Ready
            ?: throw IllegalStateException("Local BitTorrent engine is not ready to download torrent streams.")

        val baseUrl = readyState.baseUrl.trimEnd('/')
        val fileIdx = item.fileIndex ?: StremioCore.STREAMING_SERVER_AUTO_FILE_INDEX

        val downloadUrl = buildSelectiveTorrentDownloadUrl(
            baseUrl = baseUrl,
            infoHash = infoHash,
            fileIndex = fileIdx,
            trackers = item.trackers,
            fileMustInclude = item.fileMustInclude,
        )

        val enrichedHeaders = item.requestHeaders.toMutableMap().apply {
            put("enginefs-prio", "1")
        }

        val itemWithLocalStreamUrl = item.copy(
            streamUrl = downloadUrl,
            requestHeaders = enrichedHeaders,
        )

        httpDownloadEngine.download(
            item = itemWithLocalStreamUrl,
            connectTimeoutMs = TORRENT_CONNECT_TIMEOUT_MS,
            readTimeoutMs = TORRENT_READ_TIMEOUT_MS,
            alwaysSendRange = true,
            onLinkExpired = null,
            onProgressNotification = onProgressNotification,
        )
    }

    companion object {
        private const val TORRENT_CONNECT_TIMEOUT_MS = 60_000
        private const val TORRENT_READ_TIMEOUT_MS = 120_000

        fun buildSelectiveTorrentDownloadUrl(
            baseUrl: String,
            infoHash: String,
            fileIndex: Int,
            trackers: List<String>,
            fileMustInclude: List<String>,
        ): String {
            val queryParts = mutableListOf("download=1")
            StremioCore.normalizeTrackerUrls(trackers).forEach { tracker ->
                queryParts.add("tr=${URLEncoder.encode(tracker, "UTF-8").replace("+", "%20")}")
            }
            fileMustInclude.filter { it.isNotBlank() }.forEach { filter ->
                queryParts.add("f=${URLEncoder.encode(filter, "UTF-8").replace("+", "%20")}")
            }
            val base = "${baseUrl.trimEnd('/')}/${infoHash.lowercase()}/$fileIndex"
            return "$base?${queryParts.joinToString("&")}"
        }
    }
}

