package com.nuvio.app.features.library

import com.nuvio.app.features.library.sync.LibraryDeltaEvent
import com.nuvio.app.features.library.sync.LibrarySyncKey
import com.nuvio.app.features.library.sync.toLibrarySyncKey
import com.nuvio.app.features.servers.ServerItemRef
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.Job

internal data class LibraryProfileToken(
    val profileId: Int,
    val generation: Long,
)

internal data class LibraryLocalSnapshot(
    val token: LibraryProfileToken,
    val revision: Long,
    val contentRevision: Long,
    val hasLoaded: Boolean,
    val isLoading: Boolean,
    val items: List<LibraryItem>,
    val deltaCursorEventId: Long,
    val deltaInitialized: Boolean,
    val pendingUpsertKeys: List<LibrarySyncKey>,
    val pendingDeleteKeys: List<LibrarySyncKey>,
) {
    val hasPendingPush: Boolean
        get() = pendingUpsertKeys.isNotEmpty() || pendingDeleteKeys.isNotEmpty()
}

internal data class LibraryStateTransition(
    val snapshot: LibraryLocalSnapshot,
    val detachedPushJob: Job?,
)

internal data class LibraryLocalMutation(
    val snapshot: LibraryLocalSnapshot,
    val affectedCount: Int,
    val needsPersist: Boolean = affectedCount > 0,
    val nonServerAffected: Boolean = false,
)

internal data class LibraryLocalToggleResult(
    val snapshot: LibraryLocalSnapshot,
    val isSaved: Boolean,
)

internal data class LibraryServerItemsApplyResult(
    val snapshot: LibraryLocalSnapshot,
    val preservedLocalItems: Boolean,
)

internal data class LibraryPushJobInstallResult(
    val installed: Boolean,
    val detachedPushJob: Job?,
)

/**
 * Owns the profile-scoped local-library state behind one lock.
 *
 * Callers only receive copied item lists, so sorting or serializing a snapshot never traverses
 * the live mutable map while another thread replaces or edits it.
 */
internal class LibraryLocalState {
    private val lock = SynchronizedObject()

    private var hasLoaded = false
    private var currentProfileId = 1
    private var profileGeneration = 0L
    private var revision = 0L
    private var contentRevision = 0L
    private var isLoading = false
    private var itemsById: MutableMap<String, LibraryItem> = mutableMapOf()
    private var deltaCursorEventId = 0L
    private var deltaInitialized = false
    private var pendingUpsertKeysByKey: MutableMap<String, LibrarySyncKey> = mutableMapOf()
    private var pendingDeleteKeysByKey: MutableMap<String, LibrarySyncKey> = mutableMapOf()
    private var pushJob: Job? = null

    fun snapshot(): LibraryLocalSnapshot = synchronized(lock) {
        snapshotLocked()
    }

    fun currentTokenIfLoaded(profileId: Int): LibraryProfileToken? = synchronized(lock) {
        if (!hasLoaded || currentProfileId != profileId) {
            null
        } else {
            tokenLocked()
        }
    }

    fun isCurrent(token: LibraryProfileToken): Boolean = synchronized(lock) {
        isCurrentLocked(token)
    }

    fun isCurrent(snapshot: LibraryLocalSnapshot): Boolean = synchronized(lock) {
        isCurrentLocked(snapshot)
    }

    fun isContentCurrent(snapshot: LibraryLocalSnapshot): Boolean = synchronized(lock) {
        isContentCurrentLocked(snapshot)
    }

    fun runIfCurrent(snapshot: LibraryLocalSnapshot, block: () -> Unit): Boolean = synchronized(lock) {
        if (!isCurrentLocked(snapshot)) {
            false
        } else {
            block()
            true
        }
    }

    fun runIfContentCurrent(snapshot: LibraryLocalSnapshot, block: () -> Unit): Boolean = synchronized(lock) {
        if (!isContentCurrentLocked(snapshot)) {
            false
        } else {
            block()
            true
        }
    }

    fun runIfTokenCurrent(token: LibraryProfileToken, block: () -> Unit): Boolean = synchronized(lock) {
        if (!isCurrentLocked(token)) {
            false
        } else {
            block()
            true
        }
    }

    fun beginProfileLoad(profileId: Int): LibraryStateTransition = synchronized(lock) {
        val detachedPushJob = pushJob
        pushJob = null
        currentProfileId = profileId
        profileGeneration += 1L
        revision += 1L
        contentRevision += 1L
        hasLoaded = false
        isLoading = true
        itemsById = mutableMapOf()
        deltaCursorEventId = 0L
        deltaInitialized = false
        pendingUpsertKeysByKey = mutableMapOf()
        pendingDeleteKeysByKey = mutableMapOf()
        LibraryStateTransition(
            snapshot = snapshotLocked(),
            detachedPushJob = detachedPushJob,
        )
    }

