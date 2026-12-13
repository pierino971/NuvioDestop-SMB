package com.nuvio.app.features.library

import com.nuvio.app.core.diagnostics.AppDiagnostics
import com.nuvio.app.features.cloud.CloudLibraryRepository
import com.nuvio.app.features.debrid.DebridSettingsRepository
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.servers.ServerConnection
import com.nuvio.app.features.servers.ServerItemRef
import com.nuvio.app.features.servers.ServerMatcher
import com.nuvio.app.features.servers.ServerProviders
import com.nuvio.app.features.servers.ServerRepository
import com.nuvio.app.features.servers.smb.SmbProvider
import com.nuvio.app.features.tracking.TrackingRefreshIntent
import kotlinx.coroutines.CancellationException

internal data class LibraryUpdateAllResult(
    val updatedSources: Int,
    val failedSources: Int,
)

internal data class LibraryCleanResult(
    val removedItems: Int,
    val clearedSmbIndexes: Boolean,
)

/**
 * Refreshes every enabled library source: Saved/tracking library, Cloud library (if enabled),
 * and every enabled media server (including re-indexing SMB shares).
 */
internal suspend fun updateAllLibrarySources(
    pullSaved: suspend () -> Unit = {
        LibraryRepository.pullFromServer(
            profileId = ProfileRepository.activeProfileId,
            refreshIntent = TrackingRefreshIntent.USER_INITIATED,
        )
    },
    isCloudEnabled: () -> Boolean = {
        DebridSettingsRepository.ensureLoaded()
        DebridSettingsRepository.snapshot().cloudLibraryEnabled
    },
    refreshCloud: () -> Unit = { CloudLibraryRepository.refresh() },
    enabledServers: () -> List<ServerConnection> = { ServerRepository.enabledConnections() },
    refreshServerLibraries: suspend (String) -> Unit = { ServerRepository.refreshLibraries(it) },
    reindexSmb: suspend (String) -> Unit = { connectionId ->
        val smb = (ServerProviders.forId(SmbProvider.ID) as? SmbProvider) ?: SmbProvider.shared
        smb.reindex(connectionId, retryMissingMetadata = true)
    },
    notifyServersUpdated: () -> Unit = { ServerRepository.notifyIndexUpdated() },
): LibraryUpdateAllResult {
    var updatedSources = 0
    var failedSources = 0

    try {
        pullSaved()
        updatedSources++
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        AppDiagnostics.recordError("LibraryMaintenance", "Failed to refresh Saved library", error)
        failedSources++
    }

    if (isCloudEnabled()) {
        try {
            refreshCloud()
            updatedSources++
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            AppDiagnostics.recordError("LibraryMaintenance", "Failed to refresh Cloud library", error)
            failedSources++
        }
    }

    val servers = enabledServers()
    for (connection in servers) {
        try {
            refreshServerLibraries(connection.id)
            if (connection.providerId == SmbProvider.ID) {
                val hasIndexedLibraries = connection.libraries.isEmpty() || connection.selectedLibraries.isNotEmpty()
                if (hasIndexedLibraries) {
                    reindexSmb(connection.id)
                }
            }
            updatedSources++
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            AppDiagnostics.recordError("LibraryMaintenance", "Failed to update server ${connection.name}", error)
            failedSources++
        }
    }

    if (servers.isNotEmpty()) {
        notifyServersUpdated()
    }

    return LibraryUpdateAllResult(
        updatedSources = updatedSources,
        failedSources = failedSources,
    )
}

/**
 * Cleans orphaned/missing media server items and stale caches while preserving the user's
 * Saved library (both manually saved titles and valid indexed items from connected servers).
 */
internal suspend fun cleanLibrary(
    enabledServers: () -> List<ServerConnection> = { ServerRepository.enabledConnections() },
    pruneOrphanedSavedServerItems: ((ServerItemRef) -> Boolean) -> Int = { predicate ->
        LibraryRepository.pruneServerItems(predicate)
    },
    serverItemCountForConnection: (String) -> Int = { connectionId ->
        LibraryRepository.serverItemCount(connectionId)
    },
    cleanSmbProvider: suspend (List<ServerConnection>) -> Int = { connections ->
        val smb = (ServerProviders.forId(SmbProvider.ID) as? SmbProvider) ?: SmbProvider.shared
        smb.cleanStaleData(connections)
    },
    clearServerMatcher: () -> Unit = { ServerMatcher.shared.clear() },
    notifyServersUpdated: () -> Unit = { ServerRepository.notifyIndexUpdated() },
): LibraryCleanResult {
    val activeConnections = enabledServers()
    val enabledConnectionIds = activeConnections.mapTo(mutableSetOf()) { it.id }
    val smbConnections = activeConnections.filter { it.providerId == SmbProvider.ID }

    val prunedOrphans = pruneOrphanedSavedServerItems { ref -> ref.connectionId !in enabledConnectionIds }
    val beforeCounts = smbConnections.associate { it.id to serverItemCountForConnection(it.id) }

    val cleanedSmbCaches = cleanSmbProvider(activeConnections)

    val prunedMissingSmbItems = smbConnections.sumOf { conn ->
        val before = beforeCounts[conn.id] ?: 0
        val after = serverItemCountForConnection(conn.id)
        (before - after).coerceAtLeast(0)
    }
    clearServerMatcher()
    if (prunedOrphans > 0 || prunedMissingSmbItems > 0 || cleanedSmbCaches > 0) {
        notifyServersUpdated()
    }
    return LibraryCleanResult(
        removedItems = prunedOrphans + prunedMissingSmbItems,
        clearedSmbIndexes = cleanedSmbCaches > 0,
    )
}

/**
 * Clears locally saved library items and cached SMB indexes while keeping server connections and
 * cloud accounts connected.
 */
internal fun cleanAllLibraryData(
    clearLocalLibrary: () -> Int = { LibraryRepository.clearAllLocalItems() },
    clearSmbIndexes: () -> Int = {
        val smb = (ServerProviders.forId(SmbProvider.ID) as? SmbProvider) ?: SmbProvider.shared
        smb.clearCachedIndexes()
    },
    clearServerMatcher: () -> Unit = { ServerMatcher.shared.clear() },
): LibraryCleanResult {
    val removedItems = clearLocalLibrary()
    val clearedIndexes = clearSmbIndexes()
    clearServerMatcher()
    return LibraryCleanResult(
        removedItems = removedItems,
        clearedSmbIndexes = clearedIndexes > 0,
    )
}
