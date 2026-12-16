package com.stremio.mobile.player

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.Subtitle
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.text.ssa.SsaParser
import androidx.media3.extractor.text.subrip.SubripParser
import androidx.media3.extractor.text.webvtt.WebvttParser
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File

@OptIn(UnstableApi::class)
internal object ExternalSubtitleParser {

    sealed class LoadResult {
        data class Parsed(val subtitle: Subtitle) : LoadResult()
        data class UnsupportedFormat(val workingUrl: String) : LoadResult()
        data class FetchFailed(val reason: String?) : LoadResult()
    }

    private data class ReadResult(
        val bytes: ByteArray? = null,
        val error: String? = null,
    )

    private data class TimedCueEntry(
        val startUs: Long,
        val endUs: Long,
        val text: String,
    )

    private class TimedSubtitleTrack(
        private val entries: List<TimedCueEntry>,
    ) : Subtitle {
        private val eventTimes: LongArray = entries
            .flatMap { listOf(it.startUs, it.endUs) }
            .distinct()
            .sorted()
            .toLongArray()

        override fun getNextEventTimeIndex(timeUs: Long): Int {
            val idx = eventTimes.indexOfFirst { it > timeUs }
            return if (idx >= 0) idx else C.INDEX_UNSET
        }

        override fun getEventTimeCount(): Int = eventTimes.size

        override fun getEventTime(index: Int): Long = eventTimes[index]

        override fun getCues(timeUs: Long): List<Cue> {
            return entries
                .filter { timeUs >= it.startUs && timeUs < it.endUs }
                .map { Cue.Builder().setText(it.text).build() }
        }
    }

    private val HTML_TAG_RE = Regex("<[^>]*>")
    private val BRACE_TAG_RE = Regex("\\{[^}]*}")

    fun parseBytes(rawBytes: ByteArray, urlHint: String? = null): Subtitle? {
        val bytes = stripUtf8Bom(rawBytes)
        if (bytes.isEmpty()) return null

        val headerLen = minOf(bytes.size, 512)
        val header = String(bytes, 0, headerLen, Charsets.UTF_8).trimStart()
        val path = urlHint?.substringBefore('?')?.substringBefore('#')?.lowercase().orEmpty()

        val primaryFactory: () -> SubtitleParser = when {
            header.startsWith("WEBVTT", ignoreCase = true) || path.endsWith(".vtt") -> ::WebvttParser
            header.contains("[Script Info]", ignoreCase = true) ||
                header.contains("[Events]", ignoreCase = true) ||
                path.endsWith(".ass") ||
                path.endsWith(".ssa") -> ::SsaParser
            else -> ::SubripParser
        }

        val candidates = listOf(primaryFactory, ::SubripParser, ::WebvttParser, ::SsaParser)
        val tried = mutableSetOf<Class<out SubtitleParser>>()
        for (factory in candidates) {
            val parser = factory()
            if (!tried.add(parser::class.java)) continue
            val parsed = runCatching {
                parser.parseToLegacySubtitle(bytes, 0, bytes.size)
            }.getOrNull()
            if (parsed != null && parsed.eventTimeCount > 0) {
                return parsed
            }
        }
        return parseFallbackSubtitle(bytes, header, path)
    }

    fun loadFromUri(
        context: Context,
        okHttpClient: OkHttpClient,
        url: String,
        fallbackUrl: String? = null,
    ): Subtitle? = (loadResultFromUri(context, okHttpClient, url, fallbackUrl) as? LoadResult.Parsed)?.subtitle

    fun loadResultFromUri(
        context: Context,
        okHttpClient: OkHttpClient,
        url: String,
        fallbackUrl: String? = null,
    ): LoadResult {
        val candidates = buildList {
            if (url.isNotBlank()) add(url)
            if (!fallbackUrl.isNullOrBlank() && fallbackUrl != url) add(fallbackUrl)
        }
        if (candidates.isEmpty()) return LoadResult.FetchFailed("Subtitle URL is empty")
        var firstWorkingUrl: String? = null
        var lastFetchError: String? = null
        for (candidate in candidates) {
            val read = readBytes(context, okHttpClient, candidate)
            val bytes = read.bytes
            if (bytes == null) {
                lastFetchError = read.error ?: lastFetchError
                continue
            }
            if (firstWorkingUrl == null) {
                firstWorkingUrl = candidate
            }
            val parsed = parseBytes(bytes, candidate)
            if (parsed != null) return LoadResult.Parsed(parsed)
        }
        return if (firstWorkingUrl != null) {
            LoadResult.UnsupportedFormat(firstWorkingUrl)
        } else {
            LoadResult.FetchFailed(lastFetchError ?: "Could not fetch subtitle")
        }
    }

    private fun parseFallbackSubtitle(bytes: ByteArray, header: String, path: String): Subtitle? {
        val text = String(bytes, Charsets.UTF_8)
        val isAss = header.contains("[Script Info]", ignoreCase = true) ||
            header.contains("[Events]", ignoreCase = true) ||
            path.endsWith(".ass") ||
            path.endsWith(".ssa")
        val entries = if (isAss) {
            parseAssEntries(text).ifEmpty { parseSrtOrVttEntries(text) }
        } else {
            parseSrtOrVttEntries(text).ifEmpty { parseAssEntries(text) }
        }
        return if (entries.isEmpty()) null else TimedSubtitleTrack(entries)
    }