    fun completeProfileLoad(
        token: LibraryProfileToken,
        activeProfileId: Int,
        items: Collection<LibraryItem>,
        deltaCursorEventId: Long = 0L,
        deltaInitialized: Boolean = false,
        pendingUpsertKeys: Collection<LibrarySyncKey> = emptyList(),
        pendingDeleteKeys: Collection<LibrarySyncKey> = emptyList(),
    ): LibraryLocalSnapshot? = synchronized(lock) {
        if (activeProfileId != token.profileId || !isCurrentLocked(token)) {
            return@synchronized null
        }
        itemsById = items.associateByTo(mutableMapOf()) { libraryItemKey(it.id, it.type) }
        this.deltaCursorEventId = deltaCursorEventId.coerceAtLeast(0L)
        this.deltaInitialized = deltaInitialized
        pendingUpsertKeysByKey = pendingUpsertKeys
            .associateByTo(mutableMapOf()) { libraryItemKey(it.contentId, it.contentType) }
            .filterToExistingItems(itemsById)
        pendingDeleteKeysByKey = pendingDeleteKeys
            .associateByTo(mutableMapOf()) { libraryItemKey(it.contentId, it.contentType) }
            .apply { pendingUpsertKeysByKey.keys.forEach(::remove) }
        pendingDeleteKeysByKey.keys.forEach(itemsById::remove)
        hasLoaded = true
        isLoading = false
        revision += 1L
        contentRevision += 1L
        snapshotLocked()
    }

    fun reset(): LibraryStateTransition = synchronized(lock) {
        val detachedPushJob = pushJob
        pushJob = null
        currentProfileId = 1
        profileGeneration += 1L
        revision += 1L
        contentRevision += 1L
        hasLoaded = false
        isLoading = false
        itemsById = mutableMapOf()
        deltaCursorEventId = 0L
        deltaInitialized = false
        pendingUpsertKeysByKey = mutableMapOf()
        pendingDeleteKeysByKey = mutableMapOf()
        LibraryStateTransition(
            snapshot = snapshotLocked(),
            detachedPushJob = detachedPushJob,
        )
    }

    fun markPullStarted(token: LibraryProfileToken): LibraryLocalSnapshot? = synchronized(lock) {
        if (!isCurrentLocked(token)) return@synchronized null
        snapshotLocked()
    }

    fun applyServerItems(
        pullSnapshot: LibraryLocalSnapshot,
        serverItems: Collection<LibraryItem>,
        cursorEventId: Long = 0L,
    ): LibraryServerItemsApplyResult? = synchronized(lock) {
        if (!isCurrentLocked(pullSnapshot.token)) return@synchronized null

        val reconciliation = reconcileLibrarySnapshot(
            serverItems = serverItems,
            localItemsByKey = itemsById,
            pendingUpsertKeysByKey = pendingUpsertKeysByKey,
            pendingDeleteKeysByKey = pendingDeleteKeysByKey,
        )
        if (itemsById != reconciliation.itemsByKey) {
            contentRevision += 1L
        }
        itemsById = reconciliation.itemsByKey
        pendingUpsertKeysByKey = reconciliation.pendingUpsertKeysByKey
        pendingDeleteKeysByKey = reconciliation.pendingDeleteKeysByKey
        deltaCursorEventId = cursorEventId.coerceAtLeast(0L)
        deltaInitialized = true
        hasLoaded = true
        isLoading = false
        revision += 1L
        LibraryServerItemsApplyResult(
            snapshot = snapshotLocked(),
            preservedLocalItems = reconciliation.preservedLocalItems,
        )
    }

    fun applyDeltaEvents(
        token: LibraryProfileToken,
        events: Collection<LibraryDeltaEvent>,
    ): LibraryLocalSnapshot? = synchronized(lock) {
        if (!isCurrentLocked(token)) return@synchronized null

        val reconciliation = reconcileLibraryDelta(
            events = events,
            currentItemsByKey = itemsById,
            pendingUpsertKeysByKey = pendingUpsertKeysByKey,
            pendingDeleteKeysByKey = pendingDeleteKeysByKey,
            currentCursorEventId = deltaCursorEventId,
        )
        if (reconciliation.changed) {
            itemsById = reconciliation.itemsByKey
            contentRevision += 1L
        }
        deltaCursorEventId = reconciliation.cursorEventId
        deltaInitialized = true
        revision += 1L
        snapshotLocked()
    }

