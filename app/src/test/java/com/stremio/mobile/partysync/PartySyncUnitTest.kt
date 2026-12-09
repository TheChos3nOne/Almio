package com.stremio.mobile.partysync

import com.stremio.mobile.data.model.DownloadItemEntity
import com.stremio.mobile.data.model.DownloadSourceType
import com.stremio.mobile.data.model.DownloadStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PartySyncUnitTest {

    @Test
    fun detectsAndStripsDebridUrlsWhileExtractingTorrentHashAndFileIdx() {
        val rdUrl = "https://torrentio.strem.fun/resolve/realdebrid/SUPER_SECRET_KEY/0123456789ABCDEF0123456789ABCDEF01234567/3/episode.mkv"
        assertTrue(PartySyncMediaSanitizer.isDebridOrPrivateUrl(rdUrl))
        assertTrue(PartySyncMediaSanitizer.isDebridOrPrivateUrl("https://cdn.alldebrid.com/dl/abc?token=secret"))
        assertFalse(PartySyncMediaSanitizer.isDebridOrPrivateUrl("https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/BigBuckBunny.mp4"))

        val (hash, idx) = PartySyncMediaSanitizer.extractTorrentFromUrl(rdUrl)
        assertEquals("0123456789abcdef0123456789abcdef01234567", hash)
        assertEquals(3, idx)

        val sanitized = PartySyncMediaSanitizer.sanitizeFields(
            title = "Severance S01E01",
            contentType = "series",
            metaId = "tt11280740",
            videoId = "tt11280740:1:1",
            infoHash = null,
            fileIdx = null,
            fileName = "Severance.S01E01.mkv",
            streamUrl = rdUrl,
            streamName = "[RD+] Torrentio",
            addonBaseUrl = "https://torrentio.strem.fun/realdebrid=SUPER_SECRET_KEY/manifest.json",
        )
        assertNotNull(sanitized)
        assertNull(sanitized!!.streamUrl)
        assertNull(sanitized.playerPath)
        assertTrue(sanitized.isDebridSanitized)
        assertEquals("0123456789abcdef0123456789abcdef01234567", sanitized.streamHash)
        assertEquals(3, sanitized.fileIdx)
        assertEquals("/detail/series/tt11280740/tt11280740%3A1%3A1", sanitized.detailPath)
    }

    @Test
    fun privateDebridUrlWithoutHashFallsBackToDetailPath() {
        val privateHttp = "https://my.real-debrid.com/d/PRIVATE999/movie.mp4"
        val sanitized = PartySyncMediaSanitizer.sanitizeFields(
            title = "Private Movie",
            contentType = "movie",
            metaId = "tt1234567",
            videoId = "tt1234567",
            infoHash = null,
            fileIdx = null,
            fileName = null,
            streamUrl = privateHttp,
            streamName = "Debrid Stream",
            addonBaseUrl = null,
        )
        assertNotNull(sanitized)
        assertNull(sanitized!!.streamHash)
        assertNull(sanitized.streamUrl)
        assertTrue(sanitized.isDebridSanitized)
        assertEquals("/detail/movie/tt1234567/tt1234567", sanitized.detailPath)
    }

    @Test
    fun offlineDownloadEntitySanitizesExpiredDebridUrlAndPreservesPublicHash() {
        val item = DownloadItemEntity(
            videoId = "tt0944947:1:2",
            metaId = "tt0944947",
            type = "series",
            title = "The Kingsroad",
            seriesName = "Game of Thrones",
            season = 1,
            episode = 2,
            status = DownloadStatus.COMPLETED,
            sourceType = DownloadSourceType.TORRENT,
            streamUrl = "https://torrentio.strem.fun/resolve/torbox/SECRET_TB_TOKEN/fedcba9876543210fedcba9876543210fedcba98/1/ep2.mkv",
            infoHash = "fedcba9876543210fedcba9876543210fedcba98",
            fileIndex = 1,
            localVideoPath = "/storage/emulated/0/Download/ep2.mkv",
        )
        val media = PartySyncMediaSanitizer.fromDownloadItem(item)
        assertNotNull(media)
        assertNull(media!!.streamUrl)
        assertTrue(media.isDebridSanitized)
        assertEquals("fedcba9876543210fedcba9876543210fedcba98", media.streamHash)
        assertEquals(1, media.fileIdx)
    }

    @Test
    fun estimatesPlaybackPositionAcrossPlayingPausedAndBufferingStates() {
        val playing = PartyPlaybackState(
            status = "playing",
            positionMs = 10_000L,
            playbackRate = 1.25f,
            updatedAtServerMs = 50_000L,
        )
        assertEquals(12_500L, PartySyncMediaSanitizer.estimateTargetPositionMs(playing, 52_000L))

        val paused = playing.copy(status = "paused", positionMs = 42_345L)
        assertEquals(42_345L, PartySyncMediaSanitizer.estimateTargetPositionMs(paused, 90_000L))

        val buffering = playing.copy(status = "buffering", positionMs = 18_000L)
        assertEquals(18_000L, PartySyncMediaSanitizer.estimateTargetPositionMs(buffering, 90_000L))
    }

    @Test
    fun bufferingConsensusReportsWhilePlayingOrBufferingWithTwoOrMorePeers() {
        assertTrue(PartySyncController.shouldReportBuffering(peerCount = 2, roomPlaybackStatus = "playing", isBuffering = true))
        assertTrue(PartySyncController.shouldReportBuffering(peerCount = 2, roomPlaybackStatus = "buffering", isBuffering = true))
        assertFalse(PartySyncController.shouldReportBuffering(peerCount = 2, roomPlaybackStatus = "paused", isBuffering = true))
        assertFalse(PartySyncController.shouldReportBuffering(peerCount = 1, roomPlaybackStatus = "playing", isBuffering = true))
        assertFalse(PartySyncController.shouldReportBuffering(peerCount = 2, roomPlaybackStatus = "playing", isBuffering = false))
    }

    @Test
    fun driftCorrectionOnlySpeedsUpGuestsAndNeverSlowsDownOrNudgesHost() {
        // Host must never be nudged off its base playback rate
        assertNull(PartySyncController.computeDriftSpeed(isHost = true, baseRate = 1.0f, diffMs = 450L))
        assertNull(PartySyncController.computeDriftSpeed(isHost = true, baseRate = 1.0f, diffMs = -450L))

        // Guest slightly ahead of host stays at normal speed (never slowed down below 1.0x)
        assertNull(PartySyncController.computeDriftSpeed(isHost = false, baseRate = 1.0f, diffMs = -450L))

        // Within tolerance: no nudge
        assertNull(PartySyncController.computeDriftSpeed(isHost = false, baseRate = 1.0f, diffMs = 100L))

        // Guest behind host: gently speeds up above baseRate
        assertEquals(1.05f, PartySyncController.computeDriftSpeed(isHost = false, baseRate = 1.0f, diffMs = 400L)!!, 0.001f)
    }

    @Test
    fun hardSeekCooldownBlocksRapidSyncTicksButAllowsExplicitSeeks() {
        // Recent seek within 4s blocks periodic SyncTick re-seeking
        assertFalse(
            PartySyncController.shouldAllowHardSeek(
                isExplicitSync = false,
                nowMs = 12_000L,
                lastHardSeekAtMs = 10_000L,
            ),
        )
        // After 4s cooldown, SyncTick hard-seek is allowed again
        assertTrue(
            PartySyncController.shouldAllowHardSeek(
                isExplicitSync = false,
                nowMs = 14_500L,
                lastHardSeekAtMs = 10_000L,
            ),
        )
        // Explicit seek / force_sync bypasses cooldown immediately
        assertTrue(
            PartySyncController.shouldAllowHardSeek(
                isExplicitSync = true,
                nowMs = 10_200L,
                lastHardSeekAtMs = 10_000L,
            ),
        )
    }

    @Test
    fun shouldExitGuestPlayerOnlyWhenGuestInPlayerReceivesMediaCleared() {
        assertTrue(
            PartySyncController.shouldExitGuestPlayer(
                isHost = false,
                isPlayerOpen = true,
                media = null,
                noticeKind = "media_cleared",
            ),
        )
        assertFalse(
            PartySyncController.shouldExitGuestPlayer(
                isHost = true,
                isPlayerOpen = true,
                media = null,
                noticeKind = "media_cleared",
            ),
        )
        assertFalse(
            PartySyncController.shouldExitGuestPlayer(
                isHost = false,
                isPlayerOpen = false,
                media = null,
                noticeKind = "media_cleared",
            ),
        )
        assertFalse(
            PartySyncController.shouldExitGuestPlayer(
                isHost = false,
                isPlayerOpen = true,
                media = PartyMediaState(title = "Active"),
                noticeKind = "media_cleared",
            ),
        )
        assertFalse(
            PartySyncController.shouldExitGuestPlayer(
                isHost = false,
                isPlayerOpen = true,
                media = null,
                noticeKind = "peer_left",
            ),
        )
    }

    @Test
    fun guestSyncActionLabelShowsReturnToStreamOutsidePlayerAndSyncToHostInside() {
        assertNull(PartySyncController.guestSyncActionLabel(isPlayerOpen = false, hasMedia = false))
        assertNull(PartySyncController.guestSyncActionLabel(isPlayerOpen = true, hasMedia = false))
        assertEquals("Return to Stream", PartySyncController.guestSyncActionLabel(isPlayerOpen = false, hasMedia = true))
        assertEquals("Sync to Host", PartySyncController.guestSyncActionLabel(isPlayerOpen = true, hasMedia = true))
    }

    @Test
    fun reconcilesSelfEchoOnlyWhenNoOpsPendingAndPlayStateDiverges() {
        assertFalse(PartySyncController.shouldReconcileSelfEcho(hasPendingOps = true, localPlaying = true, remotePlaying = false))
        assertFalse(PartySyncController.shouldReconcileSelfEcho(hasPendingOps = false, localPlaying = false, remotePlaying = false))
        assertTrue(PartySyncController.shouldReconcileSelfEcho(hasPendingOps = false, localPlaying = true, remotePlaying = false))
        assertTrue(PartySyncController.shouldReconcileSelfEcho(hasPendingOps = false, localPlaying = false, remotePlaying = true))
    }
}
