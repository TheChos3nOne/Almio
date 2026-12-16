package com.stremio.mobile.download

import com.stremio.mobile.data.model.DownloadItemEntity
import com.stremio.mobile.data.model.formatBytesHuman
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

class HttpDownloadEngine(
    private val storageVolumeManager: StorageVolumeManager,
    private val database: OfflineDatabase,
) {
    private data class ContentRange(
        val start: Long,
        val end: Long,
        val total: Long?,
    )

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

        val activeConnRef = AtomicReference<HttpURLConnection?>()
        val activeInputRef = AtomicReference<InputStream?>()
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                val stream = activeInputRef.getAndSet(null)
                val conn = activeConnRef.getAndSet(null)
                if (stream != null || conn != null) {
                    Thread({
                        runCatching { stream?.close() }
                        runCatching { conn?.disconnect() }
                    }, "HttpDownloadCancel").start()
                }
            }
        }

        try {
            var existingBytes = if (partFile.exists()) partFile.length() else 0L
            var connection = openConnection(
                urlStr = currentUrl,
                existingBytes = existingBytes,
                alwaysSendRange = alwaysSendRange,
                headers = item.requestHeaders,
                connectTimeoutMs = connectTimeoutMs,
                readTimeoutMs = readTimeoutMs,
                activeConnRef = activeConnRef,
            )

            var responseCode = try {
                connection.responseCode
            } catch (ioe: IOException) {
                coroutineContext.ensureActive()
                throw ioe
            }

            if ((responseCode == HttpURLConnection.HTTP_FORBIDDEN || responseCode == HttpURLConnection.HTTP_GONE) && onLinkExpired != null) {
                activeConnRef.set(null)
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
                        activeConnRef = activeConnRef,
                    )
                    responseCode = try {
                        connection.responseCode
                    } catch (ioe: IOException) {
                        coroutineContext.ensureActive()
                        throw ioe
                    }
                }
            }

            if (responseCode == 416 && existingBytes > 0L) {
                // Range not satisfiable: either file is already complete or server changed content length.
                val serverTotalOn416 = parseContentRangeTotal416(connection.getHeaderField("Content-Range"))
                activeConnRef.set(null)
                connection.disconnect()
                if (serverTotalOn416 >= DownloadItemEntity.MIN_VALID_VIDEO_BYTES &&
                    existingBytes == serverTotalOn416
                ) {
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
                    activeConnRef = activeConnRef,
                )
                responseCode = try {
                    connection.responseCode
                } catch (ioe: IOException) {
                    coroutineContext.ensureActive()
                    throw ioe
                }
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
            val contentRange = if (isPartial) parseContentRange(connection.getHeaderField("Content-Range")) else null
            if (isPartial) {
                if (existingBytes > 0L) {
                    if (contentRange == null) {
                        throw IllegalStateException("HTTP 206 missing valid Content-Range header")
                    }
                    when {
                        contentRange.start == 0L -> existingBytes = 0L
                        contentRange.start != existingBytes -> {
                            throw IllegalStateException(
                                "HTTP 206 Content-Range start ${contentRange.start} != requested $existingBytes"
                            )
                        }
                    }
                } else if (contentRange != null && contentRange.start != 0L) {
                    throw IllegalStateException(
                        "HTTP 206 unexpected Content-Range start ${contentRange.start} for offset 0"
                    )
                }
            } else if (existingBytes > 0L) {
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
                    moveFileWithFallback(partFile, newPartFile)
                }
                targetFile = expectedTargetFile
                partFile = newPartFile
            }

            val contentLengthHeader = connection.contentLengthLong
            val authoritativeTotalBytes: Long? = when {
                contentRange?.total != null && contentRange.total > 0L -> contentRange.total
                isPartial && contentLengthHeader > 0L -> existingBytes + contentLengthHeader
                !isPartial && contentLengthHeader > 0L -> contentLengthHeader
                else -> null
            }
            val displayTotalBytes = authoritativeTotalBytes ?: item.totalBytes

            val sizeEstimate = authoritativeTotalBytes ?: item.totalBytes
            val requiredRemaining = if (sizeEstimate > existingBytes) sizeEstimate - existingBytes else 0L
            if (!storageVolumeManager.hasEnoughSpaceFor(requiredRemaining)) {
                throw IllegalStateException("Not enough free storage space to complete download.")
            }

            database.updateDownloadProgress(
                videoId = item.videoId,
                downloadedBytes = existingBytes,
                totalBytes = displayTotalBytes,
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

                val stream = try {
                    connection.inputStream
                } catch (ioe: IOException) {
                    coroutineContext.ensureActive()
                    throw ioe
                }
                activeInputRef.set(stream)
                stream.use { input ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    var downloaded = existingBytes
                    var lastReportTimeMs = System.currentTimeMillis()
                    var bytesAtLastReport = downloaded
                    var smoothedSpeedBps = 0L

                    while (true) {
                        coroutineContext.ensureActive()
                        val read = try {
                            input.read(buffer)
                        } catch (ioe: IOException) {
                            coroutineContext.ensureActive()
                            throw ioe
                        }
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
                            val remainingBytes = (displayTotalBytes - downloaded).coerceAtLeast(0L)
                            val etaSeconds = if (smoothedSpeedBps > 0L && displayTotalBytes > 0L) {
                                remainingBytes / smoothedSpeedBps
                            } else {
                                -1L
                            }

                            database.updateDownloadProgress(
                                videoId = item.videoId,
                                downloadedBytes = downloaded,
                                totalBytes = displayTotalBytes,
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
                    if (authoritativeTotalBytes != null && finalSize < authoritativeTotalBytes) {
                        throw IllegalStateException("Stream closed prematurely ($finalSize / $authoritativeTotalBytes bytes)")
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
            val completedBytes = targetFile.length()
            database.markDownloadCompleted(
                videoId = item.videoId,
                localVideoPath = targetFile.absolutePath,
                totalBytes = completedBytes,
            )
            onProgressNotification()
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            cancelHandle?.dispose()
            activeInputRef.set(null)
            runCatching { activeConnRef.getAndSet(null)?.disconnect() }
        }
    }

    private fun parseContentRange(contentRange: String?): ContentRange? {
        if (contentRange.isNullOrBlank()) return null
        val match = CONTENT_RANGE_REGEX.find(contentRange.trim()) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val total = match.groupValues[3].let { if (it == "*") null else it.toLongOrNull() }
        return ContentRange(start = start, end = end, total = total)
    }

    private fun parseContentRangeTotal416(contentRange: String?): Long {
        if (contentRange.isNullOrBlank()) return 0L
        val match = CONTENT_RANGE_416_REGEX.find(contentRange.trim())
        if (match != null) {
            return match.groupValues[1].toLongOrNull() ?: 0L
        }
        return parseContentRange(contentRange)?.total ?: 0L
    }

    private suspend fun openConnection(
        urlStr: String,
        existingBytes: Long,
        alwaysSendRange: Boolean,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        activeConnRef: AtomicReference<HttpURLConnection?>,
    ): HttpURLConnection {
        var currentUrl = urlStr
        var redirects = 0
        while (redirects < MAX_REDIRECTS) {
            coroutineContext.ensureActive()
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
            activeConnRef.set(conn)
            val code = try {
                conn.responseCode
            } catch (ioe: IOException) {
                coroutineContext.ensureActive()
                throw ioe
            }
            if (code in listOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                activeConnRef.compareAndSet(conn, null)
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

    private fun moveFileWithFallback(source: File, target: File) {
        if (!source.exists()) {
            throw IllegalStateException("Missing source file ${source.absolutePath}")
        }
        val expectedLength = source.length()
        target.parentFile?.mkdirs()
        if (target.exists() && !target.delete()) {
            throw IOException("Could not remove existing file ${target.absolutePath}")
        }
        if (source.renameTo(target)) return
        source.copyTo(target, overwrite = true)
        if (!target.exists() || target.length() != expectedLength) {
            throw IOException("Failed to copy ${source.absolutePath} to ${target.absolutePath}")
        }
        if (!source.delete()) {
            Timber.w("Copied file to %s but failed to delete %s", target.absolutePath, source.absolutePath)
        }
    }

    private fun finalizePartFile(partFile: File, targetFile: File) {
        moveFileWithFallback(partFile, targetFile)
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
        private val CONTENT_RANGE_REGEX = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)
        private val CONTENT_RANGE_416_REGEX = Regex("""bytes\s+\*/(\d+)""", RegexOption.IGNORE_CASE)
    }
}

