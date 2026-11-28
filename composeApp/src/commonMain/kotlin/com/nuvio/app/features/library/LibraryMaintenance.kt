package com.nuvio.app.features.library

import com.nuvio.app.features.cloud.CloudLibraryRepository
import com.nuvio.app.features.debrid.DebridSettingsRepository
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.servers.ServerConnection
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
        smb.reindex(connectionId)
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
    } catch (_: Throwable) {
        failedSources++
    }

    if (isCloudEnabled()) {
        try {
            refreshCloud()
            updatedSources++
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            failedSources++
        }
    }

    val servers = enabledServers()
    for (connection in servers) {
        try {
            refreshServerLibraries(connection.id)
            if (connection.providerId == SmbProvider.ID) {
                reindexSmb(connection.id)
            }
            updatedSources++
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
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
