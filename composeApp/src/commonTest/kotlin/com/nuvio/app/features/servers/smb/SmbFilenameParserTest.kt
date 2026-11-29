package com.nuvio.app.features.servers.smb

import com.nuvio.app.features.servers.ServerMediaKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SmbFilenameParserTest {
    @Test
    fun parsesStandardMovieWithQualityAndEdition() {
        val parsed = SmbFilenameParser.parseMediaFile(
            relativePath = "The Matrix (1999)/The.Matrix.1999.Directors.Cut.2160p.UHD.BluRay.REMUX.DV.HDR10.HEVC.TrueHD.Atmos.7.1.mkv",
            libraryKind = ServerMediaKind.MOVIE,
        )

        assertFalse(parsed.isEpisode)
        assertEquals("The Matrix", parsed.title)
        assertEquals(1999, parsed.year)
        assertEquals("MKV", parsed.quality.container)
        assertEquals("4K", parsed.quality.resolution)
        assertEquals("DV · HDR", parsed.quality.hdr)
        assertEquals("REMUX", parsed.quality.source)
        assertEquals("HEVC", parsed.quality.videoCodec)
        assertEquals("TrueHD Atmos", parsed.quality.audioCodec)
        assertEquals("Director's Cut", parsed.quality.edition)
    }

    @Test
    fun handlesNumericTitlesWithoutConfusingYear() {
        val odyssey = SmbFilenameParser.parseMediaFile(
            relativePath = "2001 A Space Odyssey (1968)/2001.A.Space.Odyssey.1968.1080p.BluRay.x264.mkv",
            libraryKind = ServerMediaKind.MOVIE,
        )
        assertEquals("2001 A Space Odyssey", odyssey.title)
        assertEquals(1968, odyssey.year)

        val bladeRunner = SmbFilenameParser.parseMediaFile(
            relativePath = "Blade Runner 2049 (2017).mkv",
            libraryKind = ServerMediaKind.MOVIE,
        )
        assertEquals("Blade Runner 2049", bladeRunner.title)
        assertEquals(2017, bladeRunner.year)

        val warMovie = SmbFilenameParser.parseMediaFile(
            relativePath = "1917 (2019)/1917.2019.2160p.WEB-DL.AV1.EAC3.Atmos.mp4",
            libraryKind = ServerMediaKind.MOVIE,
        )
        assertEquals("1917", warMovie.title)
        assertEquals(2019, warMovie.year)
        assertEquals("AV1", warMovie.quality.videoCodec)
        assertEquals("EAC3 Atmos", warMovie.quality.audioCodec)
    }

    @Test
    fun fallsBackToFolderNameForGenericMovieFilename() {
        val parsed = SmbFilenameParser.parseMediaFile(
            relativePath = "The Godfather (1972) {tmdb-238} [tt0068646]/movie.mkv",
            libraryKind = ServerMediaKind.MOVIE,
        )

        assertFalse(parsed.isEpisode)
        assertEquals("The Godfather", parsed.title)
        assertEquals(1972, parsed.year)
        assertEquals(238L, parsed.externalIds.tmdb)
        assertEquals("tt0068646", parsed.externalIds.imdb)
    }

    @Test
    fun parsesStandardAndMultiEpisodeTvFiles() {
        val standard = SmbFilenameParser.parseMediaFile(
            relativePath = "Breaking Bad (2008) {tvdb-81189}/Season 01/Breaking.Bad.S01E01.Pilot.1080p.BluRay.x265.DTS-HD.MA.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        assertTrue(standard.isEpisode)
        assertEquals("Breaking Bad", standard.title)
        assertEquals(2008, standard.year)
        assertEquals(1, standard.season)
        assertEquals(1, standard.episode)
        assertNull(standard.endEpisode)
        assertEquals("Pilot", standard.episodeTitle)
        assertEquals(81189L, standard.externalIds.tvdb)
        assertEquals("DTS-HD MA", standard.quality.audioCodec)

        val multi = SmbFilenameParser.parseMediaFile(
            relativePath = "Lost (2004)/Season 01/Lost - S01E01-E02 - Pilot.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        assertTrue(multi.isEpisode)
        assertEquals("Lost", multi.title)
        assertEquals(1, multi.season)
        assertEquals(1, multi.episode)
        assertEquals(2, multi.endEpisode)
        assertEquals("Pilot", multi.episodeTitle)

        val multiCompact = SmbFilenameParser.parseMediaFile(
            relativePath = "Battlestar Galactica/Season 1/BSG.S01E01E02.720p.mkv",
            libraryKind = ServerMediaKind.MIXED,
        )
        assertTrue(multiCompact.isEpisode)
        assertEquals(1, multiCompact.season)
        assertEquals(1, multiCompact.episode)
        assertEquals(2, multiCompact.endEpisode)
    }

    @Test
    fun parsesNxnnSeasonFolderSpecialsAndAnimePatterns() {
        val nxnn = SmbFilenameParser.parseMediaFile(
            relativePath = "The Office/Season 02/The.Office.2x05.Halloween.720p.WEB-DL.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        assertTrue(nxnn.isEpisode)
        assertEquals("The Office", nxnn.title)
        assertEquals(2, nxnn.season)
        assertEquals(5, nxnn.episode)
        assertEquals("Halloween", nxnn.episodeTitle)

        val specials = SmbFilenameParser.parseMediaFile(
            relativePath = "Doctor Who/Specials/Episode 03 - The Christmas Invasion.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        assertTrue(specials.isEpisode)
        assertEquals("Doctor Who", specials.title)
        assertEquals(0, specials.season)
        assertEquals(3, specials.episode)
        assertEquals("The Christmas Invasion", specials.episodeTitle)

        val leadingNum = SmbFilenameParser.parseMediaFile(
            relativePath = "Severance (2022)/Season 01/04 - The You You Are.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        assertTrue(leadingNum.isEpisode)
        assertEquals("Severance", leadingNum.title)
        assertEquals(2022, leadingNum.year)
        assertEquals(1, leadingNum.season)
        assertEquals(4, leadingNum.episode)
        assertEquals("The You You Are", leadingNum.episodeTitle)

        val anime = SmbFilenameParser.parseMediaFile(
            relativePath = "Frieren/[SubsPlease] Frieren - 07 [1080p].mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        assertTrue(anime.isEpisode)
        assertEquals("Frieren", anime.title)
        assertEquals(1, anime.season)
        assertEquals(7, anime.episode)
    }

    @Test
    fun filtersJunkFilesAndIgnoredDirectories() {
        assertTrue(SmbFilenameParser.isIgnoredDirectory("@eaDir"))
        assertTrue(SmbFilenameParser.isIgnoredDirectory("#recycle"))
        assertTrue(SmbFilenameParser.isIgnoredDirectory(".AppleDouble"))
        assertTrue(SmbFilenameParser.isIgnoredDirectory("Featurettes"))
        assertTrue(SmbFilenameParser.isIgnoredDirectory("Subs"))
        assertFalse(SmbFilenameParser.isIgnoredDirectory("Season 01"))

        assertTrue(SmbFilenameParser.isJunkVideoFile("._The.Matrix.mkv", 4096))
        assertTrue(SmbFilenameParser.isJunkVideoFile("The.Matrix-sample.mkv", 25_000_000))
        assertTrue(SmbFilenameParser.isJunkVideoFile("Movie.Trailer.mp4", 40_000_000))
        assertFalse(SmbFilenameParser.isJunkVideoFile("The.Matrix.1999.mkv", 12_000_000_000))
    }

    @Test
    fun matchesSidecarSubtitlesAndParsesLanguageFlags() {
        val siblings = listOf(
            SmbFileEntry("Movies/Dune/Dune.2021.en.srt", "Dune.2021.en.srt", false, 1000, 0),
            SmbFileEntry("Movies/Dune/Dune.2021.it.forced.ass", "Dune.2021.it.forced.ass", false, 1000, 0),
            SmbFileEntry("Movies/Dune/OtherMovie.en.srt", "OtherMovie.en.srt", false, 1000, 0),
        )
        val subDir = listOf(
            SmbFileEntry("Movies/Dune/Subs/English.sdh.srt", "English.sdh.srt", false, 1000, 0),
        )

        // Multiple videos in same dir: must NOT cross-attach unmatched subs
        val strict = SmbFilenameParser.matchSidecarSubtitles(
            videoFileName = "Dune.2021.mkv",
            siblingSubtitles = siblings,
            subDirSubtitles = subDir,
            singleVideoInDir = false,
        )
        assertEquals(2, strict.size)
        assertEquals("en", strict.first { it.fileName.endsWith(".en.srt") }.language)
        assertEquals("English", strict.first { it.fileName.endsWith(".en.srt") }.label)
        assertEquals("it", strict.first { it.fileName.endsWith(".forced.ass") }.language)
        assertEquals("Italian (Forced)", strict.first { it.fileName.endsWith(".forced.ass") }.label)

        // Single video in dedicated folder: picks up Subs/English.sdh.srt too
        val single = SmbFilenameParser.matchSidecarSubtitles(
            videoFileName = "Dune.2021.mkv",
            siblingSubtitles = siblings.take(2),
            subDirSubtitles = subDir,
            singleVideoInDir = true,
        )
        assertEquals(3, single.size)
        assertTrue(single.any { it.language == "en" && it.label == "English (SDH)" })
    }

    @Test
    fun infersLibraryKindFromFolderNames() {
        assertEquals(ServerMediaKind.MOVIE, SmbFilenameParser.inferLibraryKindFromFolderName("Movies"))
        assertEquals(ServerMediaKind.MOVIE, SmbFilenameParser.inferLibraryKindFromFolderName("4K Films"))
        assertEquals(ServerMediaKind.SERIES, SmbFilenameParser.inferLibraryKindFromFolderName("TV Shows"))
        assertEquals(ServerMediaKind.SERIES, SmbFilenameParser.inferLibraryKindFromFolderName("Anime"))
        assertEquals(ServerMediaKind.MIXED, SmbFilenameParser.inferLibraryKindFromFolderName("NAS Media"))
    }

    @Test
    fun preservesTitleWordsBeforeBareYearAndHandlesImdbTagsAndCompoundSubtitles() {
        // Common title words like "Web" or "Internal" must NOT truncate the title before a bare year
        val charlottesWeb = SmbFilenameParser.parseMediaFile(
            relativePath = "Charlotte's.Web.2006.1080p.BluRay.x264.mkv",
            libraryKind = ServerMediaKind.MOVIE,
        )
        assertEquals("Charlotte's Web", charlottesWeb.title)
        assertEquals(2006, charlottesWeb.year)

        val internalAffairs = SmbFilenameParser.parseMediaFile(
            relativePath = "The.Internal.Affairs.1990.1080p.WEB-DL.mkv",
            libraryKind = ServerMediaKind.MOVIE,
        )
        assertEquals("The Internal Affairs", internalAffairs.title)
        assertEquals(1990, internalAffairs.year)

        // Bare {tt...} and dot-separated IMDb IDs must be extracted AND stripped from title
        val bracedImdb = SmbFilenameParser.parseMediaFile(
            relativePath = "Inception {tt1375666}.mkv",
            libraryKind = ServerMediaKind.MOVIE,
        )
        assertEquals("Inception", bracedImdb.title)
        assertEquals("tt1375666", bracedImdb.externalIds.imdb)

        val dotImdb = SmbFilenameParser.parseMediaFile(
            relativePath = "Inception.tt1375666.1080p.mkv",
            libraryKind = ServerMediaKind.MOVIE,
        )
        assertEquals("Inception", dotImdb.title)
        assertEquals("tt1375666", dotImdb.externalIds.imdb)

        // Compound subtitle language tags like pt-br and zh-tw must be recognized
        val (ptCode, ptLabel) = SmbFilenameParser.parseSubtitleLanguage("Dune.2021.pt-br.forced.srt", "Dune.2021")
        assertEquals("pt-br", ptCode)
        assertEquals("Portuguese (Brazil) (Forced)", ptLabel)

        val (zhCode, zhLabel) = SmbFilenameParser.parseSubtitleLanguage("Dune.2021.zh-tw.srt", "Dune.2021")
        assertEquals("zh-tw", zhCode)
        assertEquals("Chinese (Traditional)", zhLabel)
    }

    @Test
    fun stripsEmbeddedSeasonMarkersAndUnitesSeasonFolderVariants() {
        val bb1 = SmbFilenameParser.parseMediaFile(
            relativePath = "Breaking Bad - Season 1/Breaking.Bad.S01E01.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        val bb2 = SmbFilenameParser.parseMediaFile(
            relativePath = "Breaking Bad - Season 2/Breaking.Bad.S02E01.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        assertTrue(bb1.isEpisode)
        assertTrue(bb2.isEpisode)
        assertEquals("Breaking Bad", bb1.title)
        assertEquals("Breaking Bad", bb2.title)
        assertEquals(1, bb1.season)
        assertEquals(2, bb2.season)

        val dark1 = SmbFilenameParser.parseMediaFile(
            relativePath = "Dark S01/01 - Secrets.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        val dark2 = SmbFilenameParser.parseMediaFile(
            relativePath = "Dark S02/01 - Beginnings.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        assertTrue(dark1.isEpisode)
        assertTrue(dark2.isEpisode)
        assertEquals("Dark", dark1.title)
        assertEquals("Dark", dark2.title)
        assertEquals(1, dark1.season)
        assertEquals(2, dark2.season)
        assertEquals(1, dark1.episode)
        assertEquals(1, dark2.episode)

        val sev1 = SmbFilenameParser.parseMediaFile(
            relativePath = "Severance/Season 1 (2022)/S01E01.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        val sev2 = SmbFilenameParser.parseMediaFile(
            relativePath = "Severance/Season 2 (2025)/S02E01.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        assertTrue(sev1.isEpisode)
        assertTrue(sev2.isEpisode)
        assertEquals("Severance", sev1.title)
        assertEquals("Severance", sev2.title)
        assertEquals(1, sev1.season)
        assertEquals(2, sev2.season)

        val gom1 = SmbFilenameParser.parseMediaFile(
            relativePath = "Gomorra - Stagione 1/01 - Il clan.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        val gom2 = SmbFilenameParser.parseMediaFile(
            relativePath = "Gomorra - 2a Stagione/01 - Vita mia.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        assertTrue(gom1.isEpisode)
        assertTrue(gom2.isEpisode)
        assertEquals("Gomorra", gom1.title)
        assertEquals("Gomorra", gom2.title)
        assertEquals(1, gom1.season)
        assertEquals(2, gom2.season)

        val mob = SmbFilenameParser.parseMediaFile(
            relativePath = "Mob Psycho 100/S01E01.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        val threeBody = SmbFilenameParser.parseMediaFile(
            relativePath = "3 Body Problem/S01E01.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        assertEquals("Mob Psycho 100", mob.title)
        assertEquals("3 Body Problem", threeBody.title)
    }
}