    fun upsert(item: LibraryItem): LibraryLocalSnapshot = synchronized(lock) {
        val key = libraryItemKey(item.id, item.type)
        itemsById[key] = item
        pendingUpsertKeysByKey[key] = item.toLibrarySyncKey()
        pendingDeleteKeysByKey.remove(key)
        revision += 1L
        contentRevision += 1L
        snapshotLocked()
    }

    fun toggle(item: LibraryItem): LibraryLocalToggleResult = synchronized(lock) {
        val key = libraryItemKey(item.id, item.type)
        val removedItem = itemsById.remove(key)
        val isSaved = if (removedItem != null) {
            pendingUpsertKeysByKey.remove(key)
            pendingDeleteKeysByKey[key] = removedItem.toLibrarySyncKey()
            false
        } else {
            itemsById[key] = item
            pendingUpsertKeysByKey[key] = item.toLibrarySyncKey()
            pendingDeleteKeysByKey.remove(key)
            true
        }
        revision += 1L
        contentRevision += 1L
        LibraryLocalToggleResult(
            snapshot = snapshotLocked(),
            isSaved = isSaved,
        )
    }

    fun removeById(id: String): LibraryLocalMutation = synchronized(lock) {
        val removedEntries = itemsById
            .filterValues { item -> item.id == id }
        var nonServerRemoved = false
        removedEntries.forEach { (key, item) ->
            itemsById.remove(key)
            pendingUpsertKeysByKey.remove(key)
            pendingDeleteKeysByKey[key] = item.toLibrarySyncKey()
            if (!ServerItemRef.isServerId(item.id)) nonServerRemoved = true
        }
        val affectedCount = removedEntries.size
        if (affectedCount > 0) {
            revision += 1L
            contentRevision += 1L
        }
        LibraryLocalMutation(
            snapshot = snapshotLocked(),
            affectedCount = affectedCount,
            nonServerAffected = nonServerRemoved,
        )
    }

    fun remove(id: String, type: String): LibraryLocalMutation = synchronized(lock) {
        val key = libraryItemKey(id, type)
        val removedItem = itemsById.remove(key)
        val affectedCount = if (removedItem != null) 1 else 0
        if (removedItem != null) {
            pendingUpsertKeysByKey.remove(key)
            pendingDeleteKeysByKey[key] = removedItem.toLibrarySyncKey()
            revision += 1L
            contentRevision += 1L
        }
        LibraryLocalMutation(
            snapshot = snapshotLocked(),
            affectedCount = affectedCount,
            nonServerAffected = removedItem != null && !ServerItemRef.isServerId(removedItem.id),
        )
    }

    /**
     * Atomically replaces all device-local [LibraryItem] entries belonging to [connectionId]
     * without queuing any cloud sync upserts or deletes.
     */
    fun replaceServerConnectionItems(
        connectionId: String,
        items: List<LibraryItem>,
    ): LibraryLocalMutation = synchronized(lock) {
        val incomingByKey = items.associateBy { libraryItemKey(it.id, it.type) }
        val existingConnectionKeys = itemsById.entries
            .filter { (_, item) -> ServerItemRef.parse(item.id)?.connectionId == connectionId }
            .map { it.key }

        var affectedCount = 0
        var durableChangedCount = 0
        for (existingKey in existingConnectionKeys) {
            if (existingKey !in incomingByKey) {
                itemsById.remove(existingKey)
                pendingUpsertKeysByKey.remove(existingKey)
                pendingDeleteKeysByKey.remove(existingKey)
                affectedCount++
                durableChangedCount++
            }
        }
        for ((key, item) in incomingByKey) {
            val existing = itemsById[key]
            val nextItem = if (existing != null) {
                item.copy(savedAtEpochMs = existing.savedAtEpochMs)
            } else {
                item
            }
            if (existing != nextItem) {
                val durableChanged = existing == null ||
                    existing.normalizedForDurableComparison() != nextItem.normalizedForDurableComparison()
                itemsById[key] = nextItem
                pendingUpsertKeysByKey.remove(key)
                pendingDeleteKeysByKey.remove(key)
                affectedCount++
                if (durableChanged) {
                    durableChangedCount++
                }
            }
        }
        if (affectedCount > 0) {
            revision += 1L
            contentRevision += 1L
        }
        LibraryLocalMutation(
            snapshot = snapshotLocked(),
            affectedCount = affectedCount,
            needsPersist = durableChangedCount > 0,
        )
    }

