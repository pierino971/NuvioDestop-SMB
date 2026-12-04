package com.nuvio.app.features.cast

/**
 * Rewrites HLS (`.m3u8`) playlists so relative segment/key/variant URIs point back through
 * the session LAN relay (preserving custom headers / Tailscale / local access for receivers).
 */
internal object CastHlsRewriter {
    private val uriAttrPattern = Regex("""URI="([^"]+)"""")

    fun rewritePlaylist(
        playlist: String,
        playlistUrl: String,
        rewriteUri: (resolvedUrl: String) -> String,
    ): String {
        val lines = playlist.replace("\r\n", "\n").split('\n')
        return buildString(playlist.length + 256) {
            lines.forEachIndexed { idx, line ->
                val trimmed = line.trim()
                val rewrittenLine = when {
                    trimmed.isEmpty() -> line
                    trimmed.startsWith("#") -> {
                        if (trimmed.contains("URI=\"")) {
                            uriAttrPattern.replace(line) { match ->
                                val rawUri = match.groupValues[1]
                                val resolved = resolveUrl(playlistUrl, rawUri)
                                """URI="${rewriteUri(resolved)}""""
                            }
                        } else {
                            line
                        }
                    }
                    else -> {
                        val resolved = resolveUrl(playlistUrl, trimmed)
                        rewriteUri(resolved)
                    }
                }
                append(rewrittenLine)
                if (idx < lines.lastIndex) append('\n')
            }
        }
    }

    internal fun resolveUrl(baseUrl: String, reference: String): String {
        val ref = reference.trim()
        if (ref.startsWith("http://", ignoreCase = true) || ref.startsWith("https://", ignoreCase = true)) {
            return ref
        }
        val schemeEnd = baseUrl.indexOf("://")
        if (schemeEnd < 0) return ref
        val authorityStart = schemeEnd + 3
        val pathStart = baseUrl.indexOf('/', authorityStart)
        val origin = if (pathStart >= 0) baseUrl.substring(0, pathStart) else baseUrl

        if (ref.startsWith("//")) {
            val scheme = baseUrl.substring(0, schemeEnd)
            return "$scheme:$ref"
        }
        if (ref.startsWith("/")) {
            return "$origin$ref"
        }
        val baseWithoutQuery = baseUrl.substringBefore('?').substringBefore('#')
        val lastSlash = baseWithoutQuery.lastIndexOf('/')
        val baseDir = if (lastSlash >= authorityStart) {
            baseWithoutQuery.substring(0, lastSlash + 1)
        } else {
            "$origin/"
        }
        return normalizeRelativeSegments(baseDir + ref)
    }

    private fun normalizeRelativeSegments(url: String): String {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd < 0) return url
        val pathStart = url.indexOf('/', schemeEnd + 3)
        if (pathStart < 0) return url
        val origin = url.substring(0, pathStart)
        val rest = url.substring(pathStart)
        val queryIdx = rest.indexOfAny(charArrayOf('?', '#'))
        val pathPart = if (queryIdx >= 0) rest.substring(0, queryIdx) else rest
        val suffix = if (queryIdx >= 0) rest.substring(queryIdx) else ""

        val resolved = ArrayDeque<String>()
        for (segment in pathPart.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (resolved.isNotEmpty()) resolved.removeLast()
                else -> resolved.addLast(segment)
            }
        }
        val cleanPath = "/" + resolved.joinToString("/")
        return origin + cleanPath + suffix
    }
}
