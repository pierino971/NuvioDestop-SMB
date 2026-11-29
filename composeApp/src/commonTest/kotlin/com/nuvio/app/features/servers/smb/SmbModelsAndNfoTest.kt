package com.nuvio.app.features.servers.smb

import com.nuvio.app.features.servers.ServerException
import com.nuvio.app.features.servers.ServerFailure
import com.nuvio.app.features.servers.ServerMediaKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SmbModelsAndNfoTest {
    @Test
    fun parsesAllSupportedSmbAddressFormats() {
        val standard = SmbLocation.parse("smb://192.168.1.10/Media")
        assertEquals("192.168.1.10", standard.location.host)
        assertEquals(445, standard.location.port)
        assertEquals("Media", standard.location.share)
        assertEquals("", standard.location.basePath)
        assertEquals("smb://192.168.1.10/Media", standard.location.canonicalUrl)

        val withPortAndSubpath = SmbLocation.parse("smb://nas.local:1445/Video/4K%20Movies/")
        assertEquals("nas.local", withPortAndSubpath.location.host)
        assertEquals(1445, withPortAndSubpath.location.port)
        assertEquals("Video", withPortAndSubpath.location.share)
        assertEquals("4K Movies", withPortAndSubpath.location.basePath)
        assertEquals("smb://nas.local:1445/Video/4K Movies", withPortAndSubpath.location.canonicalUrl)

        val kodiUrlWithAuth = SmbLocation.parse("smb://WORKGROUP;alice:p%40ssword@10.0.0.5/Share/Movies")
        assertEquals("WORKGROUP", kodiUrlWithAuth.embeddedDomain)
        assertEquals("alice", kodiUrlWithAuth.embeddedUsername)
        assertEquals("p@ssword", kodiUrlWithAuth.embeddedPassword)
        assertEquals("smb://10.0.0.5/Share/Movies", kodiUrlWithAuth.location.canonicalUrl)
        assertFalse("p@ssword" in kodiUrlWithAuth.location.canonicalUrl)

        val unc = SmbLocation.parse("""\\192.168.1.20\Media\TV Shows""")
        assertEquals("192.168.1.20", unc.location.host)
        assertEquals("Media", unc.location.share)
        assertEquals("TV Shows", unc.location.basePath)

        val bare = SmbLocation.parse("truenas.lan/Movies")
        assertEquals("truenas.lan", bare.location.host)
        assertEquals("Movies", bare.location.share)

        val ipv6 = SmbLocation.parse("smb://[fe80::1]:4450/Media")
        assertEquals("fe80::1", ipv6.location.host)
        assertEquals(4450, ipv6.location.port)
        assertEquals("Media", ipv6.location.share)
        assertEquals("smb://[fe80::1]:4450/Media", ipv6.location.canonicalUrl)
        // IPv6 canonicalUrl MUST round-trip through SmbLocation.parse without losing brackets or corrupting port!
        val ipv6RoundTrip = SmbLocation.parse(ipv6.location.canonicalUrl)
        assertEquals(ipv6.location, ipv6RoundTrip.location)

        val ipv6DefaultPort = SmbLocation.parse("smb://[2001:db8::abcd]/Movies")
        assertEquals("smb://[2001:db8::abcd]/Movies", ipv6DefaultPort.location.canonicalUrl)
        assertEquals(ipv6DefaultPort.location, SmbLocation.parse(ipv6DefaultPort.location.canonicalUrl).location)

        // Multi-byte UTF-8 + emoji + percent escapes MUST NOT overflow or corrupt surrogate pairs!
        val unicodeUrl = SmbLocation.parse("smb://nas.local/日本語%20Movies/Café%20🎬%20Films")
        assertEquals("日本語 Movies", unicodeUrl.location.share)
        assertEquals("Café 🎬 Films", unicodeUrl.location.basePath)

        // Windows UNC path with literal '%' must not corrupt percent sequences
        val uncPercent = SmbLocation.parse("""\\nas.local\Share\100%20Pure""")
        assertEquals("100%20Pure", uncPercent.location.basePath)
    }

    @Test
    fun rejectsMalformedAddressesAndTraversal() {
        val empty = assertFailsWith<ServerException> { SmbLocation.parse("   ") }
        assertEquals(ServerFailure.NOT_FOUND, empty.failure)

        val noShare = assertFailsWith<ServerException> { SmbLocation.parse("smb://192.168.1.10") }
        assertEquals(ServerFailure.NOT_FOUND, noShare.failure)

        val badPort = assertFailsWith<ServerException> { SmbLocation.parse("smb://nas:70000/Media") }
        assertEquals(ServerFailure.NOT_FOUND, badPort.failure)

        val traversal = assertFailsWith<ServerException> { SmbLocation.parse("smb://nas/Media/../Secret") }
        assertEquals(ServerFailure.NOT_FOUND, traversal.failure)

        val pathTraversal = assertFailsWith<ServerException> {
            SmbLocation("nas", 445, "Media").resolveSharePath("Movies/../../Secret")
        }
        assertEquals(ServerFailure.FORBIDDEN, pathTraversal.failure)
    }

    @Test
    fun encodesCredentialsWithoutLeakingPasswordInToString() {
        val creds = SmbCredentials.fromInputs(
            username = "HOME\\matteo",
            password = "super-secret-password",
            customFolders = listOf(SmbFolderConfig("Movies", "Movies", ServerMediaKind.MOVIE)),
        )
        assertFalse(creds.isGuest)
        assertEquals("HOME", creds.domain)
        assertEquals("matteo", creds.username)
        assertEquals("HOME\\matteo", creds.displayUserName)
        assertFalse("super-secret-password" in creds.toString())

        val decoded = SmbCredentials.decode(creds.encode())
        assertEquals(creds, decoded)

        val guest = SmbCredentials.fromInputs(username = "", password = "")
        assertTrue(guest.isGuest)
        assertEquals("Guest", guest.displayUserName)
        assertEquals("guest", guest.remoteUserId)
    }

    @Test
    fun parsesKodiMovieAndEpisodeNfoXmlAndPlainUrl() {
        val kodiXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes" ?>
            <movie>
                <title>The Matrix &amp; Reloaded</title>
                <originaltitle>The Matrix</originaltitle>
                <year>1999</year>
                <premiered>1999-03-31</premiered>
                <runtime>136</runtime>
                <mpaa>R</mpaa>
                <plot><![CDATA[A computer hacker learns about the true nature of reality.]]></plot>
                <ratings>
                    <rating name="imdb" max="10" default="true">
                        <value>8.7</value>
                    </rating>
                </ratings>
                <genre>Action</genre>
                <genre>Sci-Fi</genre>
                <director>Lana Wachowski</director>
                <credits>Lilly Wachowski</credits>
                <uniqueid type="imdb" default="true">tt0133093</uniqueid>
                <uniqueid type="tmdb">603</uniqueid>
                <actor>
                    <name>Keanu Reeves</name>
                    <role>Neo</role>
                    <thumb>https://image.tmdb.org/t/p/w185/keanu.jpg</thumb>
                </actor>
            </movie>
        """.trimIndent()

        val parsed = SmbNfoParser.parse(kodiXml)
        assertEquals("The Matrix & Reloaded", parsed.title)
        assertEquals("The Matrix", parsed.originalTitle)
        assertEquals(1999, parsed.year)
        assertEquals("1999-03-31", parsed.releaseDate)
        assertEquals(136, parsed.runtimeMinutes)
        assertEquals("R", parsed.ageRating)
        assertEquals("A computer hacker learns about the true nature of reality.", parsed.overview)
        assertEquals(8.7, parsed.rating)
        assertEquals(listOf("Action", "Sci-Fi"), parsed.genres)
        assertEquals(listOf("Lana Wachowski"), parsed.directors)
        assertEquals(listOf("Lilly Wachowski"), parsed.writers)
        assertEquals("tt0133093", parsed.externalIds.imdb)
        assertEquals(603L, parsed.externalIds.tmdb)
        assertEquals(1, parsed.cast.size)
        assertEquals("Keanu Reeves", parsed.cast.first().name)
        assertEquals("Neo", parsed.cast.first().role)

        val plainUrl = SmbNfoParser.parse("https://www.imdb.com/title/tt1375666/\nhttps://www.themoviedb.org/movie/27205")
        assertEquals("tt1375666", plainUrl.externalIds.imdb)
        assertEquals(27205L, plainUrl.externalIds.tmdb)

        val epXml = """
            <episodedetails>
                <title>Ozymandias &#x1F525;</title>
                <season>5</season>
                <episode>14</episode>
                <aired>2013-09-15</aired>
                <plot>Everyone copes with radically changed circumstances.</plot>
            </episodedetails>
        """.trimIndent()
        val ep = SmbNfoParser.parse(epXml)
        assertEquals("Ozymandias 🔥", ep.title)
        assertEquals(5, ep.season)
        assertEquals(14, ep.episode)
        assertEquals("2013-09-15", ep.releaseDate)
    }

    @Test
    fun unescapesXmlEntitiesInSinglePassWithoutDoubleUnescapingAndPreservesCdata() {
        assertEquals("&lt;foo&gt;", SmbNfoParser.unescapeXml("&amp;lt;foo&amp;gt;"))
        assertEquals("&#x1F525;", SmbNfoParser.unescapeXml("&amp;#x1F525;"))
        assertEquals("&#65;", SmbNfoParser.unescapeXml("&amp;#65;"))
        assertEquals("&amp;", SmbNfoParser.unescapeXml("&amp;amp;"))
        assertEquals(
            "<b>Tom & Jerry</b> \"quoted\" 's A 🔥",
            SmbNfoParser.unescapeXml("&lt;b&gt;Tom &amp; Jerry&lt;/b&gt; &quot;quoted&quot; &apos;s &#65; &#x1F525;"),
        )
        assertEquals("&#999999999999; &#x999999;", SmbNfoParser.unescapeXml("&#999999999999; &#x999999;"))
        // Illegal XML 1.0 code points (NUL and unpaired UTF-16 surrogates) must not emit invalid chars
        assertEquals("&#0; &#xD800; &#xDFFF;", SmbNfoParser.unescapeXml("&#0; &#xD800; &#xDFFF;"))

        val xml = """
            <movie>
                <title>Code &amp;lt;tag&amp;gt; &amp;#x1F525;</title>
                <plot><![CDATA[Literal &amp;lt;plot&amp;gt; text]]></plot>
            </movie>
        """.trimIndent()
        val parsed = SmbNfoParser.parse(xml)
        assertEquals("Code &lt;tag&gt; &#x1F525;", parsed.title)
        assertEquals("Literal &amp;lt;plot&amp;gt; text", parsed.overview)

        // Multi-CDATA split encoding of "]]>" and mixed text + CDATA
        val multiCdataXml = """
            <movie>
                <title>Intro &amp; <![CDATA[A & B]]></title>
                <plot><![CDATA[Hello ]]]]><![CDATA[> world &amp; literal]]></plot>
            </movie>
        """.trimIndent()
        val parsedMulti = SmbNfoParser.parse(multiCdataXml)
        assertEquals("Intro & A & B", parsedMulti.title)
        assertEquals("Hello ]]> world &amp; literal", parsedMulti.overview)
    }

    @Test
    fun detectsOverlappingSmbPathsAccurately() {
        assertTrue(smbPathsOverlap("", "Movies"))
        assertTrue(smbPathsOverlap("Movies", ""))
        assertTrue(smbPathsOverlap("Media", "Media/Movies"))
        assertTrue(smbPathsOverlap("Media/Movies", "media"))
        assertTrue(smbPathsOverlap("/Media/", "Media\\Movies\\4K"))
        assertTrue(smbPathsOverlap("Movies", "movies"))
        assertFalse(smbPathsOverlap("Media", "Media2"))
        assertFalse(smbPathsOverlap("Media/Movies", "Media2"))
        assertFalse(smbPathsOverlap("Media/Movies", "Media/TV"))
    }

    @Test
    fun formatsDistinctDisplayNamesPerShareAndSubfolder() {
        val disk1 = SmbLocation(host = "192.168.1.50", port = 445, share = "Disk1")
        val disk2 = SmbLocation(host = "192.168.1.50", port = 445, share = "Disk2")
        val sub = SmbLocation(host = "192.168.1.50", port = 445, share = "Disk1", basePath = "Movies/4K")

        assertEquals("192.168.1.50 · Disk1", disk1.defaultDisplayName)
        assertEquals("192.168.1.50 · Disk2", disk2.defaultDisplayName)
        assertEquals("192.168.1.50 · Disk1 / Movies/4K", sub.defaultDisplayName)
        assertEquals("MyNAS · Disk1", disk1.displayNameForHost("MyNAS"))
        assertEquals("MyNAS · Disk2", disk2.displayNameForHost("MyNAS"))
        assertEquals("MyNAS · Disk1 / Movies/4K", sub.displayNameForHost("MyNAS"))
        assertEquals("192.168.1.50 · Disk1", disk1.displayNameForHost("   "))
    }

    @Test
    fun ignoresNasSnapshotAndExtrasDirectoriesAndTempVideoFiles() {
        assertTrue(SmbFilenameParser.isIgnoredDirectory("#snapshot"))
        assertTrue(SmbFilenameParser.isIgnoredDirectory("@Recycle"))
        assertTrue(SmbFilenameParser.isIgnoredDirectory("@recently-snapshot"))
        assertTrue(SmbFilenameParser.isIgnoredDirectory("lost+found"))
        assertTrue(SmbFilenameParser.isIgnoredDirectory("Bonus Features"))
        assertTrue(SmbFilenameParser.isIgnoredDirectory("Special Features"))
        assertTrue(SmbFilenameParser.isIgnoredDirectory("Making Of"))
        assertTrue(SmbFilenameParser.isIgnoredDirectory("Thumbnails"))
        assertFalse(SmbFilenameParser.isIgnoredDirectory("Movies"))

        assertTrue(SmbFilenameParser.isJunkVideoFile("~\$Movie.2024.mkv", 1024L))
        assertTrue(SmbFilenameParser.isJunkVideoFile("._Movie.2024.mkv", 1024L))
        assertFalse(SmbFilenameParser.isJunkVideoFile("Movie.2024.1080p.mkv", 5_000_000_000L))
    }
}