    /**
     * Removes only device-local server items (`srv1:`) matching [shouldRemove].
     * Manually saved non-server items are never touched and no cloud deletes are queued.
     */
    fun pruneServerItems(
        shouldRemove: (ServerItemRef) -> Boolean,
    ): LibraryLocalMutation = synchronized(lock) {
        val keysToRemove = itemsById.entries.mapNotNull { (key, item) ->
            val ref = ServerItemRef.parse(item.id) ?: return@mapNotNull null
            key.takeIf { shouldRemove(ref) }
        }
        if (keysToRemove.isEmpty()) {
            return@synchronized LibraryLocalMutation(
                snapshot = snapshotLocked(),
                affectedCount = 0,
            )
        }
        for (key in keysToRemove) {
            itemsById.remove(key)
            pendingUpsertKeysByKey.remove(key)
            pendingDeleteKeysByKey.remove(key)
        }
        revision += 1L
        contentRevision += 1L
        LibraryLocalMutation(
            snapshot = snapshotLocked(),
            affectedCount = keysToRemove.size,
        )
    }

    fun serverItemCount(connectionId: String): Int = synchronized(lock) {
        itemsById.values.count { item -> ServerItemRef.parse(item.id)?.connectionId == connectionId }
    }

    /**
     * Removes all items from the local library state. Non-server items are queued for cloud delete
     * while device-local server items (`srv1:`) are removed locally only.
     */
    fun clearAll(): LibraryLocalMutation = synchronized(lock) {
        if (itemsById.isEmpty()) {
            return@synchronized LibraryLocalMutation(
                snapshot = snapshotLocked(),
                affectedCount = 0,
            )
        }
        val removedCount = itemsById.size
        var nonServerRemoved = false
        for ((key, item) in itemsById) {
            pendingUpsertKeysByKey.remove(key)
            if (!ServerItemRef.isServerId(item.id)) {
                pendingDeleteKeysByKey[key] = item.toLibrarySyncKey()
                nonServerRemoved = true
            }
        }
        itemsById.clear()
        revision += 1L
        contentRevision += 1L
        LibraryLocalMutation(
            snapshot = snapshotLocked(),
            affectedCount = removedCount,
            nonServerAffected = nonServerRemoved,
        )
    }

    fun contains(id: String, type: String): Boolean = synchronized(lock) {
        itemsById.containsKey(libraryItemKey(id, type))
    }

    fun containsId(id: String): Boolean = synchronized(lock) {
        itemsById.values.any { it.id == id }
    }

    fun findById(id: String): LibraryItem? = synchronized(lock) {
        itemsById.values.firstOrNull { it.id == id }
    }

    fun installPushJob(
        snapshot: LibraryLocalSnapshot,
        job: Job,
    ): LibraryPushJobInstallResult = synchronized(lock) {
        if (!isCurrentLocked(snapshot)) {
            LibraryPushJobInstallResult(installed = false, detachedPushJob = null)
        } else {
            val detachedPushJob = pushJob
            pushJob = job
            LibraryPushJobInstallResult(installed = true, detachedPushJob = detachedPushJob)
        }
    }

    fun clearPushJob(job: Job) {
        synchronized(lock) {
            if (pushJob === job) pushJob = null
        }
    }

    fun markPushCompleted(snapshot: LibraryLocalSnapshot): LibraryLocalSnapshot? = synchronized(lock) {
        if (!isCurrentLocked(snapshot)) {
            null
        } else {
            pendingUpsertKeysByKey.clear()
            pendingDeleteKeysByKey.clear()
            revision += 1L
            snapshotLocked()
        }
    }

    private fun tokenLocked(): LibraryProfileToken =
        LibraryProfileToken(
            profileId = currentProfileId,
            generation = profileGeneration,
        )

    private fun snapshotLocked(): LibraryLocalSnapshot =
        LibraryLocalSnapshot(
            token = tokenLocked(),
            revision = revision,
            contentRevision = contentRevision,
            hasLoaded = hasLoaded,
            isLoading = isLoading,
            items = itemsById.values.toList(),
            deltaCursorEventId = deltaCursorEventId,
            deltaInitialized = deltaInitialized,
            pendingUpsertKeys = pendingUpsertKeysByKey.values.toList(),
            pendingDeleteKeys = pendingDeleteKeysByKey.values.toList(),
        )

    private fun isCurrentLocked(token: LibraryProfileToken): Boolean =
        currentProfileId == token.profileId && profileGeneration == token.generation

    private fun isCurrentLocked(snapshot: LibraryLocalSnapshot): Boolean =
        isCurrentLocked(snapshot.token) && revision == snapshot.revision

