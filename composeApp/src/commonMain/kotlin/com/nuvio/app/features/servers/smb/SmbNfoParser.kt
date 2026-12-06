package com.nuvio.app.features.servers.smb

import kotlinx.serialization.Serializable

@Serializable
internal data class ParsedNfoMetadata(
    val title: String? = null,
    val originalTitle: String? = null,
    val year: Int? = null,
    val releaseDate: String? = null,
    val overview: String? = null,
    val rating: Double? = null,
    val ageRating: String? = null,
    val runtimeMinutes: Int? = null,
    val genres: List<String> = emptyList(),
    val directors: List<String> = emptyList(),
    val writers: List<String> = emptyList(),
    val cast: List<SmbPersonInfo> = emptyList(),
    val externalIds: SmbExternalIds = SmbExternalIds(),
    val season: Int? = null,
    val episode: Int? = null,
)

internal object SmbNfoParser {
    private val IMDB_ID = Regex("""\b(tt\d{5,10})\b""", RegexOption.IGNORE_CASE)
    private val TMDB_URL = Regex("""themoviedb\.org/(?:movie|tv)/(\d+)""", RegexOption.IGNORE_CASE)
    private val TVDB_URL = Regex("""thetvdb\.com/(?:[^\s"<>]*?id=|series/|movies/)(\d+)""", RegexOption.IGNORE_CASE)
    private val UNIQUE_ID_TAG = Regex(
        """<uniqueid\b([^>]*)>(.*?)</uniqueid>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val TYPE_ATTR = Regex("""type\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val ACTOR_BLOCK = Regex(
        """<actor\b[^>]*>(.*?)</actor>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val RATING_BLOCK = Regex(
        """<rating\b[^>]*>(.*?)</rating>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val DIGITS = Regex("""\d+""")
    private val CDATA_BLOCK = Regex("""<!\[CDATA\[(.*?)]]>""", RegexOption.DOT_MATCHES_ALL)
    private val XML_ENTITY = Regex("""&(?:(amp|lt|gt|quot|apos)|#x([0-9a-fA-F]+)|#(\d+));""")
    private val TAG_REGEXES: Map<String, Regex> = listOf(
        "imdbid", "imdb", "id", "tmdbid", "tmdb", "tvdbid", "tvdb",
        "title", "originaltitle", "premiered", "aired", "releasedate",
        "year", "plot", "outline", "mpaa", "runtime",
        "genre", "director", "credits", "writer",
        "name", "role", "thumb",
        "season", "episode", "value", "rating",
    ).associateWith(::buildTagRegex)

    fun parse(rawText: String): ParsedNfoMetadata {
        val text = rawText.trim()
        if (text.isEmpty()) return ParsedNfoMetadata()

        var imdbId: String? = null
        var tmdbId: Long? = null
        var tvdbId: Long? = null

        UNIQUE_ID_TAG.findAll(text).forEach { match ->
            val attrs = match.groupValues[1]
            val value = cleanTagValue(match.groupValues[2])
            if (value.isEmpty()) return@forEach
            val type = TYPE_ATTR.find(attrs)?.groupValues?.get(1)?.trim()?.lowercase()
            when (type) {
                "imdb" -> if (imdbId == null && value.startsWith("tt", ignoreCase = true)) {
                    imdbId = value.lowercase()
                }
                "tmdb", "themoviedb" -> if (tmdbId == null) {
                    tmdbId = value.toLongOrNull()?.takeIf { it > 0L }
                }
                "tvdb", "thetvdb" -> if (tvdbId == null) {
                    tvdbId = value.toLongOrNull()?.takeIf { it > 0L }
                }
            }
        }

        if (imdbId == null) {
            val tagImdb = firstTag(text, "imdbid") ?: firstTag(text, "imdb") ?: firstTag(text, "id")
            imdbId = tagImdb?.let { IMDB_ID.find(it)?.groupValues?.get(1)?.lowercase() }
                ?: IMDB_ID.find(text)?.groupValues?.get(1)?.lowercase()
        }
        if (tmdbId == null) {
            tmdbId = (firstTag(text, "tmdbid") ?: firstTag(text, "tmdb"))
                ?.toLongOrNull()
                ?.takeIf { it > 0L }
                ?: TMDB_URL.find(text)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0L }
        }
        if (tvdbId == null) {
            tvdbId = (firstTag(text, "tvdbid") ?: firstTag(text, "tvdb"))
                ?.toLongOrNull()
                ?.takeIf { it > 0L }
                ?: TVDB_URL.find(text)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0L }
        }

        // Plain-URL NFO (no XML tags) only carries external IDs.
        if (!text.contains('<')) {
            return ParsedNfoMetadata(
                externalIds = SmbExternalIds(imdb = imdbId, tmdb = tmdbId, tvdb = tvdbId),
            )
        }

        val title = firstTag(text, "title")
        val originalTitle = firstTag(text, "originaltitle")
        val releaseDate = firstTag(text, "premiered")
            ?: firstTag(text, "aired")
            ?: firstTag(text, "releasedate")
        val year = firstTag(text, "year")?.toIntOrNull()?.takeIf { it in 1880..2100 }
            ?: releaseDate?.take(4)?.toIntOrNull()?.takeIf { it in 1880..2100 }
        val overview = firstTag(text, "plot") ?: firstTag(text, "outline")
        val rating = extractRating(text)
        val ageRating = firstTag(text, "mpaa")
        val runtimeMinutes = firstTag(text, "runtime")
            ?.let { DIGITS.find(it)?.value?.toIntOrNull() }
            ?.takeIf { it > 0 }
        val genres = allTags(text, "genre")
            .flatMap { it.split('/').map(String::trim) }
            .filter { it.isNotEmpty() }
            .distinct()
        val directors = allTags(text, "director").distinct()
        val writers = (allTags(text, "credits") + allTags(text, "writer")).distinct()
        val cast = ACTOR_BLOCK.findAll(text).mapNotNull { match ->
            val block = match.groupValues[1]
            val name = firstTag(block, "name") ?: return@mapNotNull null
            val role = firstTag(block, "role")
            val thumb = firstTag(block, "thumb")?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            SmbPersonInfo(name = name, role = role, photo = thumb)
        }.take(20).toList()

        val season = firstTag(text, "season")?.toIntOrNull()?.takeIf { it >= 0 }
        val episode = firstTag(text, "episode")?.toIntOrNull()?.takeIf { it >= 0 }

        return ParsedNfoMetadata(
            title = title,
            originalTitle = originalTitle,
            year = year,
            releaseDate = releaseDate?.take(10),
            overview = overview,
            rating = rating,
            ageRating = ageRating,
            runtimeMinutes = runtimeMinutes,
            genres = genres,
            directors = directors,
            writers = writers,
            cast = cast,
            externalIds = SmbExternalIds(imdb = imdbId, tmdb = tmdbId, tvdb = tvdbId),
            season = season,
            episode = episode,
        )
    }

