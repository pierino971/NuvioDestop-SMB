package com.nuvio.app.features.library

import com.nuvio.app.features.servers.ServerConnection
import com.nuvio.app.features.servers.ServerItemRef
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

    @Test
    fun `pruneServerItems preserves manually saved titles and never queues cloud deletes`() {
        val state = LibraryLocalState()
        val token = state.beginProfileLoad(1).snapshot.token
        state.completeProfileLoad(
            token = token,
            activeProfileId = 1,
            items = listOf(
                LibraryItem(id = "tt0133093", type = "movie", name = "The Matrix", savedAtEpochMs = 1L),
                LibraryItem(id = "tt1375666", type = "movie", name = "Inception", savedAtEpochMs = 2L),
                LibraryItem(id = "srv1:c1:m1", type = "movie", name = "Active NAS Movie", savedAtEpochMs = 3L),
                LibraryItem(id = "srv1:c2:m2", type = "movie", name = "Removed NAS Movie", savedAtEpochMs = 4L),
            ),
            deltaCursorEventId = 0L,
            deltaInitialized = true,
            pendingUpsertKeys = emptyList(),
            pendingDeleteKeys = emptyList(),
        )

        val mutation = state.pruneServerItems { ref -> ref.connectionId == "c2" }

        assertEquals(1, mutation.affectedCount)
        assertEquals(
            listOf("tt0133093", "tt1375666", "srv1:c1:m1"),
            mutation.snapshot.items.map { it.id },
        )
        assertTrue(mutation.snapshot.pendingDeleteKeys.isEmpty())
    }

    @Test
    fun `cleanLibrary preserves saved items, prunes orphaned server entries, and cleans SMB stale data`() = runTest {
        var clearedMatcher = false
        var notified = false
        val prunedIds = mutableListOf<String>()
        val activeConn = ServerConnection(
            id = "c-active",
            providerId = SmbProvider.ID,
            name = "NAS · Disk1",
            address = "smb://nas/Disk1",
            remoteServerId = "nas:445/disk1",
            remoteUserId = "guest",
            userName = "Guest",
            credentialRef = "k1",
            enabled = true,
        )
        val items = mutableListOf(
            LibraryItem(id = "tt0133093", type = "movie", name = "Manual Saved Movie", savedAtEpochMs = 1L),
            LibraryItem(id = "srv1:c-active:m1", type = "movie", name = "Active Movie", savedAtEpochMs = 2L),
            LibraryItem(id = "srv1:c-active:m-deleted", type = "movie", name = "Deleted File", savedAtEpochMs = 3L),
            LibraryItem(id = "srv1:c-disabled:m2", type = "movie", name = "Disabled Server Movie", savedAtEpochMs = 4L),
            LibraryItem(id = "srv1:c-deleted:m3", type = "movie", name = "Orphaned Server Movie", savedAtEpochMs = 5L),
        )

        val result = cleanLibrary(
            enabledServers = { listOf(activeConn) },
            pruneOrphanedSavedServerItems = { predicate ->
                val toRemove = items.filter { item ->
                    val ref = ServerItemRef.parse(item.id)
                    ref != null && predicate(ref)
                }
                prunedIds += toRemove.map { it.id }
                items.removeAll(toRemove)
                toRemove.size
            },
            serverItemCountForConnection = { connId ->
                items.count { ServerItemRef.parse(it.id)?.connectionId == connId }
            },
            cleanSmbProvider = { conns ->
                assertEquals(listOf(activeConn), conns)
                // Simulate re-index removing deleted file from c-active
                items.removeAll { it.id == "srv1:c-active:m-deleted" }
                1
            },
            clearServerMatcher = { clearedMatcher = true },
            notifyServersUpdated = { notified = true },
        )

        assertEquals(listOf("srv1:c-disabled:m2", "srv1:c-deleted:m3"), prunedIds)
        assertEquals(listOf("tt0133093", "srv1:c-active:m1"), items.map { it.id })
        assertEquals(3, result.removedItems)
        assertTrue(result.clearedSmbIndexes)
        assertTrue(clearedMatcher)
        assertTrue(notified)
    }
}
