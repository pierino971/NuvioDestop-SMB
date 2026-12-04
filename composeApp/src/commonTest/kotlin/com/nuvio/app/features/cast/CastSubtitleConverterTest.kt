package com.nuvio.app.features.cast

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CastSubtitleConverterTest {
    @Test
    fun convertsSrtToWebVtt() {
        val srt = """
            1
            00:00:01,250 --> 00:00:03,500
            Hello, world!

            2
            00:01:05,000 --> 00:01:07,750
            Line two
        """.trimIndent()

        val vtt = CastSubtitleConverter.toWebVtt(srt, "https://example.com/sub.srt")
        assertTrue(vtt.startsWith("WEBVTT\n\n"))
        assertTrue(vtt.contains("00:00:01.250 --> 00:00:03.500"))
        assertTrue(vtt.contains("Hello, world!"))
        assertTrue(vtt.contains("00:01:05.000 --> 00:01:07.750"))
    }

    @Test
    fun passesThroughNormalizedWebVtt() {
        val input = "\uFEFFWEBVTT\r\n\r\n00:00:01.000 --> 00:00:02.000\r\nHi\r\n"
        val out = CastSubtitleConverter.toWebVtt(input, "https://example.com/sub.vtt")
        assertEquals("WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHi\n", out)
    }
}