    private fun extractRating(text: String): Double? {
        // Kodi v18+ <ratings><rating ...><value>8.7</value></rating></ratings>
        RATING_BLOCK.findAll(text).forEach { match ->
            val block = match.groupValues[1]
            val value = firstTag(block, "value")?.toDoubleOrNull()?.takeIf { it > 0.0 && it <= 10.0 }
            if (value != null) return value
        }
        // Legacy <rating>8.7</rating>
        return firstTag(text, "rating")?.toDoubleOrNull()?.takeIf { it > 0.0 && it <= 10.0 }
    }

    private fun buildTagRegex(tagName: String): Regex = Regex(
        """<$tagName(?:\s[^>]*)?>(.*?)</$tagName>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )

    private fun tagRegex(tagName: String): Regex = TAG_REGEXES[tagName] ?: buildTagRegex(tagName)

    private fun firstTag(xml: String, tagName: String): String? =
        tagRegex(tagName).find(xml)?.groupValues?.get(1)?.let(::cleanTagValue)?.takeIf { it.isNotEmpty() }

    private fun allTags(xml: String, tagName: String): List<String> =
        tagRegex(tagName).findAll(xml)
            .map { cleanTagValue(it.groupValues[1]) }
            .filter { it.isNotEmpty() }
            .toList()

    private fun cleanTagValue(raw: String): String {
        val stripped = raw.trim()
        if (stripped.isEmpty()) return ""
        if ("<![CDATA[" !in stripped) return unescapeXml(stripped)
        val sb = StringBuilder(stripped.length)
        var cursor = 0
        for (match in CDATA_BLOCK.findAll(stripped)) {
            if (match.range.first > cursor) {
                sb.append(unescapeXml(stripped.substring(cursor, match.range.first)))
            }
            sb.append(match.groupValues[1])
            cursor = match.range.last + 1
        }
        if (cursor < stripped.length) {
            sb.append(unescapeXml(stripped.substring(cursor)))
        }
        return sb.toString().trim()
    }

    internal fun unescapeXml(text: String): String {
        if ('&' !in text) return text
        return XML_ENTITY.replace(text) { match ->
            when {
                match.groupValues[1].isNotEmpty() -> when (match.groupValues[1]) {
                    "amp" -> "&"
                    "lt" -> "<"
                    "gt" -> ">"
                    "quot" -> "\""
                    "apos" -> "'"
                    else -> match.value
                }
                match.groupValues[2].isNotEmpty() ->
                    match.groupValues[2].toIntOrNull(16)?.let(::codePointToString) ?: match.value
                match.groupValues[3].isNotEmpty() ->
                    match.groupValues[3].toIntOrNull()?.let(::codePointToString) ?: match.value
                else -> match.value
            }
        }
    }

    private fun codePointToString(codePoint: Int): String? = when {
        codePoint in 0x0001..0xD7FF || codePoint in 0xE000..0xFFFF -> codePoint.toChar().toString()
        codePoint in 0x10000..0x10FFFF -> {
            val offset = codePoint - 0x10000
            val high = (0xD800 + (offset ushr 10)).toChar()
            val low = (0xDC00 + (offset and 0x3FF)).toChar()
            "$high$low"
        }
        else -> null
    }
}
