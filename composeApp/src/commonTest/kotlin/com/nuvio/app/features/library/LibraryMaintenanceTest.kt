package com.nuvio.app.features.library

import com.nuvio.app.features.servers.ServerConnection
import com.nuvio.app.features.servers.smb.SmbProvider
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LibraryMaintenanceTest {
    @Test
    fun `clearAll removes all items and only queues cloud deletes for non-server titles`() {
        val state = LibraryLocalState()
        val token = state.beginProfileLoad(1).snapshot.token
        state.completeProfileLoad(
            token = token,
            activeProfileId = 1,
            items = listOf(
                LibraryItem(id = "tt0133093", type = "movie", name = "The Matrix", savedAtEpochMs = 1L),
                LibraryItem(id = "srv1:c1:m1", type = "movie", name = "Home Movie", savedAtEpochMs = 2L),
            ),
            deltaCursorEventId = 0L,
            deltaInitialized = true,
            pendingUpsertKeys = emptyList(),
            pendingDeleteKeys = emptyList(),
        )

        val mutation = state.clearAll()

        assertEquals(2, mutation.affectedCount)
        assertTrue(mutation.snapshot.items.isEmpty())
        assertEquals(listOf("tt0133093"), mutation.snapshot.pendingDeleteKeys.map { it.contentId })
        assertTrue(mutation.snapshot.pendingUpsertKeys.isEmpty())
    }

    @Test
    fun `updateAllLibrarySources refreshes saved, cloud, servers, and reindexes SMB`() = runTest {
        val calls = mutableListOf<String>()
        val result = updateAllLibrarySources(
            pullSaved = { calls += "saved" },
            isCloudEnabled = { true },
            refreshCloud = { calls += "cloud" },
            enabledServers = {
                listOf(
                    ServerConnection(
                        id = "c-smb",
                        providerId = SmbProvider.ID,
                        name = "NAS",
                        address = "smb://nas/Media",
                        remoteServerId = "nas:445/media",
                        remoteUserId = "guest",
                        userName = "Guest",
                        credentialRef = "k1",
                    ),
                    ServerConnection(
                        id = "c-jf",
                        providerId = "jellyfin",
                        name = "Jellyfin",
                        address = "http://nas:8096",
                        remoteServerId = "jf-1",
                        remoteUserId = "u1",
                        userName = "user",
                        credentialRef = "k2",
                    ),
                )
            },
            refreshServerLibraries = { id ->
                calls += "server:$id"
                if (id == "c-jf") error("unreachable")
            },
            reindexSmb = { id -> calls += "reindex:$id" },
            notifyServersUpdated = { calls += "notify" },
        )

        assertEquals(listOf("saved", "cloud", "server:c-smb", "reindex:c-smb", "server:c-jf", "notify"), calls)
        assertEquals(3, result.updatedSources)
        assertEquals(1, result.failedSources)
    }

    @Test
    fun `cleanAllLibraryData wipes local items, SMB indexes, and matcher cache`() {
        var clearedMatcher = false
        val result = cleanAllLibraryData(
            clearLocalLibrary = { 14 },
            clearSmbIndexes = { 2 },
            clearServerMatcher = { clearedMatcher = true },
        )

        assertEquals(14, result.removedItems)
        assertTrue(result.clearedSmbIndexes)
        assertTrue(clearedMatcher)
    }
}
