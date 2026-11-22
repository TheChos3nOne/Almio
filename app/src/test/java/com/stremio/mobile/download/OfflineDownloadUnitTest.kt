package com.stremio.mobile.download

import com.stremio.mobile.data.model.DownloadItemEntity
import com.stremio.mobile.data.model.DownloadSourceType
import com.stremio.mobile.data.model.DownloadStatus
import com.stremio.mobile.data.model.OfflineMediaMetaEntity
import com.stremio.mobile.data.model.OfflineSeriesGroup
import com.stremio.mobile.data.model.StorageStats
import com.stremio.mobile.data.model.formatBytesHuman
import com.stremio.mobile.data.model.formatEtaHuman
import com.stremio.mobile.data.model.formatSpeedHuman
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineDownloadUnitTest {

    @Test
    fun `formatBytesHuman formats B KB MB and GB accurately`() {
        assertEquals("0 B", formatBytesHuman(0L))
        assertEquals("512 B", formatBytesHuman(512L))
        assertEquals("2 KB", formatBytesHuman(2048L))
        assertEquals("250.0 MB", formatBytesHuman(250L * 1024L * 1024L))
        assertEquals("2.50 GB", formatBytesHuman((2.5 * 1024.0 * 1024.0 * 1024.0).toLong()))
    }

    @Test
    fun `formatSpeedHuman and formatEtaHuman format live transfer metrics`() {
        assertEquals("0 KB/s", formatSpeedHuman(0L))
        assertEquals("12.0 MB/s", formatSpeedHuman(12L * 1024L * 1024L))
        assertEquals("Calculating…", formatEtaHuman(-1L))
        assertEquals("Almost done", formatEtaHuman(0L))
        assertEquals("45s left", formatEtaHuman(45L))
        assertEquals("2m 15s left", formatEtaHuman(135L))
        assertEquals("1h 5m left", formatEtaHuman(3900L))
    }

    @Test
    fun `DownloadItemEntity computes progressFraction and displayFullTitle for series and movies`() {
        val episodeDownload = DownloadItemEntity(
            videoId = "tt0903747:1:2",
            metaId = "tt0903747",
            type = "series",
            title = "Cat's in the Bag...",
            seriesName = "Breaking Bad",
            season = 1,
            episode = 2,
            status = DownloadStatus.DOWNLOADING,
            sourceType = DownloadSourceType.TORRENT,
            infoHash = "0123456789abcdef0123456789abcdef01234567",
            fileIndex = 1,
            localVideoPath = "/tmp/ep2.mkv",
            downloadedBytes = 500_000_000L,
            totalBytes = 1_000_000_000L,
        )
        assertEquals(0.5f, episodeDownload.progressFraction, 0.001f)
        assertEquals(50, episodeDownload.progressPercent)
        assertEquals("S01E02", episodeDownload.displayEpisodeCode)
        assertEquals("Breaking Bad · S01E02 · Cat's in the Bag...", episodeDownload.displayFullTitle)

        val completedMovie = DownloadItemEntity(
            videoId = "tt0133093",
            metaId = "tt0133093",
            type = "movie",
            title = "The Matrix",
            seriesName = "The Matrix",
            status = DownloadStatus.COMPLETED,
            sourceType = DownloadSourceType.HTTP,
            streamUrl = "https://example.com/matrix.mkv",
            localVideoPath = "/tmp/matrix.mkv",
            downloadedBytes = 1_200_000_000L,
            totalBytes = 0L,
        )
        assertEquals(1f, completedMovie.progressFraction, 0.001f)
        assertEquals("The Matrix", completedMovie.displayFullTitle)
    }

    @Test
    fun `OfflineSeriesGroup aggregates completed count and byte sizes`() {
        val meta = OfflineMediaMetaEntity(
            metaId = "tt0903747",
            type = "series",
            name = "Breaking Bad",
        )
        val ep1 = DownloadItemEntity(
            videoId = "tt0903747:1:1",
            metaId = "tt0903747",
            type = "series",
            title = "Pilot",
            seriesName = "Breaking Bad",
            season = 1,
            episode = 1,
            status = DownloadStatus.COMPLETED,
            sourceType = DownloadSourceType.HTTP,
            streamUrl = "https://example.com/ep1.mkv",
            localVideoPath = "/tmp/ep1.mkv",
            downloadedBytes = 800_000_000L,
            totalBytes = 800_000_000L,
        )
        val ep2 = DownloadItemEntity(
            videoId = "tt0903747:1:2",
            metaId = "tt0903747",
            type = "series",
            title = "Cat's in the Bag...",
            seriesName = "Breaking Bad",
            season = 1,
            episode = 2,
            status = DownloadStatus.DOWNLOADING,
            sourceType = DownloadSourceType.TORRENT,
            infoHash = "0123456789abcdef0123456789abcdef01234567",
            localVideoPath = "/tmp/ep2.mkv",
            downloadedBytes = 200_000_000L,
            totalBytes = 800_000_000L,
        )
        val group = OfflineSeriesGroup(
            metaId = "tt0903747",
            seriesName = "Breaking Bad",
            posterModel = null,
            backdropModel = null,
            meta = meta,
            episodes = listOf(ep1, ep2),
        )
        assertEquals(1, group.completedCount)
        assertEquals(1, group.activeCount)
        assertEquals(1_000_000_000L, group.totalBytes)
    }

    @Test
    fun `StorageStats computes usedByOtherBytes accurately`() {
        val stats = StorageStats(
            totalSpaceBytes = 100_000_000_000L,
            freeSpaceBytes = 30_000_000_000L,
            usedByDownloadsBytes = 10_000_000_000L,
        )
        assertTrue(stats.usedByOtherBytes == 60_000_000_000L)
    }
}

