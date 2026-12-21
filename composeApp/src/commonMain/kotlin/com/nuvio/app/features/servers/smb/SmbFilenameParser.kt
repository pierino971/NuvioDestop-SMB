package com.nuvio.app.features.servers.smb

import com.nuvio.app.features.servers.ServerMediaKind

internal data class SmbMediaQuality(
    val container: String,
    val resolution: String? = null,
    val hdr: String? = null,
    val source: String? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val edition: String? = null,
)

internal data class ParsedSmbMedia(
    val isEpisode: Boolean,
    val title: String,
    val year: Int? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val endEpisode: Int? = null,
    val episodeTitle: String? = null,
    val airDate: String? = null,
    val externalIds: SmbExternalIds = SmbExternalIds(),
    val quality: SmbMediaQuality,
)

internal object SmbFilenameParser {
    val VIDEO_EXTENSIONS = setOf(
        "mkv", "mp4", "m4v", "avi", "mov", "wmv", "ts", "m2ts",
        "mpg", "mpeg", "webm", "flv", "ogm", "vob", "3gp", "divx",
    )

    val SUBTITLE_EXTENSIONS = setOf("srt", "ass", "ssa", "vtt", "sub", "smi")

    val IGNORED_DIR_NAMES = setOf(
        ".recycle", "#recycle", "#snapshot", "@eadir", "@recycle", "@recently-snapshot",
        "\$recycle.bin", "recycler", "recycled", "lost+found", "system volume information",
        ".trash", ".trashes", ".appledouble", ".ds_store", ".snapshots", "@snapshot",
        "extras", "extra", "featurettes", "featurette", "trailers", "trailer", "behind the scenes",
        "behindthescenes", "deleted scenes", "deletedscenes", "interviews", "scenes", "shorts",
        "bonus", "bonus features", "special features", "making of", "outtakes", "bloopers", "gag reel",
        "sample", "samples",
        "bdmv", "certificate", "subs", "subtitles", "subtitle", "extrafanart", "extrathumbs",
        "thumb", "thumbs", "thumbnails",
    )

    val SUBTITLE_DIR_NAMES = setOf("subs", "subtitles", "subtitle")

    private val TMDB_TAG = Regex("""[\[{]\s*tmdb(?:id)?[-=:\s]+(\d+)\s*[\]}]""", RegexOption.IGNORE_CASE)
    private val IMDB_TAG = Regex("""(?:^|[\[{(\s._-])(?:imdb[-=:\s]+)?(tt\d{5,10})(?=$|[\]})\s._-])""", RegexOption.IGNORE_CASE)
    private val TVDB_TAG = Regex("""[\[{]\s*tvdb(?:id)?[-=:\s]+(\d+)\s*[\]}]""", RegexOption.IGNORE_CASE)

    private const val SEASON_KEYWORDS =
        """season|series|serie|stagione|stag\.?|st\.?|staffel|saison|temporada|vol\.?|volume|cour"""
    private const val ORDINAL_SEASON_KEYWORDS =
        """season|series|serie|stagione|stag\.?|st\.?|saison|staffel|temporada"""
    private const val ORDINAL_SUFFIX =
        """(?:st|nd|rd|th|[aª°ºo'’′`^.])"""
    private const val ROMAN_NUMERAL_TOKEN =
        """(?:X{1,3}(?:IX|IV|V?I{0,3})|IX|IV|V?I{1,3}|V)"""

    private val SEASON_DIR_REGEX = Regex(
        """^(?:(?:$SEASON_KEYWORDS|s)[\s._-]*0*(\d{1,3})|(?:$SEASON_KEYWORDS)[\s._-]+($ROMAN_NUMERAL_TOKEN))(?=$|[\s._\-(\[])(?![\s._-]*e\d)""",
        RegexOption.IGNORE_CASE,
    )
    private val ORDINAL_SEASON_DIR_REGEX = Regex(
        """^0*(\d{1,2})$ORDINAL_SUFFIX[\s._-]*(?:$ORDINAL_SEASON_KEYWORDS)(?=$|[\s._\-(\[])""",
        RegexOption.IGNORE_CASE,
    )
    private val CARDINAL_SEASON_DIR_REGEX = Regex(
        """^0*(\d{1,2})[\s._-]+(?:$ORDINAL_SEASON_KEYWORDS)(?=$|[\s._\-(\[])""",
        RegexOption.IGNORE_CASE,
    )
    private val SPECIALS_DIR_REGEX = Regex(
        """^(?:specials?|extras?|s00|season[\s._-]*0+)(?:[\s._\-]*(?:\([^)]*\)|\[[^\]]*\]|-\s*.+))?$""",
        RegexOption.IGNORE_CASE,
    )
    private val SHOW_SEASON_RANGE_SUFFIX = Regex(
        """(?:^|[\s._\-(\[:]+)(?:seasons?|stagioni|staffeln|saisons|temporadas?)[\s._-]*\d{1,3}[\s._-]*[-~to&]+[\s._-]*\d{1,3}(?=$|[\s._\-\])(\[{]).*$""",
        RegexOption.IGNORE_CASE,
    )
    private val SHOW_SHORT_SEASON_RANGE_SUFFIX = Regex(
        """(?:^|[\s._\-(\[:]+)s\d{1,3}[\s._-]*[-~][\s._-]*s?\d{1,3}(?=$|[\s._\-\])(\[{]).*$""",
        RegexOption.IGNORE_CASE,
    )
    private val SHOW_COMPLETE_SUFFIX = Regex(
        """(?:^|[\s._\-(\[:]+)(?:complete[\s._-]+(?:series|seasons?|collection)|all[\s._-]+seasons?|serie[\s._-]+completa)(?=$|[\s._\-\])(\[{]).*$""",
        RegexOption.IGNORE_CASE,
    )
    private val SHOW_NAMED_SEASON_SUFFIX = Regex(
        """(?:^|[\s._\-(\[:]+)(?:(?:$SEASON_KEYWORDS)[\s._-]*0*(\d{1,3})|(?:$SEASON_KEYWORDS)[\s._-]+($ROMAN_NUMERAL_TOKEN))(?=$|[\s._\-\])(\[{]).*$""",
        RegexOption.IGNORE_CASE,
    )
    private val SHOW_ORDINAL_SEASON_SUFFIX = Regex(
        """(?:^|[\s._\-(\[:]+)0*(\d{1,2})$ORDINAL_SUFFIX[\s._-]*(?:$ORDINAL_SEASON_KEYWORDS)(?=$|[\s._\-\])(\[{]).*$""",
        RegexOption.IGNORE_CASE,
    )
    private val SHOW_SHORT_SEASON_SUFFIX = Regex(
        """(?:^|[\s._\-(\[:]+)s0*(\d{1,2})(?=$|[\s._\-\])(\[{])(?![\s._-]*e\d).*$""",
        RegexOption.IGNORE_CASE,
    )
    private val SHOW_PART_SEASON_SUFFIX = Regex(
        """(?:^|[\s._\-(\[:]+)(?:part|parte)[\s._-]*(0*\d{1,2}|$ROMAN_NUMERAL_TOKEN)(?=$|[\s._\-\])(\[{]).*$""",
        RegexOption.IGNORE_CASE,
    )
    private val SHOW_SPECIALS_SUFFIX = Regex(
        """(?:^|[\s._\-(\[:]+)(?:specials?|s00)(?=$|[\s._\-\])(\[{]).*$""",
        RegexOption.IGNORE_CASE,
    )

