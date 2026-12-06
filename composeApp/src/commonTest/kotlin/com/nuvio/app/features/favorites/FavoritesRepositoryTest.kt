package com.nuvio.app.features.favorites

import com.nuvio.app.features.servers.ServerItemRef
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FavoritesRepositoryTest {
    private val inMemoryStore = mutableMapOf<Int, StoredFavoritesPayload>()
    private var clockMs = 1_000L
    private var currentProfileId = 1

    private fun setupIsolatedRepository() {
        inMemoryStore.clear()
        clockMs = 1_000L
        currentProfileId = 1
        FavoritesRepository.clearLocalState()
        FavoritesRepository.nowEpochMsProvider = { clockMs }
        FavoritesRepository.activeProfileIdProvider = { currentProfileId }
        FavoritesRepository.storageLoader = { profileId -> inMemoryStore[profileId] ?: StoredFavoritesPayload() }
        FavoritesRepository.storageSaver = { profileId, payload -> inMemoryStore[profileId] = payload }
    }

    @AfterTest
    fun tearDown() {
        FavoritesRepository.nowEpochMsProvider = { com.nuvio.app.features.library.LibraryClock.nowEpochMs() }
        FavoritesRepository.activeProfileIdProvider = { com.nuvio.app.features.profiles.ProfileRepository.activeProfileId }
        FavoritesRepository.storageLoader = FavoritesStorage::loadPayload
        FavoritesRepository.storageSaver = FavoritesStorage::savePayload
        FavoritesRepository.clearLocalState()
    }

    @Test
    fun `supports films and TV series and matches across SMB and addon IDs via tmdbId and imdbId`() {
        setupIsolatedRepository()

        val smbMovie = FavoriteItem(
            id = ServerItemRef("c-smb", "m-matrix").encode(),
            type = "movie",
            name = "The Matrix",
            imdbId = "tt0133093",
            tmdbId = 603,
            favoritedAtEpochMs = 1_000L,
        )
        assertTrue(FavoritesRepository.toggle(smbMovie))
        assertTrue(FavoritesRepository.isFavorite(smbMovie.id, "movie"))
        // Cross-source match from Stremio/addon IMDb ID
        assertTrue(FavoritesRepository.isFavorite("tt0133093", "movie"))
        // Cross-source match from TMDB ID
        assertTrue(FavoritesRepository.isFavorite("tmdb:603", "movie"))
        // Must NOT match series with same numeric ID
        assertFalse(FavoritesRepository.isFavorite("tmdb:603", "series"))

        // TV series types ("series", "tv", "show") all canonicalize together
        val tvShow = FavoriteItem(
            id = "tt0903747",
            type = "tv",
            name = "Breaking Bad",
            tmdbId = 1396,
            favoritedAtEpochMs = 2_000L,
        )
        assertTrue(FavoritesRepository.toggle(tvShow))
        assertTrue(FavoritesRepository.isFavorite("tt0903747", "series"))
        assertTrue(FavoritesRepository.isFavorite("tmdb:1396", "show"))

        // Unsupported type (e.g. channel) is rejected
        val unsupported = FavoriteItem(
            id = "live-1",
            type = "channel",
            name = "News TV",
            favoritedAtEpochMs = 3_000L,
        )
        assertFalse(FavoritesRepository.toggle(unsupported))
        assertFalse(FavoritesRepository.isFavorite("live-1", "channel"))

        // Toggling off using addon ID removes the SMB favorite cleanly
        clockMs = 5_000L
        assertFalse(
            FavoritesRepository.toggle(
                FavoriteItem(id = "tt0133093", type = "movie", name = "The Matrix", favoritedAtEpochMs = 0L),
            ),
        )
        assertFalse(FavoritesRepository.isFavorite(smbMovie.id, "movie"))
        assertFalse(FavoritesRepository.isFavorite("tt0133093", "movie"))
    }

    @Test
    fun `tombstone last-write-wins merge works cleanly for MariaDB sync`() {
        setupIsolatedRepository()

        // Device A favorites Movie 1 at t=1000 and Series 1 at t=2000
        clockMs = 1_000L
        FavoritesRepository.toggle(
            FavoriteItem(id = "tt0133093", type = "movie", name = "The Matrix", tmdbId = 603, favoritedAtEpochMs = 0L),
        )
        clockMs = 2_000L
        FavoritesRepository.toggle(
            FavoriteItem(id = "tt0903747", type = "series", name = "Breaking Bad", tmdbId = 1396, favoritedAtEpochMs = 0L),
        )

        // Device B unfavorites Movie 1 at t=3000 and favorites Movie 2 at t=3500
        val remotePayload = StoredFavoritesPayload(
            items = listOf(
                FavoriteItem(id = "tt1375666", type = "movie", name = "Inception", tmdbId = 27205, favoritedAtEpochMs = 3_500L),
            ),
            tombstones = listOf(
                FavoriteTombstone(
                    key = "movie:tt0133093",
                    deletedAtEpochMs = 3_000L,
                    canonicalType = "movie",
                    imdbId = "tt0133093",
                    tmdbId = 603,
                ),
            ),
        )

        FavoritesRepository.mergeFromMariaDbJson(
            profileId = 1,
            remoteJson = FavoritesPayloadCodec.encode(remotePayload),
        )

        assertFalse(FavoritesRepository.isFavorite("tt0133093", "movie"), "Newer remote tombstone must remove Movie 1")
        assertTrue(FavoritesRepository.isFavorite("tt0903747", "series"), "Local Series 1 must survive")
        assertTrue(FavoritesRepository.isFavorite("tt1375666", "movie"), "Remote Movie 2 must be added")

        // Device A re-favorites Movie 1 at t=4000 (newer than tombstone at t=3000)
        clockMs = 4_000L
        FavoritesRepository.toggle(
            FavoriteItem(id = "tt0133093", type = "movie", name = "The Matrix", tmdbId = 603, favoritedAtEpochMs = 0L),
        )
        // Re-merging the older remote payload with tombstone t=3000 must NOT delete the newer favorite at t=4000!
        FavoritesRepository.mergeFromMariaDbJson(
            profileId = 1,
            remoteJson = FavoritesPayloadCodec.encode(remotePayload),
        )
        assertTrue(FavoritesRepository.isFavorite("tt0133093", "movie"), "Newer re-favorite must beat older tombstone")
    }

    @Test
    fun `favorites are isolated per profile`() {
        setupIsolatedRepository()

        currentProfileId = 1
        FavoritesRepository.onProfileChanged(1)
        FavoritesRepository.toggle(
            FavoriteItem(id = "tt0133093", type = "movie", name = "The Matrix", favoritedAtEpochMs = 1_000L),
        )
        assertEquals(1, FavoritesRepository.uiState.value.items.size)

        currentProfileId = 2
        FavoritesRepository.onProfileChanged(2)
        assertEquals(0, FavoritesRepository.uiState.value.items.size)
        FavoritesRepository.toggle(
            FavoriteItem(id = "tt0903747", type = "series", name = "Breaking Bad", favoritedAtEpochMs = 2_000L),
        )
        assertEquals(listOf("tt0903747"), FavoritesRepository.uiState.value.items.map { it.id })

        currentProfileId = 1
        FavoritesRepository.onProfileChanged(1)
        assertEquals(listOf("tt0133093"), FavoritesRepository.uiState.value.items.map { it.id })
    }

    @Test
    fun `replace import creates tombstones so MariaDB sync does not resurrect removed favorites and inactive profile sync does not leak into uiState`() {
        setupIsolatedRepository()

        clockMs = 1_000L
        FavoritesRepository.toggle(
            FavoriteItem(id = "tt0133093", type = "movie", name = "The Matrix", tmdbId = 603, favoritedAtEpochMs = 0L),
        )
        val remoteBeforeReplace = FavoritesRepository.exportForMariaDbJson(profileId = 1)

        // Replace profile 1 favorites with a different movie at t=5000
        clockMs = 5_000L
        FavoritesRepository.importItems(
            importedItems = listOf(
                FavoriteItem(id = "tt1375666", type = "movie", name = "Inception", tmdbId = 27205, favoritedAtEpochMs = 4_000L),
            ),
            replace = true,
            profileId = 1,
        )
        assertFalse(FavoritesRepository.isFavorite("tt0133093", "movie"))
        assertTrue(FavoritesRepository.isFavorite("tt1375666", "movie"))

        // Merging stale MariaDB payload that still contains The Matrix (t=1000) must NOT resurrect it!
        FavoritesRepository.mergeFromMariaDbJson(profileId = 1, remoteJson = remoteBeforeReplace)
        assertFalse(FavoritesRepository.isFavorite("tt0133093", "movie"), "Replaced favorite must not resurrect on MariaDB sync")
        assertTrue(FavoritesRepository.isFavorite("tt1375666", "movie"))

        // Merging remote favorites for inactive profile 2 must NOT leak into active profile 1's UI state
        val profile2Payload = FavoritesPayloadCodec.encode(
            StoredFavoritesPayload(
                items = listOf(
                    FavoriteItem(id = "tt0903747", type = "series", name = "Breaking Bad", tmdbId = 1396, favoritedAtEpochMs = 6_000L),
                ),
            ),
        )
        FavoritesRepository.mergeFromMariaDbJson(profileId = 2, remoteJson = profile2Payload)
        assertEquals(listOf("tt1375666"), FavoritesRepository.uiState.value.items.map { it.id })
        assertEquals(listOf("tt0903747"), FavoritesRepository.snapshotItems(profileId = 2).map { it.id })
    }
}
