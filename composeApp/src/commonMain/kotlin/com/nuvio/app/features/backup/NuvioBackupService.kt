package com.nuvio.app.features.backup

import com.nuvio.app.core.build.AppVersionPolicy
import com.nuvio.app.core.sync.mariadb.MariaDbAddonEntryDto
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.favorites.FavoriteItem
import com.nuvio.app.features.favorites.FavoritesRepository
import com.nuvio.app.features.library.LibraryClock
import com.nuvio.app.features.library.LibraryItem
import com.nuvio.app.features.library.LibraryRepository
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.servers.ServerConnection
import com.nuvio.app.features.servers.ServerItemRef
import com.nuvio.app.features.servers.ServerRepository
import com.nuvio.app.features.servers.smb.SmbCredentials
import com.nuvio.app.features.servers.smb.SmbProvider
import com.nuvio.app.features.servers.tailscale.TAILNET_PEER_PROVIDER_ID
import kotlin.random.Random

internal object NuvioBackupService {
    private val LOOPBACK_URL_REGEX = Regex("""^http://127\.0\.0\.1:\d+/.*$""")

    fun buildExportPayload(
        options: BackupExportOptions = BackupExportOptions(),
        profileId: Int = ProfileRepository.activeProfileId,
        nowEpochMs: Long = LibraryClock.nowEpochMs(),
        libraryItemsProvider: (Int) -> List<LibraryItem> = { LibraryRepository.exportAllLocalItems(it) },
        favoritesProvider: (Int) -> List<FavoriteItem> = { FavoritesRepository.snapshotItems(it) },
        connectionsProvider: () -> List<ServerConnection> = {
            ServerRepository.ensureLoaded()
            ServerRepository.uiState.value.connections
        },
        tokenProvider: (String) -> String? = ServerRepository::tokenFor,
        addonsProvider: (Int) -> List<MariaDbAddonEntryDto> = AddonRepository::exportForMariaDb,
    ): NuvioBackupPayload {
        val allConnections = connectionsProvider()
        val tailnetConnectionIds = allConnections
            .asSequence()
            .filter { it.providerId == TAILNET_PEER_PROVIDER_ID }
            .map { it.id }
            .toSet()

        val exportedServers = if (options.includeServers) {
            allConnections
                .filterNot { it.providerId == TAILNET_PEER_PROVIDER_ID }
                .map { conn ->
                    NuvioBackupServerEntry(
                        originalConnectionId = conn.id,
                        providerId = conn.providerId,
                        name = conn.name,
                        address = conn.address,
                        remoteServerId = conn.remoteServerId,
                        remoteUserId = conn.remoteUserId,
                        userName = conn.userName,
                        libraries = conn.libraries,
                        enabled = conn.enabled,
                        useCatalogMetadata = conn.useCatalogMetadata,
                        importWatchState = conn.importWatchState,
                        token = if (options.includeCredentials) tokenProvider(conn.id) else null,
                    )
                }
        } else {
            null
        }

        val exportedLibrary = if (options.includeLibrary) {
            libraryItemsProvider(profileId)
                .filterNot { item ->
                    val connId = ServerItemRef.parse(item.id)?.connectionId
                    connId != null && connId in tailnetConnectionIds
                }
                .map(::sanitizeLibraryItemForExport)
        } else {
            null
        }

        val exportedFavorites = if (options.includeFavorites) {
            favoritesProvider(profileId)
                .map(::sanitizeFavoriteForExport)
        } else {
            null
        }

        val exportedAddons = if (options.includeAddons) {
            addonsProvider(profileId).map { dto ->
                NuvioBackupAddonEntry(
                    manifestUrl = dto.manifestUrl,
                    name = dto.name,
                    enabled = dto.enabled,
                    sortOrder = dto.sortOrder,
                )
            }
        } else {
            null
        }

        val hasCredentials = options.includeServers &&
            options.includeCredentials &&
            exportedServers.orEmpty().any { !it.token.isNullOrEmpty() }

        return NuvioBackupPayload(
            version = NUVIO_BACKUP_VERSION,
            exportedAtEpochMs = nowEpochMs,
            appVersion = runCatching { AppVersionPolicy.displayVersionName }.getOrDefault(""),
            includesCredentials = hasCredentials,
            libraryItems = exportedLibrary,
            favorites = exportedFavorites,
            mediaServers = exportedServers,
            addons = exportedAddons,
        )
    }