    // Standard S01E02, S01E02E03, S01E02-E04, S01E02-04, S01.E02
    private val SXXEXX_REGEX = Regex(
        """(?i)(?:^|[\s._\-\[(])S(\d{1,3})[\s._-]*E(\d{1,4})(?:\s*(?:[-+]|E)\s*E?(\d{1,4}))?(?=$|[\s._\-\])a-z])""",
    )
    // 1x02, 01x02-03
    private val NXNN_REGEX = Regex(
        """(?i)(?:^|[\s._\-\[(])(\d{1,2})x(\d{1,4})(?:\s*[-+]\s*(?:\d{1,2}x)?(\d{1,4}))?(?=$|[\s._\-\])])""",
    )
    // Episode 02 / Ep 02 / Episodio 02 / Puntata 02 / Folge 02 / Cap. 02 / Capitulo 02 / Kapitel 02 / E02
    private val EP_ONLY_REGEX = Regex(
        """(?i)(?:^|[\s._\-\[(])(?:episodio|puntata|folge|capitulo|cap\.?|kapitel|episode|ep\.?|e)[\s._-]*(\d{1,4})(?:\s*[-+]\s*(?:episodio|puntata|folge|capitulo|cap\.?|kapitel|episode|ep\.?|e)?(\d{1,4}))?(?=$|[\s._\-\])(\[{])""",
    )
    private val EXPLICIT_WORD_EP_ONLY_REGEX = Regex(
        """(?i)(?:^|[\s._\-\[(])(?:episodio|puntata|folge|capitulo|cap\.?|kapitel|episode|ep\.?)[\s._-]*(\d{1,4})(?:\s*[-+]\s*(?:episodio|puntata|folge|capitulo|cap\.?|kapitel|episode|ep\.?)?(\d{1,4}))?(?=$|[\s._\-\])(\[{])""",
    )
    // Leading episode number inside Season folder: "01 - Pilot", "12. Title", or bare "01"
    private val LEADING_EP_REGEX = Regex("""^0*(\d{1,3})(?:\s*[-._]\s*0*(\d{1,3}))?(?:\s*[-._\s]+(.*))?$""")
    // Anime / dashed episode number: "[SubGroup] Show Name - 05 [1080p]"
    private val ANIME_EP_REGEX = Regex("""^(.+?)\s+-\s+0*(\d{1,4})(?:v\d+)?(?:\s*[-~]\s*0*(\d{1,4}))?(?=$|\s|[\[(])""")
    // Date-based episode: 2024-03-15 or 2024.03.15
    private val DATE_EP_REGEX = Regex("""(?:^|[\s._\-\[(])((?:19|20)\d{2})[.\-_](\d{2})[.\-_](\d{2})(?=$|[\s._\-\])])""")

    private val PAREN_YEAR_REGEX = Regex("""[\[(]\s*((?:19|20)\d{2})\s*[\])]""")
    private val BARE_YEAR_REGEX = Regex("""(?:^|[\s._\-])((?:19|20)\d{2})(?=$|[\s._\-\])\[])""")

    private val LEADING_BRACKET_GROUP = Regex("""^(?:\[[^\]]{1,40}\]\s*)+""")
    private val ID_TAG_STRIP = Regex(
        """(?:[\[{]\s*(?:tmdb|imdb|tvdb)(?:id)?[-=:\s]+[^\s\]}]+?\s*[\]}]|[\[{(\s._-]tt\d{5,10}[\]})]?|^tt\d{5,10}(?=$|[\s._-]))""",
        RegexOption.IGNORE_CASE,
    )
    private val BRACKET_TECH_STRIP = Regex("""\[[^\]]*]""")

    // Unambiguous technical release markers safe to cut before bare-year scanning (excludes common title words like "Web", "Cam", "Internal").
    private val STRONG_RELEASE_STOP_TOKEN = Regex(
        """(?i)(?:^|[\s._\-(])(2160p|1080p|1080i|720p|576p|480p|4k|uhd|fhd|bluray|blu-ray|bdrip|brrip|bdremux|remux|web-dl|webdl|webrip|hdtv|pdtv|dvdrip|hdcam|telesync|hdr10\+|hdr10|hdr|hlg|dovi|dolby[\s._-]*vision|x264|x265|h\.?264|h\.?265|hevc|avc|av1|vp9|xvid|divx|mpeg2|10bit|8bit|aac|ac3|eac3|ddp|dd\+|dd5\.?1|dts-hd|dts-x|dtsx|dts|truehd|atmos|flac|opus|mp3|pcm|lpcm|5\.1|7\.1|2\.0|proper|repack|rerip|directors?[\s._-]*cut|theatrical|imax|open[\s._-]*matte|remastered|dual[\s._-]*audio|dubbed|subbed|amzn|dsnp|atvp|hmax|hulu|pcok|pmtp|criterion)(?=$|[\s._\-\])\[])""",
    )

    private val RELEASE_STOP_TOKEN = Regex(
        """(?i)(?:^|[\s._\-(])(2160p|1080p|1080i|720p|576p|480p|4k|uhd|fhd|hd|sd|bluray|blu-ray|bdrip|brrip|bdremux|remux|web-dl|webdl|webrip|web|hdtv|pdtv|dvdrip|dvd|hdcam|cam|telesync|ts|hdr10\+|hdr10|hdr|hlg|dovi|dv|dolby[\s._-]*vision|x264|x265|h\.?264|h\.?265|hevc|avc|av1|vp9|xvid|divx|mpeg2|10bit|8bit|aac|ac3|eac3|ddp|dd\+|dd5\.?1|dts-hd|dts-x|dtsx|dts|truehd|atmos|flac|opus|mp3|pcm|lpcm|5\.1|7\.1|2\.0|proper|repack|rerip|internal|extended|unrated|directors?[\s._-]*cut|theatrical|imax|open[\s._-]*matte|remastered|hybrid|multi|dual[\s._-]*audio|dubbed|subbed|nf|amzn|dsnp|atvp|hmax|hulu|pcok|pmtp|criterion)(?=$|[\s._\-\])\[])""",
    )

