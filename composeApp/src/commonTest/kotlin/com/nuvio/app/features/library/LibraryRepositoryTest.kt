package com.nuvio.app.features.library

import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.home.PosterShape
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.tracking.TrackingLibraryTab
import com.nuvio.app.features.tracking.TrackingLibraryTabKind
import com.nuvio.app.features.tracking.TrackingProviderId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LibraryRepositoryTest {

    @Test
    fun `display title uses exact type formatting`() {
        assertEquals("Movie", "movie".toLibraryDisplayTitle())
        assertEquals("Anime Series", "anime-series".toLibraryDisplayTitle())
        assertEquals("Tv", "tv".toLibraryDisplayTitle())
        assertEquals("Other", "".toLibraryDisplayTitle())
    }

    @Test
    fun `meta preview mapping preserves exact type and poster shape`() {
        val item = LibraryItem(
            id = "tt1",
            type = "anime-series",
            name = "Title",
            poster = "poster",
            banner = "banner",
            logo = "logo",
            description = "desc",
            releaseInfo = "2024",
            imdbRating = "8.4",
            genres = listOf("Drama"),
            posterShape = PosterShape.Poster,
            savedAtEpochMs = 1L,
        )

        val preview = item.toMetaPreview()

        assertEquals("anime-series", preview.type)
        assertEquals(PosterShape.Poster, preview.posterShape)
        assertEquals("banner", preview.banner)
    }

    @Test
    fun `metadata mappings keep imdb ids for Trakt-compatible sync`() {
        val previewItem = MetaPreview(
            id = "tt1234567",
            type = "movie",
            name = "Movie",
        ).toLibraryItem(savedAtEpochMs = 1L)
        val detailsItem = MetaDetails(
            id = "tt7654321",
            type = "series",
            name = "Show",
        ).toLibraryItem(savedAtEpochMs = 2L)
        val tmdbOnlyItem = MetaPreview(
            id = "tmdb:42",
            type = "movie",
            name = "TMDB",
        ).toLibraryItem(savedAtEpochMs = 3L)

        assertEquals("tt1234567", previewItem.imdbId)
        assertEquals("tt7654321", detailsItem.imdbId)
        assertEquals(null, tmdbOnlyItem.imdbId)
    }

    @Test
    fun `library tabs include local Nuvio library before Trakt tabs`() {
        val traktTab = TrackingLibraryTab(
            key = "trakt:watchlist",
            title = "Watchlist",
            providerId = TrackingProviderId.TRAKT,
            kind = TrackingLibraryTabKind.WATCHLIST,
        )

        val tabs = libraryTabsWithLocal(listOf(traktTab))

        assertEquals(listOf("local", "trakt:watchlist"), tabs.map { it.key })
        assertEquals("Nuvio Library", tabs.first().title)
    }

    @Test
    fun `library membership always includes local state before Trakt membership`() {
        val membership = libraryMembershipWithLocal(
            inLocal = true,
            providerMembership = mapOf("trakt:watchlist" to false),
        )

        assertEquals(
            mapOf(
                "local" to true,
                "trakt:watchlist" to false,
            ),
            membership,
        )
    }

    @Test
    fun `local snapshot remains attached to its profile after replacement`() {
        val state = LibraryLocalState()
        val profileOneLoad = state.beginProfileLoad(profileId = 1).snapshot
        assertFalse(profileOneLoad.hasLoaded)
        assertTrue(profileOneLoad.isLoading)

        val profileOneSnapshot = assertNotNull(
            state.completeProfileLoad(
                token = profileOneLoad.token,
                activeProfileId = 1,
                items = listOf(libraryItem(id = "profile-one", savedAtEpochMs = 1L)),
            ),
        )
        assertTrue(profileOneSnapshot.hasLoaded)
        assertFalse(profileOneSnapshot.isLoading)

        val profileTwoToken = state.beginProfileLoad(profileId = 2).snapshot.token
        state.completeProfileLoad(
            token = profileTwoToken,
            activeProfileId = 2,
            items = listOf(libraryItem(id = "profile-two", savedAtEpochMs = 2L)),
        )
        val profileTwoSnapshot = state.snapshot()

        assertEquals(1, profileOneSnapshot.token.profileId)
        assertEquals(listOf("profile-one"), profileOneSnapshot.items.map { it.id })
        assertEquals(2, profileTwoSnapshot.token.profileId)
        assertEquals(listOf("profile-two"), profileTwoSnapshot.items.map { it.id })
    }

    @Test
    fun `stale profile load cannot replace current profile items`() {
        val state = LibraryLocalState()
        val staleToken = state.beginProfileLoad(profileId = 1).snapshot.token
        state.completeProfileLoad(
            token = staleToken,
            activeProfileId = 1,
            items = listOf(libraryItem(id = "old", savedAtEpochMs = 1L)),
        )
        val staleSnapshot = state.snapshot()

        val currentToken = state.beginProfileLoad(profileId = 2).snapshot.token
        state.completeProfileLoad(
            token = currentToken,
            activeProfileId = 2,
            items = listOf(libraryItem(id = "current", savedAtEpochMs = 2L)),
        )

        val staleCommit = state.completeProfileLoad(
            token = staleToken,
            activeProfileId = 1,
            items = listOf(libraryItem(id = "stale", savedAtEpochMs = 3L)),
        )

        assertNull(staleCommit)
        var stalePersistenceAccepted = false
        assertFalse(
            state.runIfContentCurrent(staleSnapshot) {
                stalePersistenceAccepted = true
            },
        )
        assertFalse(stalePersistenceAccepted)
        assertEquals(2, state.snapshot().token.profileId)
        assertEquals(listOf("current"), state.snapshot().items.map { it.id })
    }

    @Test
    fun `stale publication revision is rejected after same profile mutation`() {
        val state = LibraryLocalState()
        val token = state.beginProfileLoad(profileId = 1).snapshot.token
        state.completeProfileLoad(
            token = token,
            activeProfileId = 1,
            items = listOf(libraryItem(id = "first", savedAtEpochMs = 1L)),
        )
        val staleSnapshot = state.snapshot()
        state.upsert(libraryItem(id = "second", savedAtEpochMs = 2L))

        var committed = false
        val accepted = state.runIfCurrent(staleSnapshot) {
            committed = true
        }

        assertFalse(accepted)
        assertFalse(committed)
        assertEquals(setOf("first", "second"), state.snapshot().items.map { it.id }.toSet())
    }

    @Test
    fun `pull lifecycle does not invalidate pending local push`() {
        val state = LibraryLocalState()
        val token = state.beginProfileLoad(profileId = 1).snapshot.token
        state.completeProfileLoad(
            token = token,
            activeProfileId = 1,
            items = emptyList(),
        )
        val localSnapshot = state.upsert(libraryItem(id = "local", savedAtEpochMs = 1L))

        state.markPullStarted(token)

        assertTrue(state.isContentCurrent(localSnapshot))
    }

    @Test
    fun `server pull preserves local items awaiting push`() {
        val state = LibraryLocalState()
        val token = state.beginProfileLoad(profileId = 1).snapshot.token
        state.completeProfileLoad(
            token = token,
            activeProfileId = 1,
            items = listOf(libraryItem(id = "remote-old", savedAtEpochMs = 1L)),
        )
        state.upsert(libraryItem(id = "local-new", savedAtEpochMs = 2L))
        val pullSnapshot = assertNotNull(state.markPullStarted(token))

        val result = assertNotNull(
            state.applyServerItems(
                pullSnapshot = pullSnapshot,
                serverItems = listOf(libraryItem(id = "remote-old", savedAtEpochMs = 1L)),
            ),
        )

        assertTrue(result.preservedLocalItems)
        assertEquals(
            setOf("remote-old", "local-new"),
            result.snapshot.items.map { it.id }.toSet(),
        )
    }

    @Test
    fun `server pull preserves a local mutation made while pulling`() {
        val state = LibraryLocalState()
        val token = state.beginProfileLoad(profileId = 1).snapshot.token
        state.completeProfileLoad(
            token = token,
            activeProfileId = 1,
            items = listOf(libraryItem(id = "remote-old", savedAtEpochMs = 1L)),
        )
        val pullSnapshot = assertNotNull(state.markPullStarted(token))
        state.upsert(libraryItem(id = "local-new", savedAtEpochMs = 2L))

        val result = assertNotNull(
            state.applyServerItems(
                pullSnapshot = pullSnapshot,
                serverItems = listOf(libraryItem(id = "remote-old", savedAtEpochMs = 1L)),
            ),
        )

        assertTrue(result.preservedLocalItems)
        assertEquals(
            setOf("remote-old", "local-new"),
            result.snapshot.items.map { it.id }.toSet(),
        )
    }

    @Test
    fun `remote tracking library merges device local server items into unified items and sections`() {
        val traktMovie = libraryItem(id = "tt0133093", type = "movie", savedAtEpochMs = 10L)
        val smbMovie = libraryItem(id = "srv1:c1:m1", type = "movie", savedAtEpochMs = 20L)
        val smbSeries = libraryItem(id = "srv1:c1:s1", type = "series", savedAtEpochMs = 30L)

        val mergedItems = mergeProviderAndLocalServerItems(
            providerItems = listOf(traktMovie),
            localServerItems = listOf(smbMovie, smbSeries),
        )
        assertEquals(listOf("tt0133093", "srv1:c1:m1", "srv1:c1:s1"), mergedItems.map { it.id })

        val mergedSections = mergeProviderAndLocalServerSections(
            providerSections = listOf(
                LibrarySection(type = "movie", displayTitle = "Movies", items = listOf(traktMovie)),
            ),
            localServerItems = listOf(smbMovie, smbSeries),
        )
        assertEquals(listOf("movie", "series"), mergedSections.map { it.type })
        assertEquals(listOf("tt0133093", "srv1:c1:m1"), mergedSections.first { it.type == "movie" }.items.map { it.id })
        assertEquals(listOf("srv1:c1:s1"), mergedSections.first { it.type == "series" }.items.map { it.id })
    }

    @Test
    fun `server pull applies after local push completes`() {
        val state = LibraryLocalState()
        val token = state.beginProfileLoad(profileId = 1).snapshot.token
        state.completeProfileLoad(
            token = token,
            activeProfileId = 1,
            items = listOf(libraryItem(id = "remote-old", savedAtEpochMs = 1L)),
        )
        val localSnapshot = state.upsert(libraryItem(id = "local-new", savedAtEpochMs = 2L))
        state.markPushCompleted(localSnapshot)
        val pullSnapshot = assertNotNull(state.markPullStarted(token))

        val result = assertNotNull(
            state.applyServerItems(
                pullSnapshot = pullSnapshot,
                serverItems = listOf(libraryItem(id = "remote-new", savedAtEpochMs = 3L)),
            ),
        )

        assertFalse(result.preservedLocalItems)
        assertEquals(listOf("remote-new"), result.snapshot.items.map { it.id })
    }

    @Test
    fun `deduplicateServerLibraryItems unites duplicate SMB series across connections`() {
        val conn1Show = LibraryItem(
            id = "srv1:conn1:s1",
            type = "series",
            name = "Breaking Bad",
            tmdbId = 1396,
            poster = null,
            savedAtEpochMs = 10L,
        )
        val conn2Show = LibraryItem(
            id = "srv1:conn2:s2",
            type = "series",
            name = "Breaking Bad",
            tmdbId = 1396,
            poster = "https://img/bb.jpg",
            savedAtEpochMs = 20L,
        )
        val traktMovie = libraryItem(id = "tt0133093", type = "movie", savedAtEpochMs = 5L)

        val deduped = deduplicateServerLibraryItems(listOf(conn1Show, conn2Show, traktMovie))
        assertEquals(listOf("srv1:conn2:s2", "tt0133093"), deduped.map { it.id })

        val splitTitle1 = LibraryItem(
            id = "srv1:conn1:s3",
            type = "series",
            name = "Gomorra - Stagione 1",
            savedAtEpochMs = 15L,
        )
        val splitTitle2 = LibraryItem(
            id = "srv1:conn2:s4",
            type = "series",
            name = "Gomorra - Stagione 2",
            savedAtEpochMs = 25L,
        )
        val dedupedByTitle = deduplicateServerLibraryItems(listOf(splitTitle1, splitTitle2))
        assertEquals(listOf("srv1:conn2:s4"), dedupedByTitle.map { it.id })
    }

    private fun libraryItem(id: String, savedAtEpochMs: Long, type: String = "movie"): LibraryItem =
        LibraryItem(
            id = id,
            type = type,
            name = id,
            savedAtEpochMs = savedAtEpochMs,
        )
}
