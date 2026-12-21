package com.nuvio.app.features.servers

import com.nuvio.app.features.servers.emby.EmbyProvider
import com.nuvio.app.features.servers.jellyfin.JellyfinProvider
import com.nuvio.app.features.servers.plex.PlexProvider
import com.nuvio.app.features.servers.silo.SiloProvider
import com.nuvio.app.features.servers.smb.SmbPlatformBackend
import com.nuvio.app.features.servers.smb.SmbProvider
import com.nuvio.app.features.servers.tailscale.TailnetPlatformService
import com.nuvio.app.features.tracking.TrackingExternalIds
import kotlinx.coroutines.CancellationException

enum class ServerCapability {
    SEARCH,
    EXTERNAL_ID_LOOKUP,
    USER_STATE_READ,
    USER_STATE_WRITE,
    TRANSCODING,
}

interface ServerProvider {
    val id: String
    val displayName: String
    val capabilities: Set<ServerCapability>
    val minimumVersion: String

    suspend fun signIn(address: String, username: String, password: String): ServerSignIn = unsupported()

    suspend fun libraries(session: ServerSession): List<ServerLibrary>

    suspend fun libraryPage(
        session: ServerSession,
        library: ServerLibrary,
        start: Int,
        limit: Int,
    ): ServerPage<ServerTitle>

    suspend fun details(session: ServerSession, itemId: String): ServerItemDetails

    suspend fun candidates(session: ServerSession, itemId: String): List<ServerCandidate>

    suspend fun fileDetails(
        session: ServerSession,
        itemId: String,
        season: Int? = null,
        episode: Int? = null,
    ): ServerItemFileDetails? = null

    suspend fun preparePlayback(session: ServerSession, request: ServerPlaybackRequest): ServerPlaybackSession

    suspend fun report(session: ServerSession, playback: ServerPlaybackSession, event: ServerPlaybackEvent) = Unit

    suspend fun signOut(session: ServerSession) = Unit

    /** True when [session]'s token runs out soon and is better renewed before the next request. */
    fun renewalDue(session: ServerSession): Boolean = false

    /**
     * A renewed token for [session], ahead of time when [failure] is null, or null when renewing would not help.
     * Throws [ServerFailure.AUTH_REQUIRED] once the server has ended the sign-in.
     */
    suspend fun renewToken(session: ServerSession, failure: ServerException?): String? = null

    /** False when this provider holds device-local LAN connections that must not be uploaded to cloud sync. */
    val syncsWithAccount: Boolean
        get() = true

    /** False when connections for this provider are auto-discovered (e.g. Tailscale peers) rather than manually added. */
    val supportsManualAdd: Boolean
        get() = true

    /** False when signing in again already supplies the complete user-chosen library selection. */
    val preservesLibrarySelectionOnReconnect: Boolean
        get() = true

    /** Applies a library selection toggle, letting providers enforce non-overlapping folder rules. */
    fun updateLibrarySelection(
        libraries: List<ServerLibrary>,
        libraryId: String,
        selected: Boolean,
    ): List<ServerLibrary> = libraries.map {
        if (it.id == libraryId) it.copy(selected = selected) else it
    }

    /** Monotonic catalog version (e.g. local index timestamp) used to invalidate cached Home rows on re-index. */
    fun catalogVersion(connectionId: String): Long = 0L

    /** The copy of [token] uploaded to the Nuvio account. */
    fun tokenForAccount(token: String): String = token

    /** True when the device's [local] token should stay although the account holds [fromAccount]. */
    fun keepsLocalToken(local: String, fromAccount: String): Boolean = false

    /** False when a renewal from [previous] to [renewed] doesn't need uploading to the account. */
    fun renewalChangesAccount(previous: String, renewed: String): Boolean = true

    suspend fun collectionPage(
        session: ServerSession,
        collectionId: String,
        start: Int,
        limit: Int,
    ): ServerPage<ServerTitle> = unsupported()

    suspend fun search(
        session: ServerSession,
        kind: ServerMediaKind,
        libraries: List<ServerLibrary>,
        query: String,
        limit: Int,
    ): List<ServerTitle> = unsupported()

    suspend fun resumeItems(session: ServerSession, limit: Int): List<ServerTitle> = unsupported()

