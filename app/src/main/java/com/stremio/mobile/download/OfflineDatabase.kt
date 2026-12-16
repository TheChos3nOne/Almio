package com.stremio.mobile.download

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.stremio.mobile.data.model.DownloadItemEntity
import com.stremio.mobile.data.model.DownloadSourceType
import com.stremio.mobile.data.model.DownloadStatus
import com.stremio.mobile.data.model.EpisodeOption
import com.stremio.mobile.data.model.OfflineMediaMetaEntity
import com.stremio.mobile.data.model.OfflineSeriesGroup
import com.stremio.mobile.data.model.OfflineSubtitleEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

class OfflineDatabase(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DB_NAME,
    null,
    DB_VERSION,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    private val _downloadsFlow = MutableStateFlow<List<DownloadItemEntity>>(emptyList())
    val downloadsFlow: StateFlow<List<DownloadItemEntity>> = _downloadsFlow.asStateFlow()

    private val _metaMapFlow = MutableStateFlow<Map<String, OfflineMediaMetaEntity>>(emptyMap())
    val metaMapFlow: StateFlow<Map<String, OfflineMediaMetaEntity>> = _metaMapFlow.asStateFlow()

    val downloadsByVideoIdFlow: Flow<Map<String, DownloadItemEntity>> = _downloadsFlow.map { list ->
        list.associateBy { it.videoId }
    }

    val seriesGroupsFlow: Flow<List<OfflineSeriesGroup>> = combine(_downloadsFlow, _metaMapFlow) { items, metaMap ->
        items.filter { it.type == "series" }
            .groupBy { it.metaId }
            .map { (metaId, epItems) ->
                val meta = metaMap[metaId]
                val sortedEps = epItems.sortedWith(
                    compareBy<DownloadItemEntity> { it.season ?: 0 }
                        .thenBy { it.episode ?: 0 }
                        .thenBy { it.createdAt }
                )
                val firstEp = sortedEps.firstOrNull()
                OfflineSeriesGroup(
                    metaId = metaId,
                    seriesName = meta?.name ?: firstEp?.seriesName ?: metaId,
                    posterModel = meta?.bestPosterModel ?: firstEp?.bestThumbModel,
                    backdropModel = meta?.bestBackdropModel ?: firstEp?.bestThumbModel,
                    meta = meta,
                    episodes = sortedEps,
                )
            }
            .sortedByDescending { group -> group.episodes.maxOfOrNull { it.createdAt } ?: 0L }
    }

    val movieDownloadsFlow: Flow<List<DownloadItemEntity>> = _downloadsFlow.map { items ->
        items.filter { it.type != "series" }
            .sortedByDescending { it.createdAt }
    }

    init {
        setWriteAheadLoggingEnabled(true)
        scope.launch {
            refreshFlowsFromDisk()
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_META (
                metaId TEXT PRIMARY KEY NOT NULL,
                type TEXT NOT NULL,
                name TEXT NOT NULL,
                year TEXT,
                runtime TEXT,
                imdbRating TEXT,
                description TEXT,
                genresJson TEXT NOT NULL,
                castJson TEXT NOT NULL,
                directorJson TEXT NOT NULL,
                localPosterPath TEXT,
                localBackdropPath TEXT,
                remotePosterUrl TEXT,
                remoteBackdropUrl TEXT,
                episodesJson TEXT NOT NULL,
                updatedAt INTEGER NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_DOWNLOADS (
                videoId TEXT PRIMARY KEY NOT NULL,
                metaId TEXT NOT NULL,
                type TEXT NOT NULL,
                title TEXT NOT NULL,
                seriesName TEXT NOT NULL,
                season INTEGER,
                episode INTEGER,
                status TEXT NOT NULL,
                sourceType TEXT NOT NULL,
                streamUrl TEXT,
                infoHash TEXT,
                fileIndex INTEGER,
                trackersJson TEXT NOT NULL,
                fileMustIncludeJson TEXT NOT NULL,
                requestHeadersJson TEXT NOT NULL,
                streamName TEXT NOT NULL,
                addonTitle TEXT NOT NULL,
                quality TEXT,
                bingeGroup TEXT,
                filenameHint TEXT,
                localVideoPath TEXT NOT NULL,
                localThumbPath TEXT,
                remoteThumbUrl TEXT,
                totalBytes INTEGER NOT NULL,
                downloadedBytes INTEGER NOT NULL,
                downloadSpeedBps INTEGER NOT NULL,
                etaSeconds INTEGER NOT NULL,
                errorReason TEXT,
                playbackPositionMs INTEGER NOT NULL,
                durationMs INTEGER NOT NULL,
                watchedCompletedAt INTEGER,
                needsProgressSync INTEGER NOT NULL,
                createdAt INTEGER NOT NULL,
                completedAt INTEGER
            )
            """.trimIndent()
        )

        db.execSQL("CREATE INDEX IF NOT EXISTS idx_downloads_metaId ON $TABLE_DOWNLOADS(metaId)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_downloads_status ON $TABLE_DOWNLOADS(status)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_SUBTITLES (
                id TEXT PRIMARY KEY NOT NULL,
                videoId TEXT NOT NULL,
                languageCode TEXT NOT NULL,
                label TEXT NOT NULL,
                sourceAddon TEXT NOT NULL,
                format TEXT NOT NULL,
                localFilePath TEXT NOT NULL,
                remoteUrl TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_subtitles_videoId ON $TABLE_SUBTITLES(videoId)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    fun refreshFlowsFromDisk() {
        synchronized(lock) {
            refreshFlowsLocked()
        }
    }

    private fun refreshFlowsLocked() {
        runCatching {
            val items = getAllDownloadItems()
            val metas = getAllMediaMetas().associateBy { it.metaId }
            _downloadsFlow.value = items
            _metaMapFlow.value = metas
        }.onFailure { error ->
            Timber.e(error, "Failed to refresh offline database flows")
        }
    }

    fun upsertMediaMeta(meta: OfflineMediaMetaEntity) {
        synchronized(lock) {
            val values = ContentValues().apply {
                put("metaId", meta.metaId)
                put("type", meta.type)
                put("name", meta.name)
                put("year", meta.year)
                put("runtime", meta.runtime)
                put("imdbRating", meta.imdbRating)
                put("description", meta.description)
                put("genresJson", serializeStringList(meta.genres))
                put("castJson", serializeStringList(meta.cast))
                put("directorJson", serializeStringList(meta.director))
                put("localPosterPath", meta.localPosterPath)
                put("localBackdropPath", meta.localBackdropPath)
                put("remotePosterUrl", meta.remotePosterUrl)
                put("remoteBackdropUrl", meta.remoteBackdropUrl)
                put("episodesJson", serializeEpisodes(meta.episodes))
                put("updatedAt", meta.updatedAt)
            }
            writableDatabase.insertWithOnConflict(TABLE_META, null, values, SQLiteDatabase.CONFLICT_REPLACE)
            refreshFlowsLocked()
        }
    }

    fun updateMediaMetaArtwork(metaId: String, localPosterPath: String?, localBackdropPath: String?) {
        synchronized(lock) {
            val existing = getMediaMeta(metaId) ?: return
            val updated = existing.copy(
                localPosterPath = localPosterPath ?: existing.localPosterPath,
                localBackdropPath = localBackdropPath ?: existing.localBackdropPath,
                updatedAt = System.currentTimeMillis(),
            )
            upsertMediaMeta(updated)
        }
    }

    fun getMediaMeta(metaId: String): OfflineMediaMetaEntity? {
        synchronized(lock) {
            readableDatabase.query(
                TABLE_META,
                null,
                "metaId = ?",
                arrayOf(metaId),
                null,
                null,
                null,
            ).use { cursor ->
                return if (cursor.moveToFirst()) readMetaEntity(cursor) else null
            }
        }
    }

    fun getAllMediaMetas(): List<OfflineMediaMetaEntity> {
        synchronized(lock) {
            readableDatabase.query(
                TABLE_META,
                null,
                null,
                null,
                null,
                null,
                "updatedAt DESC",
            ).use { cursor ->
                val list = mutableListOf<OfflineMediaMetaEntity>()
                while (cursor.moveToNext()) {
                    list.add(readMetaEntity(cursor))
                }
                return list
            }
        }
    }

    fun upsertDownloadItem(item: DownloadItemEntity) {
        synchronized(lock) {
            val values = toContentValues(item)
            writableDatabase.insertWithOnConflict(TABLE_DOWNLOADS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
            refreshFlowsLocked()
        }
    }

    fun getDownloadItem(videoId: String): DownloadItemEntity? {
        synchronized(lock) {
            readableDatabase.query(
                TABLE_DOWNLOADS,
                null,
                "videoId = ?",
                arrayOf(videoId),
                null,
                null,
                null,
            ).use { cursor ->
                return if (cursor.moveToFirst()) readDownloadEntity(cursor) else null
            }
        }
    }

    fun getAllDownloadItems(): List<DownloadItemEntity> {
        synchronized(lock) {
            readableDatabase.query(
                TABLE_DOWNLOADS,
                null,
                null,
                null,
                null,
                null,
                "createdAt DESC",
            ).use { cursor ->
                val list = mutableListOf<DownloadItemEntity>()
                while (cursor.moveToNext()) {
                    list.add(readDownloadEntity(cursor))
                }
                return list
            }
        }
    }

    fun getDownloadsForMeta(metaId: String): List<DownloadItemEntity> {
        synchronized(lock) {
            readableDatabase.query(
                TABLE_DOWNLOADS,
                null,
                "metaId = ?",
                arrayOf(metaId),
                null,
                null,
                "season ASC, episode ASC, createdAt ASC",
            ).use { cursor ->
                val list = mutableListOf<DownloadItemEntity>()
                while (cursor.moveToNext()) {
                    list.add(readDownloadEntity(cursor))
                }
                return list
            }
        }
    }

    fun updateDownloadStatus(
        videoId: String,
        status: DownloadStatus,
        errorReason: String? = null,
    ) {
        synchronized(lock) {
            val values = ContentValues().apply {
                put("status", status.name)
                put("errorReason", errorReason)
                if (status != DownloadStatus.DOWNLOADING) {
                    put("downloadSpeedBps", 0L)
                    put("etaSeconds", -1L)
                }
            }
            writableDatabase.update(TABLE_DOWNLOADS, values, "videoId = ?", arrayOf(videoId))
            refreshFlowsLocked()
        }
    }

    fun updateDownloadProgress(
        videoId: String,
        downloadedBytes: Long,
        totalBytes: Long,
        speedBps: Long,
        etaSeconds: Long,
        localVideoPath: String? = null,
    ) {
        synchronized(lock) {
            val values = ContentValues().apply {
                put("status", DownloadStatus.DOWNLOADING.name)
                put("downloadedBytes", downloadedBytes)
                if (totalBytes > 0L) {
                    put("totalBytes", totalBytes)
                }
                put("downloadSpeedBps", speedBps)
                put("etaSeconds", etaSeconds)
                put("errorReason", null as String?)
                if (!localVideoPath.isNullOrBlank()) {
                    put("localVideoPath", localVideoPath)
                }
            }
            val rows = writableDatabase.update(
                TABLE_DOWNLOADS,
                values,
                "videoId = ? AND status = ?",
                arrayOf(videoId, DownloadStatus.DOWNLOADING.name),
            )
            if (rows > 0) {
                refreshFlowsLocked()
            }
        }
    }

    fun markDownloadCompleted(
        videoId: String,
        localVideoPath: String,
        totalBytes: Long,
        completedAt: Long = System.currentTimeMillis(),
    ) {
        synchronized(lock) {
            val values = ContentValues().apply {
                put("status", DownloadStatus.COMPLETED.name)
                put("localVideoPath", localVideoPath)
                put("downloadedBytes", totalBytes)
                put("totalBytes", totalBytes)
                put("downloadSpeedBps", 0L)
                put("etaSeconds", 0L)
                put("errorReason", null as String?)
                put("completedAt", completedAt)
            }
            writableDatabase.update(TABLE_DOWNLOADS, values, "videoId = ?", arrayOf(videoId))
            refreshFlowsLocked()
        }
    }

    fun updateVideoThumbPath(videoId: String, localThumbPath: String) {
        synchronized(lock) {
            val values = ContentValues().apply {
                put("localThumbPath", localThumbPath)
            }
            writableDatabase.update(TABLE_DOWNLOADS, values, "videoId = ?", arrayOf(videoId))
            refreshFlowsLocked()
        }
    }

    fun updateStreamSourceUrl(videoId: String, newUrl: String) {
        synchronized(lock) {
            val values = ContentValues().apply {
                put("streamUrl", newUrl)
            }
            writableDatabase.update(TABLE_DOWNLOADS, values, "videoId = ?", arrayOf(videoId))
            refreshFlowsLocked()
        }
    }

    fun updatePlaybackProgress(
        videoId: String,
        positionMs: Long,
        durationMs: Long,
        needsSync: Boolean = true,
    ) {
        synchronized(lock) {
            val values = ContentValues().apply {
                put("playbackPositionMs", positionMs)
                if (durationMs > 0L) {
                    put("durationMs", durationMs)
                }
                put("needsProgressSync", if (needsSync) 1 else 0)
                if (durationMs > 0L && positionMs.toFloat() / durationMs.toFloat() >= 0.90f) {
                    put("watchedCompletedAt", System.currentTimeMillis())
                }
            }
            writableDatabase.update(TABLE_DOWNLOADS, values, "videoId = ?", arrayOf(videoId))
            refreshFlowsLocked()
        }
    }

    fun getItemsPendingSync(): List<DownloadItemEntity> {
        synchronized(lock) {
            readableDatabase.query(
                TABLE_DOWNLOADS,
                null,
                "needsProgressSync = 1",
                null,
                null,
                null,
                null,
            ).use { cursor ->
                val list = mutableListOf<DownloadItemEntity>()
                while (cursor.moveToNext()) {
                    list.add(readDownloadEntity(cursor))
                }
                return list
            }
        }
    }

    fun markProgressSynced(videoId: String, expectedPositionMs: Long? = null) {
        synchronized(lock) {
            val values = ContentValues().apply {
                put("needsProgressSync", 0)
            }
            if (expectedPositionMs != null) {
                writableDatabase.update(
                    TABLE_DOWNLOADS,
                    values,
                    "videoId = ? AND playbackPositionMs = ?",
                    arrayOf(videoId, expectedPositionMs.toString()),
                )
            } else {
                writableDatabase.update(TABLE_DOWNLOADS, values, "videoId = ?", arrayOf(videoId))
            }
            refreshFlowsLocked()
        }
    }

    fun getSmartAutoDeleteCandidates(cutoffTimestampMs: Long): List<DownloadItemEntity> {
        synchronized(lock) {
            readableDatabase.query(
                TABLE_DOWNLOADS,
                null,
                "status = ? AND watchedCompletedAt IS NOT NULL AND watchedCompletedAt <= ?",
                arrayOf(DownloadStatus.COMPLETED.name, cutoffTimestampMs.toString()),
                null,
                null,
                null,
            ).use { cursor ->
                val list = mutableListOf<DownloadItemEntity>()
                while (cursor.moveToNext()) {
                    list.add(readDownloadEntity(cursor))
                }
                return list
            }
        }
    }

    fun upsertSubtitles(subtitles: List<OfflineSubtitleEntity>) {
        if (subtitles.isEmpty()) return
        synchronized(lock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                for (sub in subtitles) {
                    val values = ContentValues().apply {
                        put("id", sub.id)
                        put("videoId", sub.videoId)
                        put("languageCode", sub.languageCode)
                        put("label", sub.label)
                        put("sourceAddon", sub.sourceAddon)
                        put("format", sub.format)
                        put("localFilePath", sub.localFilePath)
                        put("remoteUrl", sub.remoteUrl)
                    }
                    db.insertWithOnConflict(TABLE_SUBTITLES, null, values, SQLiteDatabase.CONFLICT_REPLACE)
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    fun getSubtitlesForVideo(videoId: String): List<OfflineSubtitleEntity> {
        synchronized(lock) {
            readableDatabase.query(
                TABLE_SUBTITLES,
                null,
                "videoId = ?",
                arrayOf(videoId),
                null,
                null,
                "languageCode ASC, label ASC",
            ).use { cursor ->
                val list = mutableListOf<OfflineSubtitleEntity>()
                while (cursor.moveToNext()) {
                    list.add(readSubtitleEntity(cursor))
                }
                return list
            }
        }
    }

    fun deleteDownloadItem(videoId: String) {
        synchronized(lock) {
            val item = getDownloadItem(videoId)
            val db = writableDatabase
            db.delete(TABLE_SUBTITLES, "videoId = ?", arrayOf(videoId))
            db.delete(TABLE_DOWNLOADS, "videoId = ?", arrayOf(videoId))
            if (item != null) {
                val remaining = getDownloadsForMeta(item.metaId)
                if (remaining.isEmpty()) {
                    db.delete(TABLE_META, "metaId = ?", arrayOf(item.metaId))
                }
            }
            refreshFlowsLocked()
        }
    }

    fun deleteSeriesDownloads(metaId: String) {
        synchronized(lock) {
            val items = getDownloadsForMeta(metaId)
            val db = writableDatabase
            db.beginTransaction()
            try {
                for (item in items) {
                    db.delete(TABLE_SUBTITLES, "videoId = ?", arrayOf(item.videoId))
                }
                db.delete(TABLE_DOWNLOADS, "metaId = ?", arrayOf(metaId))
                db.delete(TABLE_META, "metaId = ?", arrayOf(metaId))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            refreshFlowsLocked()
        }
    }

    fun deleteAllDownloads() {
        synchronized(lock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.delete(TABLE_SUBTITLES, null, null)
                db.delete(TABLE_DOWNLOADS, null, null)
                db.delete(TABLE_META, null, null)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            refreshFlowsLocked()
        }
    }

    private fun toContentValues(item: DownloadItemEntity): ContentValues {
        return ContentValues().apply {
            put("videoId", item.videoId)
            put("metaId", item.metaId)
            put("type", item.type)
            put("title", item.title)
            put("seriesName", item.seriesName)
            put("season", item.season)
            put("episode", item.episode)
            put("status", item.status.name)
            put("sourceType", item.sourceType.name)
            put("streamUrl", item.streamUrl)
            put("infoHash", item.infoHash)
            put("fileIndex", item.fileIndex)
            put("trackersJson", serializeStringList(item.trackers))
            put("fileMustIncludeJson", serializeStringList(item.fileMustInclude))
            put("requestHeadersJson", serializeStringMap(item.requestHeaders))
            put("streamName", item.streamName)
            put("addonTitle", item.addonTitle)
            put("quality", item.quality)
            put("bingeGroup", item.bingeGroup)
            put("filenameHint", item.filenameHint)
            put("localVideoPath", item.localVideoPath)
            put("localThumbPath", item.localThumbPath)
            put("remoteThumbUrl", item.remoteThumbUrl)
            put("totalBytes", item.totalBytes)
            put("downloadedBytes", item.downloadedBytes)
            put("downloadSpeedBps", item.downloadSpeedBps)
            put("etaSeconds", item.etaSeconds)
            put("errorReason", item.errorReason)
            put("playbackPositionMs", item.playbackPositionMs)
            put("durationMs", item.durationMs)
            put("watchedCompletedAt", item.watchedCompletedAt)
            put("needsProgressSync", if (item.needsProgressSync) 1 else 0)
            put("createdAt", item.createdAt)
            put("completedAt", item.completedAt)
        }
    }

    private fun readMetaEntity(cursor: Cursor): OfflineMediaMetaEntity {
        return OfflineMediaMetaEntity(
            metaId = cursor.getString(cursor.getColumnIndexOrThrow("metaId")),
            type = cursor.getString(cursor.getColumnIndexOrThrow("type")),
            name = cursor.getString(cursor.getColumnIndexOrThrow("name")),
            year = cursor.getNullableString("year"),
            runtime = cursor.getNullableString("runtime"),
            imdbRating = cursor.getNullableString("imdbRating"),
            description = cursor.getNullableString("description"),
            genres = deserializeStringList(cursor.getString(cursor.getColumnIndexOrThrow("genresJson"))),
            cast = deserializeStringList(cursor.getString(cursor.getColumnIndexOrThrow("castJson"))),
            director = deserializeStringList(cursor.getString(cursor.getColumnIndexOrThrow("directorJson"))),
            localPosterPath = cursor.getNullableString("localPosterPath"),
            localBackdropPath = cursor.getNullableString("localBackdropPath"),
            remotePosterUrl = cursor.getNullableString("remotePosterUrl"),
            remoteBackdropUrl = cursor.getNullableString("remoteBackdropUrl"),
            episodes = deserializeEpisodes(cursor.getString(cursor.getColumnIndexOrThrow("episodesJson"))),
            updatedAt = cursor.getLong(cursor.getColumnIndexOrThrow("updatedAt")),
        )
    }

    private fun readDownloadEntity(cursor: Cursor): DownloadItemEntity {
        return DownloadItemEntity(
            videoId = cursor.getString(cursor.getColumnIndexOrThrow("videoId")),
            metaId = cursor.getString(cursor.getColumnIndexOrThrow("metaId")),
            type = cursor.getString(cursor.getColumnIndexOrThrow("type")),
            title = cursor.getString(cursor.getColumnIndexOrThrow("title")),
            seriesName = cursor.getString(cursor.getColumnIndexOrThrow("seriesName")),
            season = cursor.getNullableInt("season"),
            episode = cursor.getNullableInt("episode"),
            status = DownloadStatus.fromString(cursor.getString(cursor.getColumnIndexOrThrow("status"))),
            sourceType = DownloadSourceType.fromString(cursor.getString(cursor.getColumnIndexOrThrow("sourceType"))),
            streamUrl = cursor.getNullableString("streamUrl"),
            infoHash = cursor.getNullableString("infoHash"),
            fileIndex = cursor.getNullableInt("fileIndex"),
            trackers = deserializeStringList(cursor.getString(cursor.getColumnIndexOrThrow("trackersJson"))),
            fileMustInclude = deserializeStringList(cursor.getString(cursor.getColumnIndexOrThrow("fileMustIncludeJson"))),
            requestHeaders = deserializeStringMap(cursor.getString(cursor.getColumnIndexOrThrow("requestHeadersJson"))),
            streamName = cursor.getString(cursor.getColumnIndexOrThrow("streamName")),
            addonTitle = cursor.getString(cursor.getColumnIndexOrThrow("addonTitle")),
            quality = cursor.getNullableString("quality"),
            bingeGroup = cursor.getNullableString("bingeGroup"),
            filenameHint = cursor.getNullableString("filenameHint"),
            localVideoPath = cursor.getString(cursor.getColumnIndexOrThrow("localVideoPath")),
            localThumbPath = cursor.getNullableString("localThumbPath"),
            remoteThumbUrl = cursor.getNullableString("remoteThumbUrl"),
            totalBytes = cursor.getLong(cursor.getColumnIndexOrThrow("totalBytes")),
            downloadedBytes = cursor.getLong(cursor.getColumnIndexOrThrow("downloadedBytes")),
            downloadSpeedBps = cursor.getLong(cursor.getColumnIndexOrThrow("downloadSpeedBps")),
            etaSeconds = cursor.getLong(cursor.getColumnIndexOrThrow("etaSeconds")),
            errorReason = cursor.getNullableString("errorReason"),
            playbackPositionMs = cursor.getLong(cursor.getColumnIndexOrThrow("playbackPositionMs")),
            durationMs = cursor.getLong(cursor.getColumnIndexOrThrow("durationMs")),
            watchedCompletedAt = cursor.getNullableLong("watchedCompletedAt"),
            needsProgressSync = cursor.getInt(cursor.getColumnIndexOrThrow("needsProgressSync")) == 1,
            createdAt = cursor.getLong(cursor.getColumnIndexOrThrow("createdAt")),
            completedAt = cursor.getNullableLong("completedAt"),
        )
    }

    private fun readSubtitleEntity(cursor: Cursor): OfflineSubtitleEntity {
        return OfflineSubtitleEntity(
            id = cursor.getString(cursor.getColumnIndexOrThrow("id")),
            videoId = cursor.getString(cursor.getColumnIndexOrThrow("videoId")),
            languageCode = cursor.getString(cursor.getColumnIndexOrThrow("languageCode")),
            label = cursor.getString(cursor.getColumnIndexOrThrow("label")),
            sourceAddon = cursor.getString(cursor.getColumnIndexOrThrow("sourceAddon")),
            format = cursor.getString(cursor.getColumnIndexOrThrow("format")),
            localFilePath = cursor.getString(cursor.getColumnIndexOrThrow("localFilePath")),
            remoteUrl = cursor.getString(cursor.getColumnIndexOrThrow("remoteUrl")),
        )
    }

    private fun Cursor.getNullableString(columnName: String): String? {
        val index = getColumnIndex(columnName)
        if (index < 0 || isNull(index)) return null
        return getString(index)
    }

    private fun Cursor.getNullableInt(columnName: String): Int? {
        val index = getColumnIndex(columnName)
        if (index < 0 || isNull(index)) return null
        return getInt(index)
    }

    private fun Cursor.getNullableLong(columnName: String): Long? {
        val index = getColumnIndex(columnName)
        if (index < 0 || isNull(index)) return null
        return getLong(index)
    }

    private fun serializeStringList(list: List<String>): String {
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        return arr.toString()
    }

    private fun deserializeStringList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i)
                    if (v.isNotBlank()) add(v)
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun serializeStringMap(map: Map<String, String>): String {
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k, v) }
        return obj.toString()
    }

    private fun deserializeStringMap(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val result = mutableMapOf<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                result[key] = obj.optString(key, "")
            }
            result
        }.getOrDefault(emptyMap())
    }

    private fun serializeEpisodes(episodes: List<EpisodeOption>): String {
        val arr = JSONArray()
        episodes.forEach { ep ->
            arr.put(
                JSONObject().apply {
                    put("videoId", ep.videoId)
                    put("season", ep.season)
                    put("episode", ep.episode)
                    put("title", ep.title)
                    put("thumbnail", ep.thumbnail ?: JSONObject.NULL)
                    put("releaseDate", ep.releaseDate ?: JSONObject.NULL)
                    put("watched", ep.watched)
                    put("isCurrent", ep.isCurrent)
                }
            )
        }
        return arr.toString()
    }

    private fun deserializeEpisodes(raw: String?): List<EpisodeOption> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    add(
                        EpisodeOption(
                            videoId = obj.optString("videoId"),
                            season = obj.optInt("season", 0),
                            episode = obj.optInt("episode", 0),
                            title = obj.optString("title"),
                            thumbnail = if (obj.has("thumbnail") && !obj.isNull("thumbnail")) obj.optString("thumbnail") else null,
                            releaseDate = if (obj.has("releaseDate") && !obj.isNull("releaseDate")) obj.optString("releaseDate") else null,
                            watched = obj.optBoolean("watched", false),
                            isCurrent = obj.optBoolean("isCurrent", false),
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    companion object {
        private const val DB_NAME = "stremio_offline.db"
        private const val DB_VERSION = 1
        private const val TABLE_META = "offline_media_meta"
        private const val TABLE_DOWNLOADS = "download_items"
        private const val TABLE_SUBTITLES = "offline_subtitles"
    }
}

