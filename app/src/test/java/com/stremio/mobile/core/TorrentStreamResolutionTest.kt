package com.stremio.mobile.core

import com.stremio.core.models.Player
import com.stremio.core.types.addon.ResourcePath
import com.stremio.core.types.addon.ResourceRequest
import com.stremio.core.types.resource.Stream
import com.stremio.core.types.resource.StreamBehaviorHints
import com.stremio.core.types.resource.StreamDeepLinks
import com.stremio.mobile.player.ExoStreamPlayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TorrentStreamResolutionTest {

    @Test
    fun `normalizeTrackerUrls strips tracker prefix filters dht and deduplicates`() {
        val raw = listOf(
            " dht:abc123 ",
            "tracker:udp://tracker.opentrackr.org:1337/announce",
            "https://tracker.example.com/announce",
            "UDP://tracker.opentrackr.org:1337/announce",
            "tracker:udp://tracker.opentrackr.org:1337/announce",
            "   ",
            "tracker:",
        )

        val normalized = StremioCore.normalizeTrackerUrls(raw)
        assertEquals(
            listOf(
                "udp://tracker.opentrackr.org:1337/announce",
                "https://tracker.example.com/announce",
                "UDP://tracker.opentrackr.org:1337/announce",
            ),
            normalized,
        )
    }

    @Test
    fun `buildTorrentStreamUrl encodes trackers and filters with lowercase infoHash`() {
        val url = StremioCore.buildTorrentStreamUrl(
            baseUrl = "http://127.0.0.1:11470/",
            infoHash = "ABCDEF0123456789ABCDEF0123456789ABCDEF01",
            fileIndex = null,
            announce = listOf(
                "tracker:udp://tracker.opentrackr.org:1337/announce",
                "dht:deadbeef",
            ),
            fileMustInclude = listOf("S01E02", "1080p"),
        )

        assertEquals(
            "http://127.0.0.1:11470/abcdef0123456789abcdef0123456789abcdef01/-1" +
                "?tr=udp%3A%2F%2Ftracker.opentrackr.org%3A1337%2Fannounce&f=S01E02&f=1080p",
            url,
        )
    }

    @Test
    fun `enrichLocalTorrentUrl preserves resolved fileIdx appends missing params and leaves remote URLs alone`() {
        val tramvai = Stream.Tramvai(
            infoHash = "abcdef0123456789abcdef0123456789abcdef01",
            fileIdx = null,
            announce = listOf(
                "tracker:udp://tracker1.example:1337/announce",
                "udp://tracker2.example:6969/announce",
            ),
            fileMustInclude = listOf("S01E02", "x265"),
        )
        val stream = Stream(
            source = Stream.Source.Tramvai(tramvai),
            behaviorHints = StreamBehaviorHints(notWebReady = false),
            deepLinks = StreamDeepLinks(
                player = "",
                externalPlayer = StreamDeepLinks.ExternalPlayerLink(),
            ),
        )

        val converted = "http://127.0.0.1:11470/abcdef0123456789abcdef0123456789abcdef01/4" +
            "?tr=udp%3A%2F%2Ftracker1.example%3A1337%2Fannounce"
        val enriched = StremioCore.enrichLocalTorrentUrl(converted, stream)

        assertEquals(
            "http://127.0.0.1:11470/abcdef0123456789abcdef0123456789abcdef01/4" +
                "?tr=udp%3A%2F%2Ftracker1.example%3A1337%2Fannounce" +
                "&tr=udp%3A%2F%2Ftracker2.example%3A6969%2Fannounce" +
                "&f=S01E02&f=x265",
            enriched,
        )

        val remote = "https://cdn.debrid.example/movie.mkv"
        assertEquals(remote, StremioCore.enrichLocalTorrentUrl(remote, stream))
    }

    @Test
    fun `buildCreateMagnetPayloadJson serializes infoHash trackers filters and guessFileIdx`() {
        val torrent = Stream.Tramvai(
            infoHash = "ABCDEF0123456789ABCDEF0123456789ABCDEF01",
            fileIdx = null,
            announce = listOf("udp://one:1337/a\"b", "udp://two:80/announce"),
            fileMustInclude = listOf("Episode 01"),
        )

        val json = StremioCore.buildCreateMagnetPayloadJson(torrent)
        assertTrue(json.contains(""""infoHash":"abcdef0123456789abcdef0123456789abcdef01""""))
        assertTrue(json.contains(""""sources":["udp://one:1337/a\"b","udp://two:80/announce"]"""))
        assertTrue(json.contains(""""fileMustInclude":["Episode 01"]"""))
        assertTrue(json.contains(""""guessFileIdx":true"""))
    }

    @Test
    fun `sanitizeBtTimeoutMs converts legacy seconds to milliseconds and preserves valid ms`() {
        assertEquals(10_000L, StremioCore.sanitizeBtTimeoutMs(0L, 10_000L))
        assertEquals(10_000L, StremioCore.sanitizeBtTimeoutMs(-5L, 10_000L))
        assertEquals(10_000L, StremioCore.sanitizeBtTimeoutMs(10L, 10_000L))
        assertEquals(20_000L, StremioCore.sanitizeBtTimeoutMs(20L, 20_000L))
        assertEquals(15_000L, StremioCore.sanitizeBtTimeoutMs(15_000L, 10_000L))
    }

    @Test
    fun `default public trackers populate torrent stream url when stream has no announce list`() {
        assertTrue(StremioCore.DEFAULT_PUBLIC_TRACKERS.isNotEmpty())
        val url = StremioCore.buildTorrentStreamUrl(
            baseUrl = "http://127.0.0.1:11470",
            infoHash = "abcdef0123456789abcdef0123456789abcdef01",
            fileIndex = 0,
            announce = StremioCore.DEFAULT_PUBLIC_TRACKERS,
        )
        assertTrue(url.contains("tr=udp%3A%2F%2Ftracker.opentrackr.org%3A1337%2Fannounce"))
    }

    @Test
    fun `selectedMatchesCoreStream matches normalized torrent identity and rejects mismatched fileIdx or episode`() {
        val req1 = ResourceRequest(
            base = "https://addon.example",
            path = ResourcePath(resource = "stream", type = "series", id = "tt123456:1:1"),
        )
        val req2 = ResourceRequest(
            base = "https://addon.example",
            path = ResourcePath(resource = "stream", type = "series", id = "tt123456:1:2"),
        )
        val streamOption1 = Stream(
            name = "Torrentio 1080p",
            description = "Example S01E01",
            source = Stream.Source.Tramvai(
                Stream.Tramvai(
                    infoHash = "ABCDEF0123456789ABCDEF0123456789ABCDEF01",
                    fileIdx = 1,
                ),
            ),
            behaviorHints = StreamBehaviorHints(notWebReady = false),
            deepLinks = StreamDeepLinks(player = "", externalPlayer = StreamDeepLinks.ExternalPlayerLink()),
        )
        val selectedFromCore = Stream(
            name = null,
            description = null,
            source = Stream.Source.Tramvai(
                Stream.Tramvai(
                    infoHash = "abcdef0123456789abcdef0123456789abcdef01",
                    fileIdx = 1,
                ),
            ),
            behaviorHints = StreamBehaviorHints(notWebReady = false),
            deepLinks = StreamDeepLinks(player = "", externalPlayer = StreamDeepLinks.ExternalPlayerLink()),
        )
        val option = CoreStream(
            stream = streamOption1,
            streamRequest = req1,
            metaRequest = null,
            addonTitle = "Torrentio",
        )
        val matchingSelected = Player.Selected(
            stream = selectedFromCore,
            streamRequest = req1,
            metaRequest = null,
            subtitlesPath = null,
        )
        assertTrue(StremioCore.selectedMatchesCoreStream(matchingSelected, option))

        val differentFileSelected = Player.Selected(
            stream = selectedFromCore.copy(
                source = Stream.Source.Tramvai(
                    Stream.Tramvai(
                        infoHash = "abcdef0123456789abcdef0123456789abcdef01",
                        fileIdx = 2,
                    ),
                ),
            ),
            streamRequest = req1,
            metaRequest = null,
            subtitlesPath = null,
        )
        assertFalse(StremioCore.selectedMatchesCoreStream(differentFileSelected, option))

        val differentEpisodeSelected = Player.Selected(
            stream = selectedFromCore,
            streamRequest = req2,
            metaRequest = null,
            subtitlesPath = null,
        )
        assertFalse(StremioCore.selectedMatchesCoreStream(differentEpisodeSelected, option))
    }

    @Test
    fun `isLocalStreamingServerUri identifies local playback URIs and excludes downloads or remote URLs`() {
        assertTrue(ExoStreamPlayer.isLocalStreamingServerUri("http://127.0.0.1:11470/abcdef0123456789abcdef0123456789abcdef01/0?tr=udp%3A%2F%2Ftracker"))
        assertTrue(ExoStreamPlayer.isLocalStreamingServerUri("http://localhost:11470/abcdef0123456789abcdef0123456789abcdef01/-1"))
        assertFalse(ExoStreamPlayer.isLocalStreamingServerUri("http://127.0.0.1:11470/abcdef0123456789abcdef0123456789abcdef01/0?download=1"))
        assertFalse(ExoStreamPlayer.isLocalStreamingServerUri("https://cdn.example.com/movie.mkv"))
        assertFalse(ExoStreamPlayer.isLocalStreamingServerUri("file:///storage/emulated/0/movie.mkv"))
    }
}