    suspend fun setPlayed(session: ServerSession, itemId: String, played: Boolean): Unit = unsupported()

    suspend fun externalIdIndex(
        session: ServerSession,
        library: ServerLibrary,
        start: Int,
        limit: Int,
    ): ServerPage<ServerIndexEntry> = unsupported()

    suspend fun lookupTitle(
        session: ServerSession,
        library: ServerLibrary,
        query: ServerTitleQuery,
    ): List<ServerIndexEntry>? = null

    suspend fun findEpisode(
        session: ServerSession,
        seriesItemId: String,
        season: Int,
        episode: Int,
    ): ServerEpisode? = unsupported()
}

data class ServerIndexEntry(
    val itemId: String,
    val ids: TrackingExternalIds,
    val year: Int? = null,
)

data class ServerTitleQuery(
    val ids: TrackingExternalIds,
    val name: String?,
    val year: Int?,
    val originalName: String? = null,
)

data class ServerEpisode(
    val itemId: String,
    val premiereDate: String?,
)

fun ServerProvider.supports(capability: ServerCapability): Boolean = capability in capabilities

internal suspend fun ServerProvider.fileDetailsFromCandidates(
    session: ServerSession,
    itemId: String,
    season: Int? = null,
    episode: Int? = null,
): ServerItemFileDetails? {
    val resolvedItemId = if (season != null && episode != null) {
        try {
            findEpisode(session, itemId, season, episode)?.itemId ?: itemId
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            itemId
        }
    } else {
        itemId
    }
    val itemDetails = try {
        details(session, itemId)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        null
    }
    val items = try {
        candidates(session, resolvedItemId)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        emptyList()
    }
    if (items.isEmpty() && itemDetails == null) return null
    val files = items.map { candidate ->
        val rawPath = candidate.filename?.takeIf { it.isNotBlank() }
            ?: candidate.target.mediaSourceId?.takeIf { it.isNotBlank() }
            ?: candidate.title
        val fileName = rawPath.replace('\\', '/').substringAfterLast('/').ifBlank { candidate.title }
        ServerFileDetailEntry(
            fileName = fileName,
            relativePath = rawPath,
            sizeBytes = candidate.sizeBytes,
            qualityTags = candidate.description
                ?.split('·', '|', '\n')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() && it != fileName }
                .orEmpty(),
            season = season,
            episode = episode,
        )
    }
    val folders = files.mapNotNull { entry ->
        val normalized = entry.relativePath.replace('\\', '/').trim('/')
        if ('/' in normalized) normalized.substringBeforeLast('/') else null
    }.distinct()
    return ServerItemFileDetails(
        serverName = session.connection.name,
        providerName = displayName,
        shareOrServerUrl = session.connection.address,
        folderPaths = folders,
        displayTitle = itemDetails?.meta?.name?.takeIf { it.isNotBlank() }
            ?: items.firstOrNull()?.title
            ?: itemId,
        externalIds = itemDetails?.externalIds ?: TrackingExternalIds(),
        tmdbMatched = itemDetails?.externalIds?.tmdb != null,
        files = files,
    )
}

private fun unsupported(): Nothing = throw ServerException(ServerFailure.UNSUPPORTED)

internal object ServerProviders {
    internal val registered: MutableList<ServerProvider> = mutableListOf<ServerProvider>(
        JellyfinProvider(),
        EmbyProvider(),
        PlexProvider(),
        SiloProvider(),
    ).apply {
        if (SmbPlatformBackend.isSupported) add(SmbProvider.shared)
        addAll(TailnetPlatformService.extraProviders())
    }

    fun forId(id: String?): ServerProvider? = registered.firstOrNull { it.id == id }
}

internal fun verifiedTitleMatches(entries: List<ServerIndexEntry>, query: ServerTitleQuery): List<String> {
    val byItem = entries.associateBy { it.itemId }
    return LibraryIndex(entries).lookup(query.ids).filter { itemId ->
        val entry = byItem.getValue(itemId)
        (entry.ids.imdb != null && query.ids.imdb != null) ||
            query.year == null || entry.year == null || kotlin.math.abs(query.year - entry.year) <= 1
    }
}