    fun applyImportPayload(
        payload: NuvioBackupPayload,
        mode: BackupImportMode = BackupImportMode.MERGE,
        profileId: Int = ProfileRepository.activeProfileId,
        connectionsProvider: () -> List<ServerConnection> = {
            ServerRepository.ensureLoaded()
            ServerRepository.uiState.value.connections
        },
        tokenProvider: (String) -> String? = ServerRepository::tokenFor,
        storeServer: (ServerConnection, String) -> Unit = ServerRepository::store,
        removeServer: (String) -> Unit = ServerRepository::remove,
        importLibrary: (List<LibraryItem>, Boolean, Int) -> Int = { items, replace, pid ->
            LibraryRepository.importBackupItems(items, replace, pid)
        },
        importFavorites: (List<FavoriteItem>, Boolean, Int) -> Int = { items, replace, pid ->
            FavoritesRepository.importItems(items, replace, pid)
        },
        existingAddonsProvider: (Int) -> List<MariaDbAddonEntryDto> = AddonRepository::exportForMariaDb,
        applyAddons: (Int, List<MariaDbAddonEntryDto>) -> Unit = AddonRepository::applyMariaDbAddons,
        notifyServersUpdated: () -> Unit = ServerRepository::notifyIndexUpdated,
    ): BackupImportSummary {
        val replace = mode == BackupImportMode.REPLACE
        val connectionIdRemap = linkedMapOf<String, String>()
        var serversImported = 0

        // 1. Media servers (build connectionIdRemap first so srv1: items can be remapped!)
        val incomingServers = payload.mediaServers
            ?.filterNot { it.providerId == TAILNET_PEER_PROVIDER_ID }
        if (incomingServers != null) {
            val currentConnections = connectionsProvider()
            val preImportTokensByConnId = currentConnections
                .filterNot { it.providerId == TAILNET_PEER_PROVIDER_ID }
                .associate { conn -> conn.id to tokenProvider(conn.id) }
            if (replace) {
                currentConnections
                    .filterNot { it.providerId == TAILNET_PEER_PROVIDER_ID }
                    .forEach { removeServer(it.id) }
            }
            val existingAfterReplace = if (replace) emptyList() else currentConnections
            val usedIds = existingAfterReplace.mapTo(mutableSetOf()) { it.id }

            fun findMatchingConnection(
                candidates: List<ServerConnection>,
                entry: NuvioBackupServerEntry,
            ): ServerConnection? = candidates.firstOrNull { conn ->
                conn.providerId == entry.providerId &&
                    ((conn.remoteServerId == entry.remoteServerId && conn.remoteUserId == entry.remoteUserId) ||
                        (conn.address.equals(entry.address, ignoreCase = true) && conn.remoteUserId == entry.remoteUserId))
            }

            for (entry in incomingServers) {
                val match = findMatchingConnection(existingAfterReplace, entry)
                val preImportMatch = match ?: findMatchingConnection(currentConnections, entry)
                val targetId = when {
                    match != null -> match.id
                    entry.originalConnectionId.isNotBlank() && entry.originalConnectionId !in usedIds ->
                        entry.originalConnectionId
                    else -> generateId("c", usedIds)
                }
                usedIds += targetId
                val credentialRef = match?.credentialRef ?: generateId("k", emptySet())
                val preservedToken = preImportMatch?.let { preImportTokensByConnId[it.id] }
                val resolvedToken = when {
                    entry.token != null -> entry.token
                    !preservedToken.isNullOrEmpty() -> preservedToken
                    entry.providerId == SmbProvider.ID && entry.remoteUserId.equals("guest", ignoreCase = true) ->
                        SmbCredentials(guest = true).encode()
                    else -> ""
                }
                val connection = ServerConnection(
                    id = targetId,
                    providerId = entry.providerId,
                    name = entry.name,
                    address = entry.address,
                    remoteServerId = entry.remoteServerId,
                    remoteUserId = entry.remoteUserId,
                    userName = entry.userName.orEmpty(),
                    credentialRef = credentialRef,
                    libraries = entry.libraries,
                    enabled = entry.enabled,
                    useCatalogMetadata = entry.useCatalogMetadata,
                    importWatchState = entry.importWatchState,
                )
                storeServer(connection, resolvedToken)
                if (entry.originalConnectionId.isNotBlank()) {
                    connectionIdRemap[entry.originalConnectionId] = targetId
                }
                serversImported++
            }
            if (serversImported > 0 || replace) {
                notifyServersUpdated()
            }
        }

        // 2. Library items (with srv1: connection ID remap)
        val libraryImported = payload.libraryItems?.let { rawItems ->
            val remapped = rawItems.map { item ->
                val nextId = remapServerItemId(item.id, connectionIdRemap)
                if (nextId == item.id) item else item.copy(id = nextId)
            }
            importLibrary(remapped, replace, profileId)
        } ?: 0

        // 3. Favorites (with srv1: connection ID remap)
        val favoritesImported = payload.favorites?.let { rawFavs ->
            val remapped = rawFavs.map { fav ->
                val nextId = remapServerItemId(fav.id, connectionIdRemap)
                if (nextId == fav.id) fav else fav.copy(id = nextId)
            }
            importFavorites(remapped, replace, profileId)
        } ?: 0

        // 4. Addons
        val addonsImported = payload.addons?.let { rawAddons ->
            val incomingDtos = rawAddons.mapIndexed { idx, entry ->
                MariaDbAddonEntryDto(
                    manifestUrl = entry.manifestUrl.trim(),
                    name = entry.name,
                    enabled = entry.enabled,
                    sortOrder = entry.sortOrder.takeIf { it >= 0 } ?: idx,
                )
            }.filter { it.manifestUrl.isNotBlank() }

            if (replace) {
                applyAddons(profileId, incomingDtos)
            } else {
                val existing = existingAddonsProvider(profileId)
                val mergedByUrl = linkedMapOf<String, MariaDbAddonEntryDto>()
                existing.sortedBy { it.sortOrder }.forEach { dto ->
                    mergedByUrl[dto.manifestUrl.trim().lowercase()] = dto
                }
                incomingDtos.sortedBy { it.sortOrder }.forEach { dto ->
                    val key = dto.manifestUrl.trim().lowercase()
                    val prev = mergedByUrl[key]
                    mergedByUrl[key] = if (prev == null) {
                        dto.copy(sortOrder = mergedByUrl.size)
                    } else {
                        prev.copy(
                            name = dto.name ?: prev.name,
                            enabled = dto.enabled,
                        )
                    }
                }
                val finalAddons = mergedByUrl.values.mapIndexed { idx, dto -> dto.copy(sortOrder = idx) }
                applyAddons(profileId, finalAddons)
            }
            incomingDtos.size
        } ?: 0

        return BackupImportSummary(
            libraryImported = libraryImported,
            favoritesImported = favoritesImported,
            serversImported = serversImported,
            addonsImported = addonsImported,
            remappedConnectionIds = connectionIdRemap.toMap(),
        )
    }