    private val SAMPLE_OR_TRAILER = Regex("""(?i)(?:^|[\s._\-])(?:sample|trailer|teaser|featurette|behind[\s._-]*the[\s._-]*scenes)(?:$|[\s._\-])""")

    // Pre-compiled quality extraction regexes (avoid per-file Regex compilation during large scans)
    private val RES_4K = Regex("""(?i)(?:^|[\s._\-\[(])(2160p|4k|uhd)(?=$|[\s._\-\])])""")
    private val RES_1080 = Regex("""(?i)(?:^|[\s._\-\[(])(1080[pi])(?=$|[\s._\-\])])""")
    private val RES_720 = Regex("""(?i)(?:^|[\s._\-\[(])(720p)(?=$|[\s._\-\])])""")
    private val RES_480 = Regex("""(?i)(?:^|[\s._\-\[(])(576p|480p)(?=$|[\s._\-\])])""")

    private val HDR_DV = Regex("""(?i)(?:^|[\s._\-\[(])(dolby[\s._-]*vision|dovi|dv)(?=$|[\s._\-\])])""")
    private val HDR_10_ANY = Regex("""(?i)(?:^|[\s._\-\[(])hdr10\+?(?=$|[\s._\-\])])""")
    private val HDR_10_PLUS = Regex("""(?i)(?:^|[\s._\-\[(])hdr10\+(?=$|[\s._\-\])])""")
    private val HDR_10 = Regex("""(?i)(?:^|[\s._\-\[(])hdr10(?=$|[\s._\-\])])""")
    private val HDR_GENERIC = Regex("""(?i)(?:^|[\s._\-\[(])hdr(?=$|[\s._\-\])])""")
    private val HDR_HLG = Regex("""(?i)(?:^|[\s._\-\[(])hlg(?=$|[\s._\-\])])""")

    private val SRC_REMUX = Regex("""(?i)(?:^|[\s._\-\[(])(bdremux|remux)(?=$|[\s._\-\])])""")
    private val SRC_BLURAY = Regex("""(?i)(?:^|[\s._\-\[(])(bluray|blu-ray|bdrip|brrip)(?=$|[\s._\-\])])""")
    private val SRC_WEBDL = Regex("""(?i)(?:^|[\s._\-\[(])(web-dl|webdl)(?=$|[\s._\-\])])""")
    private val SRC_WEBRIP = Regex("""(?i)(?:^|[\s._\-\[(])(webrip)(?=$|[\s._\-\])])""")
    private val SRC_HDTV = Regex("""(?i)(?:^|[\s._\-\[(])(hdtv)(?=$|[\s._\-\])])""")
    private val SRC_DVD = Regex("""(?i)(?:^|[\s._\-\[(])(dvdrip|dvd)(?=$|[\s._\-\])])""")

    private val VCODEC_HEVC = Regex("""(?i)(?:^|[\s._\-\[(])(hevc|x265|h\.?265)(?=$|[\s._\-\])])""")
    private val VCODEC_AV1 = Regex("""(?i)(?:^|[\s._\-\[(])(av1)(?=$|[\s._\-\])])""")
    private val VCODEC_H264 = Regex("""(?i)(?:^|[\s._\-\[(])(avc|x264|h\.?264)(?=$|[\s._\-\])])""")
    private val VCODEC_VP9 = Regex("""(?i)(?:^|[\s._\-\[(])(vp9)(?=$|[\s._\-\])])""")
    private val VCODEC_MPEG2 = Regex("""(?i)(?:^|[\s._\-\[(])(mpeg2)(?=$|[\s._\-\])])""")
    private val VCODEC_XVID = Regex("""(?i)(?:^|[\s._\-\[(])(xvid)(?=$|[\s._\-\])])""")
    private val VCODEC_DIVX = Regex("""(?i)(?:^|[\s._\-\[(])(divx)(?=$|[\s._\-\])])""")

    private val ACODEC_ATMOS = Regex("""(?i)(?:^|[\s._\-\[(])atmos(?=$|[\s._\-\])])""")
    private val ACODEC_TRUEHD = Regex("""(?i)(?:^|[\s._\-\[(])truehd(?=$|[\s._\-\])])""")
    private val ACODEC_DTSX = Regex("""(?i)(?:^|[\s._\-\[(])dts[\s._-]*x(?=$|[\s._\-\])])""")
    private val ACODEC_DTSHD = Regex("""(?i)(?:^|[\s._\-\[(])dts[\s._-]*hd(?:[\s._-]*ma)?(?=$|[\s._\-\])])""")
    private val ACODEC_DTS = Regex("""(?i)(?:^|[\s._\-\[(])dts(?=$|[\s._\-\])])""")
    private val ACODEC_EAC3 = Regex("""(?i)(?:^|[\s._\-\[(])(eac3|ddp|dd\+)(?=$|[\s._\-\]0-9])""")
    private val ACODEC_AC3 = Regex("""(?i)(?:^|[\s._\-\[(])(ac3|dd5\.?1)(?=$|[\s._\-\])])""")
    private val ACODEC_FLAC = Regex("""(?i)(?:^|[\s._\-\[(])flac(?=$|[\s._\-\])])""")
    private val ACODEC_OPUS = Regex("""(?i)(?:^|[\s._\-\[(])opus(?=$|[\s._\-\])])""")
    private val ACODEC_AAC = Regex("""(?i)(?:^|[\s._\-\[(])aac(?=$|[\s._\-\]0-9])""")

    private val ED_DIRECTORS_CUT = Regex("""(?i)(?:^|[\s._\-\[(])directors?[\s._-]*cut(?=$|[\s._\-\])])""")
    private val ED_EXTENDED = Regex("""(?i)(?:^|[\s._\-\[(])extended(?:\s+cut|\s+edition)?(?=$|[\s._\-\])])""")
    private val ED_IMAX = Regex("""(?i)(?:^|[\s._\-\[(])imax(?=$|[\s._\-\])])""")
    private val ED_UNRATED = Regex("""(?i)(?:^|[\s._\-\[(])unrated(?=$|[\s._\-\])])""")
    private val ED_THEATRICAL = Regex("""(?i)(?:^|[\s._\-\[(])theatrical(?=$|[\s._\-\])])""")
    private val ED_REMASTERED = Regex("""(?i)(?:^|[\s._\-\[(])remastered(?=$|[\s._\-\])])""")

    private val MULTISPACE_REGEX = Regex("""\s+""")
    private val NORMALIZE_KEY_REGEX = Regex("""[^a-z0-9\p{L}\p{N}]+""")