    private fun isContentCurrentLocked(snapshot: LibraryLocalSnapshot): Boolean =
        isCurrentLocked(snapshot.token) && contentRevision == snapshot.contentRevision

    fun applyMariaDbItems(mergedItems: List<LibraryItem>): LibraryLocalMutation = synchronized(lock) {
        val serverItems = itemsById.values.filter { ServerItemRef.isServerId(it.id) }
        val next = LinkedHashMap<String, LibraryItem>(mergedItems.size + serverItems.size)
        mergedItems.forEach { item ->
            next[libraryItemKey(item.id, item.type)] = item
        }
        serverItems.forEach { item ->
            next[libraryItemKey(item.id, item.type)] = item
        }
        val changed = itemsById != next
        if (changed) {
            itemsById = next
            contentRevision += 1L
            revision += 1L
        }
        hasLoaded = true
        isLoading = false
        LibraryLocalMutation(
            snapshot = snapshotLocked(),
            affectedCount = if (changed) next.size else 0,
            needsPersist = changed,
        )
    }

    fun importBackupItems(
        importedItems: List<LibraryItem>,
        replace: Boolean,
    ): LibraryLocalMutation = synchronized(lock) {
        val next = if (replace) {
            LinkedHashMap<String, LibraryItem>(importedItems.size)
        } else {
            LinkedHashMap(itemsById)
        }
        var affected = 0
        var nonServerAffected = false
        if (replace) {
            for ((key, oldItem) in itemsById) {
                pendingUpsertKeysByKey.remove(key)
                if (!ServerItemRef.isServerId(oldItem.id)) {
                    pendingDeleteKeysByKey[key] = oldItem.toLibrarySyncKey()
                    nonServerAffected = true
                }
            }
            affected += itemsById.size
        }
        for (item in importedItems) {
            val key = libraryItemKey(item.id, item.type)
            val existing = next[key]
            val shouldWrite = existing == null || replace || item.savedAtEpochMs >= existing.savedAtEpochMs
            if (shouldWrite) {
                next[key] = item
                if (!ServerItemRef.isServerId(item.id)) {
                    pendingUpsertKeysByKey[key] = item.toLibrarySyncKey()
                    pendingDeleteKeysByKey.remove(key)
                    nonServerAffected = true
                } else {
                    pendingUpsertKeysByKey.remove(key)
                    pendingDeleteKeysByKey.remove(key)
                }
                affected++
            }
        }
        if (itemsById != next) {
            itemsById = next
            revision += 1L
            contentRevision += 1L
        } else if (affected > 0) {
            revision += 1L
        }
        hasLoaded = true
        isLoading = false
        LibraryLocalMutation(
            snapshot = snapshotLocked(),
            affectedCount = affected,
            needsPersist = affected > 0 || replace,
            nonServerAffected = nonServerAffected,
        )
    }
}

private fun MutableMap<String, LibrarySyncKey>.filterToExistingItems(
    itemsById: Map<String, LibraryItem>,
): MutableMap<String, LibrarySyncKey> =
    apply {
        keys.retainAll(itemsById.keys)
    }

internal fun libraryItemKey(id: String, type: String): String =
    "${type.trim().lowercase()}:${id.trim()}"

private val EPHEMERAL_SMB_LOCAL_ART_REGEX = Regex("""^http://127\.0\.0\.1:\d+/smb/[^/]+/(.+)$""")
private val EPHEMERAL_SMB_STATELESS_ART_REGEX = Regex("""^http://127\.0\.0\.1:\d+/smb-art/([^/?#]+)/([^/?#]+)(?:/[^?#]*)?(?:\?.*)?$""")

internal fun normalizeEphemeralArtUrl(url: String?): String? {
    if (url.isNullOrBlank()) return url
    EPHEMERAL_SMB_STATELESS_ART_REGEX.matchEntire(url)?.let { match ->
        return "smb-art://${match.groupValues[1]}/${match.groupValues[2]}"
    }
    val match = EPHEMERAL_SMB_LOCAL_ART_REGEX.matchEntire(url) ?: return url
    return "smb-ephemeral://${match.groupValues[1]}"
}

private fun LibraryItem.normalizedForDurableComparison(): LibraryItem =
    copy(
        poster = normalizeEphemeralArtUrl(poster),
        banner = normalizeEphemeralArtUrl(banner),
        logo = normalizeEphemeralArtUrl(logo),
        rawPosterUrl = normalizeEphemeralArtUrl(rawPosterUrl),
        landscapePoster = normalizeEphemeralArtUrl(landscapePoster),
    )
