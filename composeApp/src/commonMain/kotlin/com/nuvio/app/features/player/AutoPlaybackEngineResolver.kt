package com.nuvio.app.features.player

/**
 * Mirrors NuvioTV's `resolveAutoInternalPlayerEngine()`: anime goes to libmpv, everything else to
 * ExoPlayer, HDR/Dolby Vision takes precedence over anime.
 *
 * Also proactively routes legacy ExoPlayer-incompatible containers/codecs (`.avi`, `.divx`,
 * Xvid/DivX) straight to libmpv when either Auto mode is active or ExoPlayer is selected with
 * [autoSwitchPlaybackEngineOnError] enabled, avoiding a 1-frame ExoPlayer failure glitch.
 */
internal fun resolveAutoPlaybackEngine(
    playbackEngineSetting: AndroidPlaybackEngine,
    videoId: String?,
    streamFilename: String?,
    streamName: String?,
    streamDescription: String?,
    contentTitle: String?,
    genres: List<String>,
    country: String?,
    sourceUrl: String? = null,
    autoSwitchPlaybackEngineOnError: Boolean = false,
): AndroidPlaybackEngine? {
    if (playbackEngineSetting == AndroidPlaybackEngine.Libmpv) return null

    if (
        (playbackEngineSetting == AndroidPlaybackEngine.Auto ||
            (playbackEngineSetting == AndroidPlaybackEngine.ExoPlayer && autoSwitchPlaybackEngineOnError)) &&
        isExoIncompatibleLegacyVideo(
            streamFilename = streamFilename,
            sourceUrl = sourceUrl,
            streamName = streamName,
            streamDescription = streamDescription,
        )
    ) {
        return AndroidPlaybackEngine.Libmpv
    }

    if (playbackEngineSetting != AndroidPlaybackEngine.Auto) return null

    val streamMetadataText = buildString {
        streamFilename?.let { appendLine(it) }
        streamName?.let { appendLine(it) }
        streamDescription?.let { appendLine(it) }
        append(contentTitle.orEmpty())
    }

    // HDR / Dolby Vision takes precedence: libmpv would improperly tonemap it to SDR.
    if (HDR_OR_DOLBY_VISION_REGEX.containsMatchIn(streamMetadataText)) {
        return AndroidPlaybackEngine.ExoPlayer
    }

    val hasAnimeId = videoId?.startsWith("kitsu:") == true ||
        videoId?.startsWith("mal:") == true ||
        videoId?.startsWith("anilist:") == true
    if (hasAnimeId) return AndroidPlaybackEngine.Libmpv

    if (genres.any { it.equals("anime", ignoreCase = true) }) {
        return AndroidPlaybackEngine.Libmpv
    }

    val isAnimationFromJapan = genres.any { it.equals("animation", ignoreCase = true) } &&
        isJapan(country)
    if (isAnimationFromJapan) return AndroidPlaybackEngine.Libmpv

    return AndroidPlaybackEngine.ExoPlayer
}

internal fun isExoIncompatibleLegacyVideo(
    streamFilename: String?,
    sourceUrl: String? = null,
    streamName: String? = null,
    streamDescription: String? = null,
): Boolean {
    val fileCandidates = listOfNotNull(
        streamFilename?.trim()?.takeIf { it.isNotEmpty() },
        sourceFilenameFromUrl(sourceUrl)?.let(::decodeUrlPercentEncoding),
    )
    if (fileCandidates.any { name ->
            val ext = name.substringAfterLast('.', "").lowercase()
            ext == "avi" || ext == "divx"
        }
    ) {
        return true
    }
    val text = buildString {
        fileCandidates.forEach { appendLine(it) }
        streamName?.let { appendLine(it) }
        streamDescription?.let { appendLine(it) }
    }
    return text.isNotBlank() && (
        LEGACY_EXO_INCOMPATIBLE_EXT_REGEX.containsMatchIn(text) ||
            LEGACY_EXO_INCOMPATIBLE_CODEC_REGEX.containsMatchIn(text)
        )
}

private val HDR_OR_DOLBY_VISION_REGEX = Regex("""(?i)\b(hdr|hdr10\+?|dv|dolby\s*vision)\b""")
private val LEGACY_EXO_INCOMPATIBLE_EXT_REGEX = Regex("""(?i)\.(avi|divx)(?=$|[\s?#"'\]\)\}])""")
private val LEGACY_EXO_INCOMPATIBLE_CODEC_REGEX = Regex("""(?i)(?:^|[\s._\-\[(/])(xvid|divx)(?=$|[\s._\-\])/,])""")

// TMDB enrichment rewrites `country` as comma-joined ISO codes ("US, GB"), addon metadata as
// full names ("Japan") — match whole comma-separated tokens.
private fun isJapan(country: String?): Boolean =
    country?.split(',')?.any { token ->
        val value = token.trim()
        value.equals("japan", ignoreCase = true) || value.equals("jp", ignoreCase = true)
    } == true

private fun decodeUrlPercentEncoding(raw: String): String {
    if ('%' !in raw) return raw
    val bytes = ByteArray(raw.length)
    var outLen = 0
    var i = 0
    while (i < raw.length) {
        if (raw[i] == '%' && i + 2 < raw.length) {
            val hi = raw[i + 1].digitToIntOrNull(16)
            val lo = raw[i + 2].digitToIntOrNull(16)
            if (hi != null && lo != null) {
                bytes[outLen++] = ((hi shl 4) or lo).toByte()
                i += 3
                continue
            }
        }
        val ch = raw[i]
        if (ch.code < 0x80) {
            bytes[outLen++] = ch.code.toByte()
        } else {
            val encoded = ch.toString().encodeToByteArray()
            if (outLen + encoded.size > bytes.size) return raw
            encoded.copyInto(bytes, outLen)
            outLen += encoded.size
        }
        i++
    }
    return bytes.decodeToString(0, outLen)
}
