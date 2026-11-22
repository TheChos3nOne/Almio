package com.stremio.mobile.download

import com.stremio.mobile.data.model.DownloadItemEntity
import com.stremio.mobile.data.model.formatBytesHuman
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

class HttpDownloadEngine(
    private val storageVolumeManager: StorageVolumeManager,
    private val database: OfflineDatabase,
) {
    suspend fun download(
        item: DownloadItemEntity,
        connectTimeoutMs: Int = 25_000,
        readTimeoutMs: Int = 45_000,
        alwaysSendRange: Boolean = false,
        onLinkExpired: (suspend (DownloadItemEntity) -> String?)? = null,
        onProgressNotification: () -> Unit,
    ) = withContext(Dispatchers.IO) {
        var currentUrl = item.streamUrl ?: throw IllegalArgumentException("Missing stream URL for ${item.videoId}")
        var targetFile = File(item.localVideoPath)
        targetFile.parentFile?.mkdirs()
        var partFile = storageVolumeManager.partFileFor(targetFile.absolutePath)

        var existingBytes = if (partFile.exists()) partFile.length() else 0L
        var connection = openConnection(
            urlStr = currentUrl,
            existingBytes = existingBytes,
            alwaysSendRange = alwaysSendRange,
            headers = item.requestHeaders,
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
        )

        var responseCode = connection.responseCode
        if ((responseCode == HttpURLConnection.HTTP_FORBIDDEN || responseCode == HttpURLConnection.HTTP_GONE) && onLinkExpired != null) {
            connection.disconnect()
            Timber.w("Download link expired (%d) for %s; attempting refresh", responseCode, item.videoId)
            val refreshedUrl = runCatching { onLinkExpired(item) }.getOrNull()
            if (!refreshedUrl.isNullOrBlank()) {
                currentUrl = refreshedUrl
                database.updateStreamSourceUrl(item.videoId, refreshedUrl)
                existingBytes = if (partFile.exists()) partFile.length() else 0L
                connection = openConnection(
                    urlStr = currentUrl,
                    existingBytes = existingBytes,
                    alwaysSendRange = alwaysSendRange,
                    headers = item.requestHeaders,
                    connectTimeoutMs = connectTimeoutMs,
                    readTimeoutMs = readTimeoutMs,
                )
                responseCode = connection.responseCode
            }
        }

        try {
            if (responseCode == 416 && existingBytes > 0L) {
                // Range not satisfiable: either file is already complete or server changed content length.
                connection.disconnect()
                if (item.totalBytes >= DownloadItemEntity.MIN_VALID_VIDEO_BYTES && existingBytes >= item.totalBytes) {
                    finalizePartFile(partFile, targetFile)
                    database.markDownloadCompleted(
                        videoId = item.videoId,
                        localVideoPath = targetFile.absolutePath,
                        totalBytes = existingBytes,
                    )
                    onProgressNotification()
                    return@withContext
                }
                // Restart from byte 0
                existingBytes = 0L
                partFile.delete()
                connection = openConnection(
                    urlStr = currentUrl,
                    existingBytes = 0L,
                    alwaysSendRange = alwaysSendRange,
                    headers = item.requestHeaders,
                    connectTimeoutMs = connectTimeoutMs,
                    readTimeoutMs = readTimeoutMs,
                )
                responseCode = connection.responseCode
            }

            if (responseCode !in 200..299) {
                val errBody = runCatching {
                    connection.errorStream?.bufferedReader()?.use { it.readText().take(240) }
                }.getOrNull()
                throw IllegalStateException("HTTP $responseCode${if (!errBody.isNullOrBlank()) ": $errBody" else ""}")
            }

            val contentType = connection.contentType
            val normalizedMime = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            if (normalizedMime.startsWith("text/") ||
                normalizedMime == "application/json" ||
                normalizedMime == "application/javascript" ||
                normalizedMime == "application/vnd.apple.mpegurl" ||
                normalizedMime == "audio/mpegurl" ||
                normalizedMime == "application/x-mpegurl"
            ) {
                partFile.delete()
                throw IllegalStateException("Stream returned non-video content ($normalizedMime)")
            }

            val isPartial = responseCode == HttpURLConnection.HTTP_PARTIAL
            if (!isPartial && existingBytes > 0L) {
                // Server ignored Range header and sent full content from 0
                existingBytes = 0L
            }

            // Detect container extension from Content-Disposition or Content-Type if needed
            val disposition = connection.getHeaderField("Content-Disposition")
            val resolvedExt = resolveExtension(disposition, contentType, currentUrl, item.filenameHint)
            val expectedTargetFile = storageVolumeManager.videoFile(item.metaId, item.videoId, resolvedExt)
            if (expectedTargetFile.absolutePath != targetFile.absolutePath) {
                val newPartFile = storageVolumeManager.partFileFor(expectedTargetFile.absolutePath)
                if (partFile.exists() && partFile != newPartFile) {
                    partFile.renameTo(newPartFile)
                }
                targetFile = expectedTargetFile
                partFile = newPartFile
            }

            val contentLengthHeader = connection.contentLengthLong
            val contentRangeTotal = parseContentRangeTotal(connection.getHeaderField("Content-Range"))
            val totalBytes = when {
                contentRangeTotal > 0L -> contentRangeTotal
                isPartial && contentLengthHeader > 0L -> existingBytes + contentLengthHeader
                !isPartial && contentLengthHeader > 0L -> contentLengthHeader
                else -> item.totalBytes
            }

            val requiredRemaining = if (totalBytes > existingBytes) totalBytes - existingBytes else 0L
            if (!storageVolumeManager.hasEnoughSpaceFor(requiredRemaining)) {
                throw IllegalStateException("Not enough free storage space to complete download.")
            }

            database.updateDownloadProgress(
                videoId = item.videoId,
                downloadedBytes = existingBytes,
                totalBytes = totalBytes,
                speedBps = 0L,
                etaSeconds = -1L,
                localVideoPath = targetFile.absolutePath,
            )
            onProgressNotification()

            RandomAccessFile(partFile, "rw").use { raf ->
                if (existingBytes > 0L) {
                    raf.seek(existingBytes)
                } else {
                    raf.setLength(0L)
                }

                connection.inputStream.use { input ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    var downloaded = existingBytes
                    var lastReportTimeMs = System.currentTimeMillis()
                    var bytesAtLastReport = downloaded
                    var smoothedSpeedBps = 0L

                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        raf.write(buffer, 0, read)
                        downloaded += read

                        val now = System.currentTimeMillis()
                        val elapsedMs = now - lastReportTimeMs
                        if (elapsedMs >= PROGRESS_UPDATE_INTERVAL_MS) {
                            val deltaBytes = downloaded - bytesAtLastReport
                            val instantSpeedBps = if (elapsedMs > 0) (deltaBytes * 1000L) / elapsedMs else 0L
                            smoothedSpeedBps = if (smoothedSpeedBps == 0L) {
                                instantSpeedBps
                            } else {
                                ((smoothedSpeedBps * 6L) + (instantSpeedBps * 4L)) / 10L
                            }
                            val remainingBytes = (totalBytes - downloaded).coerceAtLeast(0L)
                            val etaSeconds = if (smoothedSpeedBps > 0L && totalBytes > 0L) {
                                remainingBytes / smoothedSpeedBps
                            } else {
                                -1L
                            }

                            database.updateDownloadProgress(
                                videoId = item.videoId,
                                downloadedBytes = downloaded,
                                totalBytes = totalBytes,
                                speedBps = smoothedSpeedBps,
                                etaSeconds = etaSeconds,
                                localVideoPath = targetFile.absolutePath,
                            )
                            onProgressNotification()
                            lastReportTimeMs = now
                            bytesAtLastReport = downloaded
                        }
                    }

                    coroutineContext.ensureActive()
                    val finalSize = downloaded.coerceAtLeast(partFile.length())
                    if (totalBytes > 0L && finalSize < totalBytes) {
                        throw IllegalStateException("Stream closed prematurely ($finalSize / $totalBytes bytes)")
                    }
                    if (finalSize < DownloadItemEntity.MIN_VALID_VIDEO_BYTES) {
                        partFile.delete()
                        throw IllegalStateException(
                            "Downloaded response is too small (${formatBytesHuman(finalSize)}) to be a playable video"
                        )
                    }
                }
            }

            finalizePartFile(partFile, targetFile)
            val completedBytes = targetFile.length().coerceAtLeast(totalBytes)
            database.markDownloadCompleted(
                videoId = item.videoId,
                localVideoPath = targetFile.absolutePath,
                totalBytes = completedBytes,
            )
            onProgressNotification()
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            connection.disconnect()
        }
    }

    private fun parseContentRangeTotal(contentRange: String?): Long {
        if (contentRange.isNullOrBlank()) return 0L
        val slashAfter = contentRange.substringAfterLast('/', "").trim()
        if (slashAfter.isEmpty() || slashAfter == "*") return 0L
        return slashAfter.toLongOrNull() ?: 0L
    }

    private fun openConnection(
        urlStr: String,
        existingBytes: Long,
        alwaysSendRange: Boolean,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): HttpURLConnection {
        var currentUrl = urlStr
        var redirects = 0
        while (redirects < MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", headers["User-Agent"] ?: DEFAULT_USER_AGENT)
                headers.forEach { (k, v) ->
                    if (!k.equals("Range", ignoreCase = true)) {
                        setRequestProperty(k, v)
                    }
                }
                if (existingBytes > 0L || alwaysSendRange) {
                    setRequestProperty("Range", "bytes=$existingBytes-")
                }
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IllegalStateException("Redirect $code without Location header")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
                redirects++
                continue
            }
            return conn
        }
        throw IllegalStateException("Too many redirects ($MAX_REDIRECTS)")
    }

    private fun finalizePartFile(partFile: File, targetFile: File) {
        if (!partFile.exists()) return
        if (targetFile.exists()) {
            targetFile.delete()
        }
        val renamed = partFile.renameTo(targetFile)
        if (!renamed) {
            partFile.copyTo(targetFile, overwrite = true)
            partFile.delete()
        }
    }

    private fun resolveExtension(
        contentDisposition: String?,
        contentType: String?,
        url: String,
        filenameHint: String?,
    ): String {
        val dispFilename = contentDisposition?.let { disp ->
            Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)\"?", RegexOption.IGNORE_CASE)
                .find(disp)
                ?.groupValues
                ?.getOrNull(1)
        }
        val candidates = listOfNotNull(dispFilename, filenameHint, url)
        for (candidate in candidates) {
            val clean = candidate.substringBefore('?').substringBefore('#').lowercase()
            when {
                clean.endsWith(".mkv") -> return "mkv"
                clean.endsWith(".mp4") || clean.endsWith(".m4v") -> return "mp4"
                clean.endsWith(".webm") -> return "webm"
                clean.endsWith(".avi") -> return "avi"
                clean.endsWith(".mov") -> return "mov"
                clean.endsWith(".ts") -> return "ts"
            }
        }
        val mime = contentType?.substringBefore(';')?.trim()?.lowercase()
        return when (mime) {
            "video/x-matroska" -> "mkv"
            "video/webm" -> "webm"
            "video/x-msvideo" -> "avi"
            "video/mp2t" -> "ts"
            else -> "mp4"
        }
    }

    companion object {
        private const val BUFFER_SIZE = 128 * 1024 // 128 KB
        private const val PROGRESS_UPDATE_INTERVAL_MS = 600L
        private const val MAX_REDIRECTS = 8
        private const val DEFAULT_USER_AGENT = "androidx.media3.exoplayer/1.5.1 (Linux; Android 14) ExoPlayerLib/2.19.1"
    }
}

