package com.nuvio.app.features.cast

import com.nuvio.app.features.autosync.SubtitleCharsetDetector
import com.nuvio.app.features.player.PlayerSubtitleCueParser

/**
 * Decodes subtitle payloads using [SubtitleCharsetDetector] and normalizes them to WebVTT
 * so Chromecast (`text/vtt`) and DLNA renderers can display any SRT/ASS/TTML track.
 */
internal object CastSubtitleConverter {
    fun toWebVtt(bytes: ByteArray, sourceUrl: String, languageHint: String? = null): String {
        val text = SubtitleCharsetDetector.decode(bytes, languageHint = languageHint)
        return toWebVtt(text, sourceUrl)
    }

    fun toWebVtt(rawText: String, sourceUrl: String): String {
        val cleaned = rawText
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
        if (cleaned.trimStart().startsWith("WEBVTT", ignoreCase = true)) {
            return cleaned
        }
        val cues = PlayerSubtitleCueParser.parse(cleaned, sourceUrl)
        if (cues.isEmpty()) {
            return "WEBVTT\n\n"
        }
        return buildString(cleaned.length + 32) {
            append("WEBVTT\n\n")
            cues.forEach { cue ->
                append(formatTimestamp(cue.startTimeMs))
                append(" --> ")
                append(formatTimestamp(cue.endTimeMs.coerceAtLeast(cue.startTimeMs + 500L)))
                append('\n')
                append(cue.text.trim())
                append("\n\n")
            }
        }
    }

    internal fun formatTimestamp(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val hours = safe / 3_600_000L
        val minutes = (safe % 3_600_000L) / 60_000L
        val seconds = (safe % 60_000L) / 1_000L
        val millis = safe % 1_000L
        return "${hours.toString().padStart(2, '0')}:" +
            "${minutes.toString().padStart(2, '0')}:" +
            "${seconds.toString().padStart(2, '0')}." +
            millis.toString().padStart(3, '0')
    }
}
