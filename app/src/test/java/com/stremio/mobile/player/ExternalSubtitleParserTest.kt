package com.stremio.mobile.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class ExternalSubtitleParserTest {

    @Test
    fun parsesSrtAndReturnsCuesForTimestamps() {
        val srt = """
            1
            00:00:01,000 --> 00:00:03,000
            Hello world!

            2
            00:00:05,500 --> 00:00:08,000
            Second line
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val parsed = ExternalSubtitleParser.parseBytes(srt, "https://subs.example/movie.srt")
        assertNotNull(parsed)
        val subtitle = parsed!!
        assertEquals(0, subtitle.getCues(500_000L).size)
        val activeCues = subtitle.getCues(1_500_000L)
        assertEquals(1, activeCues.size)
        assertEquals("Hello world!", activeCues[0].text.toString())
        assertEquals(0, subtitle.getCues(4_000_000L).size)
        assertEquals("Second line", subtitle.getCues(6_000_000L)[0].text.toString())
    }

    @Test
    fun parsesWebVttWithUtf8Bom() {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val vtt = """
            WEBVTT

            00:00:02.000 --> 00:00:04.500
            Opening line
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val parsed = ExternalSubtitleParser.parseBytes(bom + vtt, "https://subs.example/en.vtt")
        assertNotNull(parsed)
        val cues = parsed!!.getCues(3_000_000L)
        assertEquals(1, cues.size)
        assertTrue(cues[0].text.toString().contains("Opening line"))
    }

    @Test
    fun parsesAssSubtitleEvents() {
        val ass = """
            [Script Info]
            Title: Sample
            ScriptType: v4.00+

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:10.00,0:00:12.50,Default,,0,0,0,,Line from ASS
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val parsed = ExternalSubtitleParser.parseBytes(ass, "https://subs.example/en.ass")
        assertNotNull(parsed)
        val cues = parsed!!.getCues(11_000_000L)
        assertEquals(1, cues.size)
        assertEquals("Line from ASS", cues[0].text.toString())
    }

    @Test
    fun returnsNullOnEmptyOrInvalidSubtitleData() {
        assertNull(ExternalSubtitleParser.parseBytes(ByteArray(0), "https://subs.example/empty.srt"))
        assertNull(ExternalSubtitleParser.parseBytes("not a subtitle".toByteArray(), "https://subs.example/bad.srt"))
    }

    @Test
    fun languageCatalogNormalizesUnderscoresAndHandlesUnknownTags() {
        assertEquals("eng", LanguageCatalog.toCode("en_US"))
        assertEquals("pob", LanguageCatalog.toCode("pt_BR"))
        assertTrue(LanguageCatalog.matches("en_US", "eng"))
        assertFalse(LanguageCatalog.matches("en", "fr"))
        assertNull(LanguageCatalog.toCode("123-456"))
        assertNull(LanguageCatalog.toCode("xx-yy"))
    }
}
