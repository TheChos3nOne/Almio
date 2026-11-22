package com.stremio.mobile.download

import android.content.Context
import android.os.StatFs
import com.stremio.mobile.data.model.StorageStats
import timber.log.Timber
import java.io.File

class StorageVolumeManager(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("stremio_offline_storage", Context.MODE_PRIVATE)

    fun getAvailableVolumeRoots(): List<Pair<Int, File>> {
        val dirs = runCatching {
            appContext.getExternalFilesDirs("offline_library")
                .filterNotNull()
        }.getOrDefault(emptyList())

        if (dirs.isEmpty()) {
            val fallback = File(appContext.filesDir, "offline_library").apply { mkdirs() }
            return listOf(0 to fallback)
        }
        return dirs.mapIndexed { index, dir ->
            dir.mkdirs()
            index to dir
        }
    }

    fun getSelectedVolumeIndex(): Int {
        return prefs.getInt(KEY_VOLUME_INDEX, 0)
    }

    fun setSelectedVolumeIndex(index: Int) {
        prefs.edit().putInt(KEY_VOLUME_INDEX, index).apply()
    }

    fun getOfflineRootDir(): File {
        val roots = getAvailableVolumeRoots()
        val selectedIdx = getSelectedVolumeIndex()
        val chosen = roots.firstOrNull { it.first == selectedIdx }?.second
            ?: roots.firstOrNull()?.second
            ?: File(appContext.filesDir, "offline_library")
        if (!chosen.exists()) {
            chosen.mkdirs()
        }
        return chosen
    }

    fun metaDir(metaId: String): File {
        return File(getOfflineRootDir(), sanitizeSegment(metaId)).apply { mkdirs() }
    }

    fun posterFile(metaId: String): File {
        return File(metaDir(metaId), "poster.jpg")
    }

    fun backdropFile(metaId: String): File {
        return File(metaDir(metaId), "backdrop.jpg")
    }

    fun videoDir(metaId: String, videoId: String): File {
        return File(File(metaDir(metaId), "videos"), sanitizeSegment(videoId)).apply { mkdirs() }
    }

    fun videoFile(metaId: String, videoId: String, extension: String = "mp4"): File {
        val cleanExt = extension.trim().trimStart('.').lowercase().ifBlank { "mp4" }
        return File(videoDir(metaId, videoId), "media.$cleanExt")
    }

    fun partFileFor(targetVideoPath: String): File {
        return File("$targetVideoPath.part")
    }

    fun thumbFile(metaId: String, videoId: String): File {
        return File(videoDir(metaId, videoId), "thumb.jpg")
    }

    fun subtitlesDir(metaId: String, videoId: String): File {
        return File(videoDir(metaId, videoId), "subtitles").apply { mkdirs() }
    }

    fun subtitleFile(metaId: String, videoId: String, subId: String, format: String = "srt"): File {
        val cleanExt = format.trim().trimStart('.').lowercase().ifBlank { "srt" }
        return File(subtitlesDir(metaId, videoId), "${sanitizeSegment(subId)}.$cleanExt")
    }

    fun getStorageStats(): StorageStats {
        val root = getOfflineRootDir()
        return runCatching {
            val stat = StatFs(root.absolutePath)
            val total = stat.totalBytes
            val free = stat.availableBytes
            val usedByDownloads = computeDirectorySize(root)
            StorageStats(
                totalSpaceBytes = total,
                freeSpaceBytes = free,
                usedByDownloadsBytes = usedByDownloads,
                storagePath = root.absolutePath,
            )
        }.getOrElse { error ->
            Timber.e(error, "Failed to query storage stats for %s", root.absolutePath)
            StorageStats(storagePath = root.absolutePath)
        }
    }

    fun hasEnoughSpaceFor(requiredBytes: Long, safetyMarginBytes: Long = 128L * 1024L * 1024L): Boolean {
        if (requiredBytes <= 0L) return true
        val stats = getStorageStats()
        if (stats.totalSpaceBytes <= 0L) return true
        return stats.freeSpaceBytes >= (requiredBytes + safetyMarginBytes)
    }

    fun deleteVideoFiles(metaId: String, videoId: String, localVideoPath: String?) {
        runCatching {
            localVideoPath?.takeIf { it.isNotBlank() }?.let { path ->
                File(path).delete()
                partFileFor(path).delete()
            }
            val vDir = videoDir(metaId, videoId)
            if (vDir.exists()) {
                vDir.deleteRecursively()
            }
            cleanupMetaDirIfEmpty(metaId)
        }.onFailure { error ->
            Timber.e(error, "Error deleting video files for %s / %s", metaId, videoId)
        }
    }

    fun cleanupMetaDirIfEmpty(metaId: String) {
        runCatching {
            val mDir = File(getOfflineRootDir(), sanitizeSegment(metaId))
            if (!mDir.exists()) return
            val videosParent = File(mDir, "videos")
            val remainingVideos = videosParent.listFiles()?.filter { it.isDirectory && !it.list().isNullOrEmpty() }.orEmpty()
            if (remainingVideos.isEmpty()) {
                mDir.deleteRecursively()
            }
        }
    }

    fun deleteAllDownloadsOnDisk() {
        runCatching {
            getAvailableVolumeRoots().forEach { (_, root) ->
                if (root.exists()) {
                    root.deleteRecursively()
                    root.mkdirs()
                }
            }
        }.onFailure { error ->
            Timber.e(error, "Failed to clear all downloads on disk")
        }
    }

    private fun computeDirectorySize(dir: File): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    companion object {
        private const val KEY_VOLUME_INDEX = "selected_volume_index"

        fun sanitizeSegment(raw: String): String {
            return raw.replace(Regex("[^A-Za-z0-9._-]"), "_").take(120).ifBlank { "unknown" }
        }

        fun inferVideoExtension(filenameOrUrl: String?): String {
            if (filenameOrUrl.isNullOrBlank()) return "mp4"
            val clean = filenameOrUrl.substringBefore('?').substringBefore('#').lowercase()
            return when {
                clean.endsWith(".mkv") -> "mkv"
                clean.endsWith(".mp4") || clean.endsWith(".m4v") -> "mp4"
                clean.endsWith(".webm") -> "webm"
                clean.endsWith(".avi") -> "avi"
                clean.endsWith(".mov") -> "mov"
                clean.endsWith(".ts") -> "ts"
                else -> "mp4"
            }
        }
    }
}