    private val LANGUAGE_MAP = mapOf(
        "en" to "English", "eng" to "English", "english" to "English",
        "it" to "Italian", "ita" to "Italian", "italian" to "Italian",
        "es" to "Spanish", "spa" to "Spanish", "esp" to "Spanish", "spanish" to "Spanish", "es-419" to "Spanish (Latin America)",
        "fr" to "French", "fra" to "French", "fre" to "French", "french" to "French",
        "de" to "German", "deu" to "German", "ger" to "German", "german" to "German",
        "pt" to "Portuguese", "por" to "Portuguese", "pt-br" to "Portuguese (Brazil)", "pob" to "Portuguese (Brazil)",
        "nl" to "Dutch", "nld" to "Dutch", "dut" to "Dutch",
        "pl" to "Polish", "pol" to "Polish",
        "ru" to "Russian", "rus" to "Russian",
        "ja" to "Japanese", "jpn" to "Japanese",
        "ko" to "Korean", "kor" to "Korean",
        "zh" to "Chinese", "zho" to "Chinese", "chi" to "Chinese", "chs" to "Chinese (Simplified)", "cht" to "Chinese (Traditional)",
        "zh-cn" to "Chinese (Simplified)", "zh-tw" to "Chinese (Traditional)",
        "ar" to "Arabic", "ara" to "Arabic",
        "tr" to "Turkish", "tur" to "Turkish",
        "sv" to "Swedish", "swe" to "Swedish",
        "no" to "Norwegian", "nor" to "Norwegian",
        "da" to "Danish", "dan" to "Danish",
        "fi" to "Finnish", "fin" to "Finnish",
        "cs" to "Czech", "ces" to "Czech", "cze" to "Czech",
        "sk" to "Slovak", "slk" to "Slovak",
        "hu" to "Hungarian", "hun" to "Hungarian",
        "ro" to "Romanian", "ron" to "Romanian",
        "el" to "Greek", "ell" to "Greek", "gre" to "Greek",
        "he" to "Hebrew", "heb" to "Hebrew",
        "vi" to "Vietnamese", "vie" to "Vietnamese",
        "th" to "Thai", "tha" to "Thai",
        "uk" to "Ukrainian", "ukr" to "Ukrainian",
        "hr" to "Croatian", "hrv" to "Croatian",
        "sr" to "Serbian", "srp" to "Serbian",
        "bg" to "Bulgarian", "bul" to "Bulgarian",
        "id" to "Indonesian", "ind" to "Indonesian",
        "hi" to "Hindi", "hin" to "Hindi",
    )

    fun isVideoFile(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext in VIDEO_EXTENSIONS
    }

    fun isSubtitleFile(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext in SUBTITLE_EXTENSIONS
    }

    fun isIgnoredDirectory(dirName: String): Boolean {
        val lower = dirName.trim().lowercase()
        return lower.isEmpty() || lower.startsWith(".") || lower in IGNORED_DIR_NAMES
    }

    fun isJunkVideoFile(fileName: String, sizeBytes: Long): Boolean {
        val trimmed = fileName.trim()
        if (trimmed.isEmpty() || trimmed.startsWith(".") || trimmed.startsWith("._") || trimmed.startsWith("~$")) return true
        val stem = trimmed.substringBeforeLast('.')
        if (SAMPLE_OR_TRAILER.containsMatchIn(stem) && (sizeBytes == 0L || sizeBytes < 150L * 1024 * 1024)) {
            return true
        }
        return false
    }

    private val SERIE_WORD_REGEX = Regex("""(?i)\bserie\b""")

    fun inferLibraryKindFromFolderName(name: String): ServerMediaKind {
        val lower = name.trim().lowercase()
        return when {
            lower in setOf(
                "tv", "tv shows", "tvshows", "shows", "series", "serie", "serie tv", "serietv",
                "telefilm", "anime", "cartoons", "cartoni", "cartoni animati", "documentaries",
                "documentari", "seriale", "series tv",
            ) ||
                lower.contains("telefilm") ||
                lower.contains("tv show") ||
                lower.contains("serie tv") ||
                lower.contains("serietv") ||
                lower.contains("series") ||
                lower.contains("anime") ||
                (SERIE_WORD_REGEX.containsMatchIn(lower) && !lower.contains("movie") && !lower.contains("film")) ->
                ServerMediaKind.SERIES
            lower in setOf("movies", "movie", "films", "film", "cinema", "4k movies", "uhd movies", "peliculas", "películas", "filmek") ||
                lower.contains("movie") || lower.contains("film") -> ServerMediaKind.MOVIE
            else -> ServerMediaKind.MIXED
        }
    }

