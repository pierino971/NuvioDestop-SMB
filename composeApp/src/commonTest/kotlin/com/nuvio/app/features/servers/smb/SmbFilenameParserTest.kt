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

    @Test
    fun bundlesSeriesAcrossYearsSeriesKeywordAndBareEpisodes() {
        val s1 = SmbFilenameParser.parseMediaFile(
            relativePath = "TV-Series Season 1/01.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        val s2 = SmbFilenameParser.parseMediaFile(
            relativePath = "TV-Series (2022) Season 2/02 - Second.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        val s3 = SmbFilenameParser.parseMediaFile(
            relativePath = "TV-Series Series 3/Episode 01.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )

        assertTrue(s1.isEpisode)
        assertTrue(s2.isEpisode)
        assertTrue(s3.isEpisode)
        assertEquals(1, s1.season)
        assertEquals(1, s1.episode)
        assertEquals(2, s2.season)
        assertEquals(2, s2.episode)
        assertEquals(3, s3.season)
        assertEquals(1, s3.episode)

        val key1 = SmbFilenameParser.normalizeSeriesTitleKey(s1.title)
        val key2 = SmbFilenameParser.normalizeSeriesTitleKey(s2.title)
        val key3 = SmbFilenameParser.normalizeSeriesTitleKey(s3.title)
        assertEquals(key1, key2)
        assertEquals(key1, key3)
        assertEquals("tv series", key1)
    }

    @Test
    fun parsesSeasonDelimitersLocalizedEpisodesFlatFilesMovieKindOverridesAndFallback() {
        // Season immediately followed by '(' or '['
        val parenTight = SmbFilenameParser.parseMediaFile(
            relativePath = "Show Season 1(2020)/01.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        assertTrue(parenTight.isEpisode)
        assertEquals("Show", parenTight.title)
        assertEquals(1, parenTight.season)
        assertNull(parenTight.year)

        val bracketTight = SmbFilenameParser.parseMediaFile(
            relativePath = "Show Season 2[1080p]/02.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        assertTrue(bracketTight.isEpisode)
        assertEquals("Show", bracketTight.title)
        assertEquals(2, bracketTight.season)

        // Stag., St., Vol., Cour, Roman numerals
        val stagDot = SmbFilenameParser.parseMediaFile(
            relativePath = "Gomorra Stag. 2/Puntata 03.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        assertTrue(stagDot.isEpisode)
        assertEquals("Gomorra", stagDot.title)
        assertEquals(2, stagDot.season)
        assertEquals(3, stagDot.episode)

        val stDot = SmbFilenameParser.parseMediaFile(
            relativePath = "Gomorra St. 3/Episodio 04.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        assertTrue(stDot.isEpisode)
        assertEquals("Gomorra", stDot.title)
        assertEquals(3, stDot.season)
        assertEquals(4, stDot.episode)

        val volDot = SmbFilenameParser.parseMediaFile(
            relativePath = "Attack on Titan Vol. 2/Folge 05.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        assertTrue(volDot.isEpisode)
        assertEquals("Attack on Titan", volDot.title)
        assertEquals(2, volDot.season)
        assertEquals(5, volDot.episode)

        val cour = SmbFilenameParser.parseMediaFile(
            relativePath = "DanMachi Cour 2/Capitulo 06.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        assertTrue(cour.isEpisode)
        assertEquals("DanMachi", cour.title)
        assertEquals(2, cour.season)
        assertEquals(6, cour.episode)

        val roman = SmbFilenameParser.parseMediaFile(
            relativePath = "The Crown Season III/Cap. 07.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        assertTrue(roman.isEpisode)
        assertEquals("The Crown", roman.title)
        assertEquals(3, roman.season)
        assertEquals(7, roman.episode)

        val romanKapitel = SmbFilenameParser.parseMediaFile(
            relativePath = "Dark Season II/Kapitel 08.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        assertTrue(romanKapitel.isEpisode)
        assertEquals("Dark", romanKapitel.title)
        assertEquals(2, romanKapitel.season)
        assertEquals(8, romanKapitel.episode)

        // Flat file without season directory
        val flatEp = SmbFilenameParser.parseMediaFile(
            relativePath = "TV-Series Season 1 Episode 1.mkv",
            libraryKind = ServerMediaKind.MIXED,
        )
        assertTrue(flatEp.isEpisode)
        assertEquals("TV-Series", flatEp.title)
        assertEquals(1, flatEp.season)
        assertEquals(1, flatEp.episode)

        // Explicit episode markers inside MOVIE-inferred folders still parse as episodes
        val sxxInMovie = SmbFilenameParser.parseMediaFile(
            relativePath = "Breaking.Bad.S01E02.mkv",
            libraryKind = ServerMediaKind.MOVIE,
        )
        assertTrue(sxxInMovie.isEpisode)
        assertEquals("Breaking Bad", sxxInMovie.title)
        assertEquals(1, sxxInMovie.season)
        assertEquals(2, sxxInMovie.episode)

        val nxnnInMovie = SmbFilenameParser.parseMediaFile(
            relativePath = "The.Office.2x05.mkv",
            libraryKind = ServerMediaKind.MOVIE,
        )
        assertTrue(nxnnInMovie.isEpisode)
        assertEquals(2, nxnnInMovie.season)
        assertEquals(5, nxnnInMovie.episode)

        val inlineInMovie = SmbFilenameParser.parseMediaFile(
            relativePath = "TV-Series Season 2 Episode 3.mkv",
            libraryKind = ServerMediaKind.MOVIE,
        )
        assertTrue(inlineInMovie.isEpisode)
        assertEquals("TV-Series", inlineInMovie.title)
        assertEquals(2, inlineInMovie.season)
        assertEquals(3, inlineInMovie.episode)

        // Season folder release year must NOT become the show's premiere year
        val seasonYearNotShowYear = SmbFilenameParser.parseMediaFile(
            relativePath = "Show Season 5 (2023)/S05E01.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        assertTrue(seasonYearNotShowYear.isEpisode)
        assertEquals("Show", seasonYearNotShowYear.title)
        assertNull(seasonYearNotShowYear.year)

        val premiereYearBeforeSeason = SmbFilenameParser.parseMediaFile(
            relativePath = "Show (2018) Season 5 (2023)/S05E01.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        assertTrue(premiereYearBeforeSeason.isEpisode)
        assertEquals("Show", premiereYearBeforeSeason.title)
        assertEquals(2018, premiereYearBeforeSeason.year)

        // Step 5 Movie fallback must not emit "TV-Series Season 1"
        val movieFallback = SmbFilenameParser.parseMediaFile(
            relativePath = "TV-Series Season 1/Bonus.mkv",
            libraryKind = ServerMediaKind.MOVIE,
        )
        assertFalse(movieFallback.isEpisode)
        assertEquals("Bonus", movieFallback.title)

        val moviePartPreserved = SmbFilenameParser.parseMediaFile(
            relativePath = "Dune Part 1 (2021).mkv",
            libraryKind = ServerMediaKind.MOVIE,
        )
        assertFalse(moviePartPreserved.isEpisode)
        assertEquals("Dune Part 1", moviePartPreserved.title)
        assertEquals(2021, moviePartPreserved.year)
    }

    @Test
    fun parsesItalianAndOrdinalSerieSeasonFoldersTelefilmAndXvidDivxCodecs() {
        val variants = listOf(
            "nome serie TV/ 1° Serie/ep01.avi" to (1 to 1),
            "nome serie TV/ 1º Serie/ep02.avi" to (1 to 2),
            "nome serie TV/ 1ª Serie/ep03.avi" to (1 to 3),
            "nome serie TV/ 1' Serie/ep04.avi" to (1 to 4),
            "nome serie TV/ 1' Season/ep05.avi" to (1 to 5),
            "nome serie TV/ 2' Season/ep06.avi" to (2 to 6),
            "nome serie TV/ 1 Season/ep07.avi" to (1 to 7),
            "nome serie TV/ 1° Stagione/ep08.avi" to (1 to 8),
        )
        for ((path, expected) in variants) {
            val parsed = SmbFilenameParser.parseMediaFile(path, ServerMediaKind.MIXED)
            assertTrue(parsed.isEpisode, "Expected episode for $path")
            assertEquals("nome serie TV", parsed.title, "Show title mismatch for $path")
            assertEquals(expected.first, parsed.season, "Season mismatch for $path")
            assertEquals(expected.second, parsed.episode, "Episode mismatch for $path")
        }

        // Bare generic folder names and real show titles starting with S/St + Roman letters MUST NOT match season folders
        assertNull(SmbFilenameParser.parseSeasonFolderNumber("Serie TV"))
        assertNull(SmbFilenameParser.parseSeasonFolderNumber("Series"))
        assertNull(SmbFilenameParser.parseSeasonFolderNumber("Telefilm"))
        assertNull(SmbFilenameParser.parseSeasonFolderNumber("Six"))
        assertNull(SmbFilenameParser.parseSeasonFolderNumber("Six Feet Under"))
        assertNull(SmbFilenameParser.parseSeasonFolderNumber("Si può fare"))
        assertNull(SmbFilenameParser.parseSeasonFolderNumber("Stix"))
        assertEquals(1, SmbFilenameParser.parseSeasonFolderNumber("S01"))
        assertEquals(2, SmbFilenameParser.parseSeasonFolderNumber("Season II"))
        assertEquals(3, SmbFilenameParser.parseSeasonFolderNumber("Serie III"))
        assertEquals(4, SmbFilenameParser.parseSeasonFolderNumber("Stagione IV"))
        assertEquals(2, SmbFilenameParser.parseSeasonFolderNumber("St.II"))

        val sixFeetUnder = SmbFilenameParser.parseMediaFile(
            relativePath = "Series/Six Feet Under/S01E01.mkv",
            libraryKind = ServerMediaKind.SERIES,
        )
        assertTrue(sixFeetUnder.isEpisode)
        assertEquals("Six Feet Under", sixFeetUnder.title)
        assertEquals(1, sixFeetUnder.season)
        assertEquals(1, sixFeetUnder.episode)

        // Telefilm folder infers SERIES kind and is treated as generic library container dir
        assertEquals(ServerMediaKind.SERIES, SmbFilenameParser.inferLibraryKindFromFolderName("Telefilm"))
        assertEquals(ServerMediaKind.SERIES, SmbFilenameParser.inferLibraryKindFromFolderName("Serie TV"))
        val telefilmEp = SmbFilenameParser.parseMediaFile(
            relativePath = "Telefilm/Breaking Bad/1° Serie/01.avi",
            libraryKind = ServerMediaKind.SERIES,
        )
        assertTrue(telefilmEp.isEpisode)
        assertEquals("Breaking Bad", telefilmEp.title)
        assertEquals(1, telefilmEp.season)
        assertEquals(1, telefilmEp.episode)

        // Zero cross-show collision when two different shows both have "1° Serie" / "1' Season" folders
        val showAlpha = SmbFilenameParser.parseMediaFile("Show Alpha/ 1° Serie/01.avi", ServerMediaKind.SERIES)
        val showBeta = SmbFilenameParser.parseMediaFile("Show Beta/ 1° Serie/01.avi", ServerMediaKind.SERIES)
        assertEquals("Show Alpha", showAlpha.title)
        assertEquals("Show Beta", showBeta.title)
        assertTrue(showAlpha.title != showBeta.title)

        // Xvid / DivX video codec parsing
        val xvidMovie = SmbFilenameParser.parseMediaFile(
            relativePath = "Movies/Classic.Film.2006.DVDRip.XviD.AC3.avi",
            libraryKind = ServerMediaKind.MOVIE,
        )
        assertEquals("Xvid", xvidMovie.quality.videoCodec)
        assertEquals("AC3", xvidMovie.quality.audioCodec)
        assertEquals("AVI", xvidMovie.quality.container)

        val divxMovie = SmbFilenameParser.parseMediaFile(
            relativePath = "Movies/Retro.2004.DivX.avi",
            libraryKind = ServerMediaKind.MOVIE,
        )
        assertEquals("DivX", divxMovie.quality.videoCodec)
    }
}