    private fun parseSrtOrVttEntries(text: String): List<TimedCueEntry> {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').lines()
        val entries = mutableListOf<TimedCueEntry>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.contains("-->")) {
                val parts = line.split("-->", limit = 2)
                val startUs = parseSrtVttTimestampUs(parts[0].trim())
                val endToken = parts[1].trim().split(Regex("\\s+"), limit = 2).firstOrNull().orEmpty()
                val endUs = parseSrtVttTimestampUs(endToken)
                i += 1
                val bodyLines = mutableListOf<String>()
                while (i < lines.size && lines[i].isNotBlank()) {
                    bodyLines.add(lines[i])
                    i += 1
                }
                if (startUs != null && endUs != null && endUs > startUs) {
                    val cleaned = bodyLines
                        .joinToString("\n")
                        .replace(HTML_TAG_RE, "")
                        .replace(BRACE_TAG_RE, "")
                        .trim()
                    if (cleaned.isNotEmpty()) {
                        entries.add(TimedCueEntry(startUs, endUs, cleaned))
                    }
                }
            } else {
                i += 1
            }
        }
        return entries
    }

    private fun parseAssEntries(text: String): List<TimedCueEntry> {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').lines()
        val entries = mutableListOf<TimedCueEntry>()
        var startIdx = 1
        var endIdx = 2
        var textIdx = 9

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.startsWith("Format:", ignoreCase = true)) {
                val columns = line.substringAfter(':').split(',').map { it.trim().lowercase() }
                columns.indexOf("start").takeIf { it >= 0 }?.let { startIdx = it }
                columns.indexOf("end").takeIf { it >= 0 }?.let { endIdx = it }
                columns.indexOf("text").takeIf { it >= 0 }?.let { textIdx = it }
            } else if (line.startsWith("Dialogue:", ignoreCase = true)) {
                val fields = line.substringAfter(':').split(',', limit = textIdx + 1)
                if (fields.size <= maxOf(startIdx, endIdx, textIdx)) continue
                val startUs = parseAssTimestampUs(fields[startIdx].trim())
                val endUs = parseAssTimestampUs(fields[endIdx].trim())
                if (startUs != null && endUs != null && endUs > startUs) {
                    val cleaned = fields[textIdx]
                        .replace(BRACE_TAG_RE, "")
                        .replace("\\N", "\n")
                        .replace("\\n", "\n")
                        .replace("\\h", " ")
                        .trim()
                    if (cleaned.isNotEmpty()) {
                        entries.add(TimedCueEntry(startUs, endUs, cleaned))
                    }
                }
            }
        }
        return entries
    }

    private fun parseSrtVttTimestampUs(raw: String): Long? {
        val normalized = raw.replace(',', '.').trim()
        val segments = normalized.split(':')
        if (segments.size !in 2..3) return null
        val hours = if (segments.size == 3) segments[0].toLongOrNull() ?: return null else 0L
        val minutes = segments[segments.size - 2].toLongOrNull() ?: return null
        val secParts = segments.last().split('.', limit = 2)
        val seconds = secParts[0].toLongOrNull() ?: return null
        val millisStr = secParts.getOrNull(1).orEmpty().take(3).padEnd(3, '0')
        val millis = millisStr.toLongOrNull() ?: return null
        return ((hours * 3600L + minutes * 60L + seconds) * 1_000L + millis) * 1_000L
    }

    private fun parseAssTimestampUs(raw: String): Long? {
        val segments = raw.trim().split(':')
        if (segments.size != 3) return null
        val hours = segments[0].toLongOrNull() ?: return null
        val minutes = segments[1].toLongOrNull() ?: return null
        val secParts = segments[2].split('.', limit = 2)
        val seconds = secParts[0].toLongOrNull() ?: return null
        val centisStr = secParts.getOrNull(1).orEmpty().take(2).padEnd(2, '0')
        val centis = centisStr.toLongOrNull() ?: return null
        return ((hours * 3600L + minutes * 60L + seconds) * 100L + centis) * 10_000L
    }

    private fun readBytes(context: Context, okHttpClient: OkHttpClient, rawUrl: String): ReadResult {
        val uri = Uri.parse(rawUrl)
        val scheme = uri.scheme?.lowercase()
        return when (scheme) {
            "file" -> {
                val path = uri.path ?: return ReadResult(error = "Missing file path")
                val file = File(path)
                if (!file.isFile) {
                    ReadResult(error = "Subtitle file not found")
                } else {
                    runCatching { ReadResult(bytes = file.readBytes()) }
                        .getOrElse { ReadResult(error = it.message ?: "Failed to read file") }
                }
            }
            "content" -> runCatching {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                if (bytes != null) ReadResult(bytes = bytes) else ReadResult(error = "Could not open subtitle URI")
            }.getOrElse { ReadResult(error = it.message ?: "Failed to open subtitle URI") }
            "http", "https" -> runCatching {
                val request = Request.Builder().url(rawUrl).get().build()
                okHttpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@use ReadResult(error = "HTTP ${response.code}")
                    }
                    val bytes = response.body?.bytes()
                    if (bytes != null) ReadResult(bytes = bytes) else ReadResult(error = "Empty response")
                }
            }.getOrElse { ReadResult(error = it.message ?: "Network error") }
            else -> ReadResult(error = "Unsupported subtitle scheme")
        }
    }

    private fun stripUtf8Bom(bytes: ByteArray): ByteArray {
        return if (
            bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            bytes.copyOfRange(3, bytes.size)
        } else {
            bytes
        }
    }
}