    fun extractExternalIds(vararg texts: String): SmbExternalIds {
        var imdb: String? = null
        var tmdb: Long? = null
        var tvdb: Long? = null
        for (text in texts) {
            if (text.isBlank()) continue
            if (tmdb == null) {
                tmdb = TMDB_TAG.find(text)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0L }
            }
            if (tvdb == null) {
                tvdb = TVDB_TAG.find(text)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0L }
            }
            if (imdb == null) {
                imdb = IMDB_TAG.find(text)?.groupValues?.get(1)?.lowercase()
            }
        }
        return SmbExternalIds(imdb = imdb, tmdb = tmdb, tvdb = tvdb)
    }

    private fun parseSeasonNumberToken(token: String): Int? {
        token.trim().toIntOrNull()?.let { return it }
        val upper = token.trim().uppercase()
        if (upper.isEmpty()) return null
        val values = mapOf('I' to 1, 'V' to 5, 'X' to 10)
        var total = 0
        var prev = 0
        for (i in upper.length - 1 downTo 0) {
            val v = values[upper[i]] ?: return null
            if (v < prev) total -= v else total += v
            prev = v
        }
        return total.takeIf { it in 1..39 }
    }

    fun parseSeasonFolderNumber(folderName: String): Int? {
        val trimmed = folderName.trim()
        if (SPECIALS_DIR_REGEX.matches(trimmed)) return 0
        SEASON_DIR_REGEX.find(trimmed)?.let { match ->
            val token = match.groupValues[1].ifEmpty { match.groupValues[2] }
            parseSeasonNumberToken(token)
        }?.let { return it }
        ORDINAL_SEASON_DIR_REGEX.find(trimmed)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        CARDINAL_SEASON_DIR_REGEX.find(trimmed)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        return null
    }

    internal fun extractShowTitleAndSeasonHint(raw: String): Pair<String, Int?> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "" to null

        fun cleanPrefix(match: MatchResult): String =
            trimmed.substring(0, match.range.first)
                .trimEnd(' ', '-', '–', '—', ':', ',', '(', '[', '{', '.', '_')
                .trim()

        for (pattern in listOf(SHOW_SEASON_RANGE_SUFFIX, SHOW_SHORT_SEASON_RANGE_SUFFIX, SHOW_COMPLETE_SUFFIX)) {
            pattern.find(trimmed)?.let { match ->
                val prefix = cleanPrefix(match)
                if (prefix.isNotEmpty()) return prefix to null
            }
        }
        for (pattern in listOf(SHOW_NAMED_SEASON_SUFFIX, SHOW_ORDINAL_SEASON_SUFFIX, SHOW_SHORT_SEASON_SUFFIX, SHOW_PART_SEASON_SUFFIX)) {
            pattern.find(trimmed)?.let { match ->
                val prefix = cleanPrefix(match)
                val token = match.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
                val season = parseSeasonNumberToken(token)
                if (prefix.isNotEmpty() && season != null) return prefix to season
            }
        }
        SHOW_SPECIALS_SUFFIX.find(trimmed)?.let { match ->
            val prefix = cleanPrefix(match)
            if (prefix.isNotEmpty()) return prefix to 0
        }
        return trimmed to null
    }

    internal fun stripSeasonMarkersFromShowTitle(title: String): String =
        extractShowTitleAndSeasonHint(title).first

    private fun stripExplicitSeasonMarkersForMovieFallback(title: String): String {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return ""
        for (pattern in listOf(
            SHOW_SEASON_RANGE_SUFFIX,
            SHOW_SHORT_SEASON_RANGE_SUFFIX,
            SHOW_COMPLETE_SUFFIX,
            SHOW_NAMED_SEASON_SUFFIX,
            SHOW_ORDINAL_SEASON_SUFFIX,
            SHOW_SHORT_SEASON_SUFFIX,
        )) {
            pattern.find(trimmed)?.let { match ->
                val prefix = trimmed.substring(0, match.range.first)
                    .trimEnd(' ', '-', '–', '—', ':', ',', '(', '[', '{', '.', '_')
                    .trim()
                if (prefix.isNotEmpty()) return prefix
            }
        }
        return trimmed
    }

    internal fun normalizeSeriesTitleKey(raw: String): String {
        val stripped = stripSeasonMarkersFromShowTitle(raw)
        val withoutYear = parseTitleAndYear(stripped).first
        return normalizeTitleKey(withoutYear.ifBlank { stripped })
    }

    fun parseMediaFile(
        relativePath: String,
        libraryKind: ServerMediaKind,
    ): ParsedSmbMedia {
        val normalized = relativePath.replace('\\', '/').trim('/')
        val segments = normalized.split('/').map { it.trim() }.filter { it.isNotEmpty() }
        val fileName = segments.lastOrNull().orEmpty()
        val parentDir = segments.getOrNull(segments.size - 2)
        val grandParentDir = segments.getOrNull(segments.size - 3)

        val ext = fileName.substringAfterLast('.', "").uppercase()
        val rawStem = fileName.substringBeforeLast('.')
        val quality = parseQuality(rawStem, ext)

        val externalIds = extractExternalIds(
            fileName,
            parentDir.orEmpty(),
            grandParentDir.orEmpty(),
        )

        val directParentSeason = parentDir?.let(::parseSeasonFolderNumber)
        val combinedParentHint = if (directParentSeason == null && parentDir != null && !isGenericLibraryDir(parentDir)) {
            extractShowTitleAndSeasonHint(parentDir).takeIf { (stripped, seasonHint) ->
                seasonHint != null && stripped.isNotBlank()
            }
        } else {
            null
        }
        val combinedGrandParentHint = if (
            directParentSeason == null &&
            combinedParentHint == null &&
            grandParentDir != null &&
            !isGenericLibraryDir(grandParentDir)
        ) {
            extractShowTitleAndSeasonHint(grandParentDir).takeIf { (stripped, seasonHint) ->
                seasonHint != null && stripped.isNotBlank()
            }
        } else {
            null
        }
        val parentSeason = directParentSeason ?: combinedParentHint?.second ?: combinedGrandParentHint?.second
        val showDirFromSeason = when {
            directParentSeason != null -> grandParentDir
            combinedParentHint != null -> combinedParentHint.first
            combinedGrandParentHint != null -> combinedGrandParentHint.first
            else -> null
        }

        // 1. Check explicit S01E02 pattern (always an episode even in MOVIE-inferred folders)
        val sxxMatch = SXXEXX_REGEX.find(rawStem)
        if (sxxMatch != null) {
            val season = sxxMatch.groupValues[1].toInt()
            val ep = sxxMatch.groupValues[2].toInt()
            val endEp = sxxMatch.groupValues[3].toIntOrNull()?.takeIf { it > ep && it - ep <= 20 }
            val prefix = rawStem.substring(0, sxxMatch.range.first)
            val suffix = rawStem.substring(sxxMatch.range.last + 1)
            val (showTitle, showYear) = resolveShowTitleAndYear(prefix, showDirFromSeason, parentDir, parentSeason)
            return ParsedSmbMedia(
                isEpisode = true,
                title = showTitle,
                year = showYear,
                season = season,
                episode = ep,
                endEpisode = endEp,
                episodeTitle = cleanEpisodeTitle(suffix),
                externalIds = externalIds,
                quality = quality,
            )
        }

        // 2. Check 1x02 pattern (always an episode even in MOVIE-inferred folders)
        val nxnnMatch = NXNN_REGEX.find(rawStem)
        if (nxnnMatch != null) {
            val season = nxnnMatch.groupValues[1].toInt()
            val ep = nxnnMatch.groupValues[2].toInt()
            val endEp = nxnnMatch.groupValues[3].toIntOrNull()?.takeIf { it > ep && it - ep <= 20 }
            val prefix = rawStem.substring(0, nxnnMatch.range.first)
            val suffix = rawStem.substring(nxnnMatch.range.last + 1)
            val (showTitle, showYear) = resolveShowTitleAndYear(prefix, showDirFromSeason, parentDir, parentSeason)
            return ParsedSmbMedia(
                isEpisode = true,
                title = showTitle,
                year = showYear,
                season = season,
                episode = ep,
                endEpisode = endEp,
                episodeTitle = cleanEpisodeTitle(suffix),
                externalIds = externalIds,
                quality = quality,
            )
        }

        // 3. Inline "Show Season N Episode M" or inside a Season XX folder: look for Episode NN or leading NN
        val epOnly = EP_ONLY_REGEX.find(rawStem)
        if (epOnly != null) {
            val prefix = rawStem.substring(0, epOnly.range.first)
            val (strippedPrefix, inlineSeason) = extractShowTitleAndSeasonHint(prefix)
            val resolvedSeason = inlineSeason ?: parentSeason
            if (resolvedSeason != null) {
                val ep = epOnly.groupValues[1].toInt()
                val endEp = epOnly.groupValues[2].toIntOrNull()?.takeIf { it > ep && it - ep <= 20 }
                val suffix = rawStem.substring(epOnly.range.last + 1)
                val (showTitle, showYear) = resolveShowTitleAndYear(strippedPrefix, showDirFromSeason, parentDir, resolvedSeason)
                return ParsedSmbMedia(
                    isEpisode = true,
                    title = showTitle,
                    year = showYear,
                    season = resolvedSeason,
                    episode = ep,
                    endEpisode = endEp,
                    episodeTitle = cleanEpisodeTitle(suffix),
                    externalIds = externalIds,
                    quality = quality,
                )
            }
        }
        if (libraryKind == ServerMediaKind.SERIES) {
            val explicitWordEp = EXPLICIT_WORD_EP_ONLY_REGEX.find(rawStem)
            if (explicitWordEp != null) {
                val ep = explicitWordEp.groupValues[1].toInt()
                val endEp = explicitWordEp.groupValues[2].toIntOrNull()?.takeIf { it > ep && it - ep <= 20 }
                val prefix = rawStem.substring(0, explicitWordEp.range.first)
                val suffix = rawStem.substring(explicitWordEp.range.last + 1)
                val (showTitle, showYear) = resolveShowTitleAndYear(prefix, showDirFromSeason, parentDir, parentSeason ?: 1)
                return ParsedSmbMedia(
                    isEpisode = true,
                    title = showTitle,
                    year = showYear,
                    season = parentSeason ?: 1,
                    episode = ep,
                    endEpisode = endEp,
                    episodeTitle = cleanEpisodeTitle(suffix),
                    externalIds = externalIds,
                    quality = quality,
                )
            }
        }
        if (parentSeason != null && (libraryKind != ServerMediaKind.MOVIE || directParentSeason != null)) {
            val leadingEp = LEADING_EP_REGEX.matchEntire(stripLeadingBrackets(rawStem))
            if (leadingEp != null) {
                val ep = leadingEp.groupValues[1].toInt()
                val endEp = leadingEp.groupValues[2].toIntOrNull()?.takeIf { it > ep && it - ep <= 20 }
                val (showTitle, showYear) = resolveShowTitleAndYear("", showDirFromSeason, parentDir, parentSeason)
                return ParsedSmbMedia(
                    isEpisode = true,
                    title = showTitle,
                    year = showYear,
                    season = parentSeason,
                    episode = ep,
                    endEpisode = endEp,
                    episodeTitle = cleanEpisodeTitle(leadingEp.groupValues[3]),
                    externalIds = externalIds,
                    quality = quality,
                )
            }
        }

        // 4. Inside a SERIES library (or with Season folder): check anime "Show - 05" or date-based "Show 2024.03.15"
        if (libraryKind == ServerMediaKind.SERIES || parentSeason != null) {
            val cleanedStem = stripLeadingBrackets(rawStem)
            val animeMatch = ANIME_EP_REGEX.find(cleanedStem)
            if (animeMatch != null) {
                val epNum = animeMatch.groupValues[2].toIntOrNull()
                if (epNum != null && epNum !in 1900..2100 && epNum !in setOf(480, 576, 720, 1080, 2160)) {
                    val endEp = animeMatch.groupValues[3].toIntOrNull()?.takeIf { it > epNum && it - epNum <= 20 }
                    val season = parentSeason ?: 1
                    val (showTitle, showYear) = resolveShowTitleAndYear(
                        animeMatch.groupValues[1],
                        showDirFromSeason,
                        parentDir,
                        parentSeason,
                    )
                    return ParsedSmbMedia(
                        isEpisode = true,
                        title = showTitle,
                        year = showYear,
                        season = season,
                        episode = epNum,
                        endEpisode = endEp,
                        externalIds = externalIds,
                        quality = quality,
                    )
                }
            }

            val dateMatch = DATE_EP_REGEX.find(rawStem)
            if (dateMatch != null) {
                val airDate = "${dateMatch.groupValues[1]}-${dateMatch.groupValues[2]}-${dateMatch.groupValues[3]}"
                val prefix = rawStem.substring(0, dateMatch.range.first)
                val suffix = rawStem.substring(dateMatch.range.last + 1)
                val (showTitle, showYear) = resolveShowTitleAndYear(prefix, showDirFromSeason, parentDir, parentSeason)
                return ParsedSmbMedia(
                    isEpisode = true,
                    title = showTitle,
                    year = showYear,
                    season = dateMatch.groupValues[1].toInt(),
                    episode = (dateMatch.groupValues[2] + dateMatch.groupValues[3]).toInt(),
                    episodeTitle = cleanEpisodeTitle(suffix),
                    airDate = airDate,
                    externalIds = externalIds,
                    quality = quality,
                )
            }
        }

        // 5. Movie parsing!
        val fileParsed = parseTitleAndYear(rawStem)
        val dirParsed = parentDir?.takeIf {
            !isGenericLibraryDir(it) &&
                parseSeasonFolderNumber(it) == null &&
                extractShowTitleAndSeasonHint(it).second == null
        }?.let(::parseTitleAndYear)

        val (rawMovieTitle, movieYear) = chooseBestTitleAndYear(fileParsed, dirParsed)
        val movieTitle = stripExplicitSeasonMarkersForMovieFallback(rawMovieTitle).ifBlank { rawMovieTitle }

        return ParsedSmbMedia(
            isEpisode = false,
            title = movieTitle.ifBlank { rawStem },
            year = movieYear,
            externalIds = externalIds,
            quality = quality,
        )
    }

    fun parseTitleAndYear(raw: String): Pair<String, Int?> {
        var text = stripLeadingBrackets(raw)
        text = ID_TAG_STRIP.replace(text, " ")

        // Prefer explicit parenthesized/bracketed year e.g. "2001 A Space Odyssey (1968)" or "Blade Runner 2049 (2017)"
        val parenMatches = PAREN_YEAR_REGEX.findAll(text).toList()
        val chosenParenYear = parenMatches.lastOrNull { m ->
            m.range.first > 0 && m.groupValues[1].toInt() in 1900..2099
        }
        if (chosenParenYear != null) {
            val year = chosenParenYear.groupValues[1].toInt()
            val titlePart = text.substring(0, chosenParenYear.range.first)
            val cleaned = cleanTitleText(titlePart)
            if (cleaned.isNotEmpty()) return cleaned to year
        }

        // Cut at first unambiguous technical release token before scanning for a bare year,
        // so words like "Web" in "Charlotte's Web 2006 1080p" aren't truncated before the year.
        val strongStop = STRONG_RELEASE_STOP_TOKEN.find(text)
        val beforeStrongStop = if (strongStop != null && strongStop.range.first > 0) {
            text.substring(0, strongStop.range.first)
        } else {
            text
        }

        // Find bare year (use last valid year that isn't the entire title, so "1917 2019" -> title="1917", year=2019)
        val bareYears = BARE_YEAR_REGEX.findAll(beforeStrongStop).toList()
        val chosenBare = bareYears.lastOrNull { m ->
            val y = m.groupValues[1].toInt()
            y in 1900..2099 && m.range.first > 0
        }
        if (chosenBare != null) {
            val year = chosenBare.groupValues[1].toInt()
            val beforeYear = cleanTitleText(beforeStrongStop.substring(0, chosenBare.range.first))
            if (beforeYear.isNotEmpty()) return beforeYear to year
        }

        // Fallback when no year was present: cut at any release token
        val stopMatch = RELEASE_STOP_TOKEN.find(beforeStrongStop)
        val beforeStop = if (stopMatch != null && stopMatch.range.first > 0) {
            beforeStrongStop.substring(0, stopMatch.range.first)
        } else {
            beforeStrongStop
        }
        return cleanTitleText(beforeStop) to null
    }

    fun parseQuality(stem: String, container: String): SmbMediaQuality {
        val resolution = when {
            RES_4K.containsMatchIn(stem) -> "4K"
            RES_1080.containsMatchIn(stem) -> "1080p"
            RES_720.containsMatchIn(stem) -> "720p"
            RES_480.containsMatchIn(stem) -> "480p"
            else -> null
        }

        val hdr = when {
            HDR_DV.containsMatchIn(stem) -> {
                if (HDR_10_ANY.containsMatchIn(stem)) "DV · HDR" else "Dolby Vision"
            }
            HDR_10_PLUS.containsMatchIn(stem) -> "HDR10+"
            HDR_10.containsMatchIn(stem) -> "HDR10"
            HDR_GENERIC.containsMatchIn(stem) -> "HDR"
            HDR_HLG.containsMatchIn(stem) -> "HLG"
            else -> null
        }

        val source = when {
            SRC_REMUX.containsMatchIn(stem) -> "REMUX"
            SRC_BLURAY.containsMatchIn(stem) -> "BluRay"
            SRC_WEBDL.containsMatchIn(stem) -> "WEB-DL"
            SRC_WEBRIP.containsMatchIn(stem) -> "WEBRip"
            SRC_HDTV.containsMatchIn(stem) -> "HDTV"
            SRC_DVD.containsMatchIn(stem) -> "DVD"
            else -> null
        }

        val videoCodec = when {
            VCODEC_HEVC.containsMatchIn(stem) -> "HEVC"
            VCODEC_AV1.containsMatchIn(stem) -> "AV1"
            VCODEC_H264.containsMatchIn(stem) -> "H.264"
            VCODEC_VP9.containsMatchIn(stem) -> "VP9"
            VCODEC_MPEG2.containsMatchIn(stem) -> "MPEG-2"
            VCODEC_XVID.containsMatchIn(stem) -> "Xvid"
            VCODEC_DIVX.containsMatchIn(stem) -> "DivX"
            else -> null
        }

        val hasAtmos = ACODEC_ATMOS.containsMatchIn(stem)
        val audioCodec = when {
            ACODEC_TRUEHD.containsMatchIn(stem) -> if (hasAtmos) "TrueHD Atmos" else "TrueHD"
            ACODEC_DTSX.containsMatchIn(stem) -> "DTS:X"
            ACODEC_DTSHD.containsMatchIn(stem) -> "DTS-HD MA"
            ACODEC_DTS.containsMatchIn(stem) -> "DTS"
            ACODEC_EAC3.containsMatchIn(stem) -> if (hasAtmos) "EAC3 Atmos" else "EAC3"
            ACODEC_AC3.containsMatchIn(stem) -> "AC3"
            ACODEC_FLAC.containsMatchIn(stem) -> "FLAC"
            ACODEC_OPUS.containsMatchIn(stem) -> "Opus"
            ACODEC_AAC.containsMatchIn(stem) -> "AAC"
            hasAtmos -> "Atmos"
            else -> null
        }

        val edition = when {
            ED_DIRECTORS_CUT.containsMatchIn(stem) -> "Director's Cut"
            ED_EXTENDED.containsMatchIn(stem) -> "Extended"
            ED_IMAX.containsMatchIn(stem) -> "IMAX"
            ED_UNRATED.containsMatchIn(stem) -> "Unrated"
            ED_THEATRICAL.containsMatchIn(stem) -> "Theatrical"
            ED_REMASTERED.containsMatchIn(stem) -> "Remastered"
            else -> null
        }

        return SmbMediaQuality(
            container = container,
            resolution = resolution,
            hdr = hdr,
            source = source,
            videoCodec = videoCodec,
            audioCodec = audioCodec,
            edition = edition,
        )
    }

    fun matchSidecarSubtitles(
        videoFileName: String,
        siblingSubtitles: List<SmbFileEntry>,
        subDirSubtitles: List<SmbFileEntry>,
        singleVideoInDir: Boolean,
    ): List<SmbSubtitleFile> {
        val videoStem = videoFileName.substringBeforeLast('.')
        val videoStemLower = videoStem.lowercase()
        val matched = mutableListOf<SmbSubtitleFile>()
        val seenPaths = mutableSetOf<String>()

        fun addIfMatch(entry: SmbFileEntry, allowUnmatchedIfSingle: Boolean) {
            if (!seenPaths.add(entry.relativePath)) return
            val subStem = entry.name.substringBeforeLast('.')
            val subStemLower = subStem.lowercase()
            val directMatch = subStemLower == videoStemLower ||
                subStemLower.startsWith("$videoStemLower.") ||
                subStemLower.startsWith("${videoStemLower}_") ||
                subStemLower.startsWith("$videoStemLower-") ||
                subStemLower.startsWith("$videoStemLower ")
            if (!directMatch && !allowUnmatchedIfSingle) return
            val (langCode, label) = parseSubtitleLanguage(entry.name, if (directMatch) videoStem else "")
            matched += SmbSubtitleFile(
                relativePath = entry.relativePath,
                fileName = entry.name,
                language = langCode,
                label = label,
            )
        }

        siblingSubtitles.forEach { addIfMatch(it, allowUnmatchedIfSingle = singleVideoInDir) }
        subDirSubtitles.forEach { addIfMatch(it, allowUnmatchedIfSingle = singleVideoInDir) }
        return matched.sortedBy { it.label }
    }

    fun parseSubtitleLanguage(fileName: String, videoStem: String): Pair<String, String> {
        val stem = fileName.substringBeforeLast('.')
        val suffix = if (videoStem.isNotEmpty() && stem.startsWith(videoStem, ignoreCase = true)) {
            stem.substring(videoStem.length).trimStart('.', '_', '-', ' ')
        } else {
            stem
        }

        val tokens = suffix.split('.', '_', '-', ' ').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        var langCode = "und"
        var langName: String? = null
        val flags = mutableListOf<String>()

        var idx = 0
        while (idx < tokens.size) {
            val token = tokens[idx]
            val compound = if (idx + 1 < tokens.size) "$token-${tokens[idx + 1]}" else null
            if (langName == null && compound != null && compound in LANGUAGE_MAP) {
                langCode = normalizeIsoCode(compound)
                langName = LANGUAGE_MAP[compound]
                idx += 2
                continue
            }
            when (token) {
                "forced", "force" -> flags += "Forced"
                "sdh", "cc", "hi" -> flags += "SDH"
                "default" -> Unit
                else -> {
                    if (langName == null && token in LANGUAGE_MAP) {
                        langCode = normalizeIsoCode(token)
                        langName = LANGUAGE_MAP[token]
                    }
                }
            }
            idx++
        }

        val baseLabel = langName ?: suffix.takeIf { it.isNotBlank() } ?: "External"
        val fullLabel = if (flags.isNotEmpty()) {
            "$baseLabel (${flags.distinct().joinToString(", ")})"
        } else {
            baseLabel
        }
        return langCode to fullLabel
    }

    fun normalizeTitleKey(title: String): String =
        title.lowercase()
            .replace('&', ' ')
            .replace(NORMALIZE_KEY_REGEX, " ")
            .trim()

    private fun resolveShowTitleAndYear(
        filePrefix: String,
        showDirFromSeason: String?,
        parentDir: String?,
        parentSeason: Int?,
    ): Pair<String, Int?> {
        // When inside ShowName/Season 01/..., ShowName folder is the most authoritative show title.
        val rawFolderCandidate = when {
            showDirFromSeason != null && !isGenericLibraryDir(showDirFromSeason) -> showDirFromSeason
            parentSeason == null && parentDir != null && !isGenericLibraryDir(parentDir) -> parentDir
            else -> null
        }
        fun parseShowCandidate(raw: String): Pair<String, Int?> {
            val (strippedRaw, _) = extractShowTitleAndSeasonHint(raw)
            val parsed = parseTitleAndYear(strippedRaw)
            val cleanStripped = stripSeasonMarkersFromShowTitle(parsed.first)
            return if (cleanStripped.isNotBlank()) {
                cleanStripped to parsed.second
            } else {
                parsed
            }
        }
        val fromFile = parseShowCandidate(filePrefix)
        val fromFolder = rawFolderCandidate?.let(::parseShowCandidate)
        return when {
            fromFolder != null && fromFolder.first.isNotBlank() -> {
                fromFolder.first to (fromFolder.second ?: fromFile.second)
            }
            fromFile.first.isNotBlank() -> fromFile
            else -> (rawFolderCandidate ?: filePrefix).trim() to null
        }
    }

    private fun chooseBestTitleAndYear(
        fromFile: Pair<String, Int?>,
        fromDir: Pair<String, Int?>?,
    ): Pair<String, Int?> {
        if (fromDir == null || fromDir.first.isBlank()) return fromFile
        if (fromFile.first.isBlank()) return fromDir
        val fileLower = fromFile.first.lowercase()
        val isGenericFilename = fileLower in setOf("movie", "video", "main", "index", "film", "disc1", "cd1") ||
            fromFile.first.length <= 2
        if (isGenericFilename) return fromDir.first to (fromDir.second ?: fromFile.second)
        // Prefer directory title when directory explicitly includes a year and filename doesn't,
        // or when both refer to the same movie and directory has cleaner punctuation/casing.
        val year = fromFile.second ?: fromDir.second
        val dirClean = fromDir.first
        val fileClean = fromFile.first
        return if (normalizeTitleKey(dirClean) == normalizeTitleKey(fileClean)) {
            val chosen = if (dirClean.any { it.isUpperCase() } && !fileClean.any { it.isUpperCase() }) dirClean else fileClean
            chosen to year
        } else if (fromDir.second != null && fromFile.second == null) {
            dirClean to year
        } else {
            fileClean to year
        }
    }

    private fun isGenericLibraryDir(dirName: String): Boolean {
        val lower = dirName.trim().lowercase()
        return lower in setOf(
            "movies", "movie", "films", "film", "cinema", "4k", "uhd", "4k movies", "uhd movies",
            "peliculas", "películas",
            "tv", "tv shows", "tvshows", "shows", "series", "series tv", "serie", "serie tv", "serietv",
            "telefilm", "anime", "cartoons", "cartoni", "cartoni animati", "media", "videos", "video",
            "downloads", "library", "kids", "documentaries", "documentari", "misc", "other",
        )
    }

    private fun stripLeadingBrackets(text: String): String =
        LEADING_BRACKET_GROUP.replace(text.trim(), "").trim()

    private fun cleanTitleText(raw: String): String {
        var s = ID_TAG_STRIP.replace(raw, " ")
        s = BRACKET_TECH_STRIP.replace(s, " ")
        // Replace dots/underscores with spaces (preserving acronyms like "S.H.I.E.L.D." when dots are single letters? keep simple and clean)
        s = s.replace('_', ' ').replace('.', ' ')
        s = MULTISPACE_REGEX.replace(s, " ").trim()
        s = s.trimEnd('-', '–', '—', ':', ',', '(', '[')
        return s.trim()
    }

    private fun cleanEpisodeTitle(rawSuffix: String): String? {
        var s = rawSuffix.trimStart('.', '_', '-', '–', '—', ' ', ':')
        if (s.isEmpty()) return null
        s = ID_TAG_STRIP.replace(s, " ")
        val stop = RELEASE_STOP_TOKEN.find(s)
        if (stop != null) {
            s = s.substring(0, stop.range.first)
        }
        s = BRACKET_TECH_STRIP.replace(s, " ")
        s = s.replace('_', ' ').replace('.', ' ')
        s = MULTISPACE_REGEX.replace(s, " ").trim().trimEnd('-', '–', '—', ':').trim()
        return s.takeIf { it.isNotEmpty() && !it.all(Char::isDigit) }
    }

    private fun normalizeIsoCode(token: String): String = when (token) {
        "eng", "english" -> "en"
        "ita", "italian" -> "it"
        "spa", "esp", "spanish" -> "es"
        "fra", "fre", "french" -> "fr"
        "deu", "ger", "german" -> "de"
        "por" -> "pt"
        "pob" -> "pt-br"
        "nld", "dut" -> "nl"
        "pol" -> "pl"
        "rus" -> "ru"
        "jpn" -> "ja"
        "kor" -> "ko"
        "zho", "chi", "chs", "cht" -> "zh"
        "ara" -> "ar"
        "tur" -> "tr"
        "swe" -> "sv"
        "nor" -> "no"
        "dan" -> "da"
        "fin" -> "fi"
        "ces", "cze" -> "cs"
        "slk" -> "sk"
        "hun" -> "hu"
        "ron" -> "ro"
        "ell", "gre" -> "el"
        "heb" -> "he"
        "vie" -> "vi"
        "tha" -> "th"
        "ukr" -> "uk"
        "hrv" -> "hr"
        "srp" -> "sr"
        "bul" -> "bg"
        "ind" -> "id"
        "hin" -> "hi"
        else -> token
    }
}