    internal fun remapServerItemId(
        rawId: String,
        connectionIdRemap: Map<String, String>,
    ): String {
        if (connectionIdRemap.isEmpty()) return rawId
        val ref = ServerItemRef.parse(rawId) ?: return rawId
        val mappedConnId = connectionIdRemap[ref.connectionId] ?: return rawId
        if (mappedConnId == ref.connectionId) return rawId
        return ServerItemRef(mappedConnId, ref.itemId).encode()
    }

    fun suggestedFileName(epochMs: Long = LibraryClock.nowEpochMs()): String =
        "nuvio-backup-$epochMs.json"

    private fun sanitizeUrl(url: String?): String? =
        url?.takeUnless { LOOPBACK_URL_REGEX.matches(it) }

    private fun sanitizeLibraryItemForExport(item: LibraryItem): LibraryItem =
        item.copy(
            poster = sanitizeUrl(item.poster),
            banner = sanitizeUrl(item.banner),
            logo = sanitizeUrl(item.logo),
            rawPosterUrl = sanitizeUrl(item.rawPosterUrl),
            landscapePoster = sanitizeUrl(item.landscapePoster),
        )

    private fun sanitizeFavoriteForExport(item: FavoriteItem): FavoriteItem =
        item.copy(
            poster = sanitizeUrl(item.poster),
            banner = sanitizeUrl(item.banner),
            logo = sanitizeUrl(item.logo),
            rawPosterUrl = sanitizeUrl(item.rawPosterUrl),
            landscapePoster = sanitizeUrl(item.landscapePoster),
        )

    private fun generateId(prefix: String, existing: Set<String>): String {
        while (true) {
            val candidate = prefix + (0 until 15).joinToString("") { Random.nextInt(16).toString(16) }
            if (candidate !in existing) return candidate
        }
    }
}
