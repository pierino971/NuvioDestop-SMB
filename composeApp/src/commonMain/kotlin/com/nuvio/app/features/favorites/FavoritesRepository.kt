package com.nuvio.app.features.favorites

import co.touchlab.kermit.Logger
import com.nuvio.app.features.library.LibraryClock
import com.nuvio.app.features.profiles.ProfileRepository
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

object FavoritesRepository {
    private val log = Logger.withTag("FavoritesRepository")
    private val lock = SynchronizedObject()
    private val loadLock = SynchronizedObject()
    private val persistenceLock = SynchronizedObject()

    private val _uiState = MutableStateFlow(FavoritesUiState())
    val uiState: StateFlow<FavoritesUiState> = _uiState.asStateFlow()

    private val _localMutationEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
    internal val localMutationEvents: SharedFlow<Unit> = _localMutationEvents.asSharedFlow()

    private var loadedProfileId: Int? = null
    private var items: List<FavoriteItem> = emptyList()
    private var tombstones: List<FavoriteTombstone> = emptyList()

    internal var nowEpochMsProvider: () -> Long = { LibraryClock.nowEpochMs() }
    internal var activeProfileIdProvider: () -> Int = { ProfileRepository.activeProfileId }
    internal var storageLoader: (Int) -> StoredFavoritesPayload = FavoritesStorage::loadPayload
    internal var storageSaver: (Int, StoredFavoritesPayload) -> Unit = FavoritesStorage::savePayload

    fun ensureLoaded() {
        val activeProfileId = activeProfileIdProvider()
        val alreadyLoaded = synchronized(lock) { loadedProfileId == activeProfileId }
        if (!alreadyLoaded) {
            loadProfile(activeProfileId)
        }
    }

    fun onProfileChanged(profileId: Int) {
        loadProfile(profileId)
    }

    fun clearLocalState() {
        synchronized(lock) {
            loadedProfileId = null
            items = emptyList()
            tombstones = emptyList()
        }
        _uiState.value = FavoritesUiState()
    }

    fun isFavorite(
        id: String,
        type: String,
        imdbId: String? = null,
        tmdbId: Int? = null,
    ): Boolean {
        if (!isFavoriteSupportedType(type)) return false
        ensureLoaded()
        return synchronized(lock) {
            items.any { existing ->
                existing.matchesIdentity(id = id, type = type, imdbId = imdbId, tmdbId = tmdbId)
            }
        }
    }

    /**
     * Toggles favorite membership for [item]. Returns `true` if the item is now favorited,
     * `false` if removed or unsupported.
     */
    fun toggle(item: FavoriteItem): Boolean {
        if (!isFavoriteSupportedType(item.type)) return false
        ensureLoaded()
        val now = nowEpochMsProvider()
        val (profileId, payload, nowFavorite) = synchronized(lock) {
            val activeProfile = loadedProfileId ?: activeProfileIdProvider()
            val existing = items.firstOrNull { current ->
                current.matchesIdentity(
                    id = item.id,
                    type = item.type,
                    imdbId = item.resolvedImdbId,
                    tmdbId = item.resolvedTmdbId,
                )
            }
            if (existing != null) {
                items = items.filterNot { current ->
                    current.matchesIdentity(
                        id = item.id,
                        type = item.type,
                        imdbId = item.resolvedImdbId,
                        tmdbId = item.resolvedTmdbId,
                    )
                }
                val newTombstone = FavoriteTombstone(
                    key = existing.canonicalKey,
                    deletedAtEpochMs = now,
                    canonicalType = existing.canonicalType,
                    imdbId = existing.resolvedImdbId ?: item.resolvedImdbId,
                    tmdbId = existing.resolvedTmdbId ?: item.resolvedTmdbId,
                )
                tombstones = (tombstones.filterNot { it.key == newTombstone.key } + newTombstone)
                    .sortedByDescending { it.deletedAtEpochMs }
                    .take(500)
                Triple(activeProfile, StoredFavoritesPayload(items = items, tombstones = tombstones), false)
            } else {
                val stamped = item.copy(
                    imdbId = item.resolvedImdbId,
                    tmdbId = item.resolvedTmdbId,
                    favoritedAtEpochMs = now,
                )
                items = (listOf(stamped) + items).sortedByDescending { it.favoritedAtEpochMs }
                tombstones = tombstones.filterNot { it.matchesItem(stamped) }
                Triple(activeProfile, StoredFavoritesPayload(items = items, tombstones = tombstones), true)
            }
        }
        publish(payload.items)
        persist(profileId, payload)
        _localMutationEvents.tryEmit(Unit)
        return nowFavorite
    }

    fun add(item: FavoriteItem) {
        if (!isFavoriteSupportedType(item.type)) return
        ensureLoaded()
        val now = item.favoritedAtEpochMs.takeIf { it > 0L } ?: nowEpochMsProvider()
        val (profileId, payload) = synchronized(lock) {
            val activeProfile = loadedProfileId ?: activeProfileIdProvider()
            val stamped = item.copy(
                imdbId = item.resolvedImdbId,
                tmdbId = item.resolvedTmdbId,
                favoritedAtEpochMs = now,
            )
            val filtered = items.filterNot { current ->
                current.matchesIdentity(
                    id = stamped.id,
                    type = stamped.type,
                    imdbId = stamped.resolvedImdbId,
                    tmdbId = stamped.resolvedTmdbId,
                )
            }
            items = (listOf(stamped) + filtered).sortedByDescending { it.favoritedAtEpochMs }
            tombstones = tombstones.filterNot { it.matchesItem(stamped) }
            activeProfile to StoredFavoritesPayload(items = items, tombstones = tombstones)
        }
        publish(payload.items)
        persist(profileId, payload)
        _localMutationEvents.tryEmit(Unit)
    }

    fun remove(
        id: String,
        type: String,
        imdbId: String? = null,
        tmdbId: Int? = null,
    ): Boolean {
        if (!isFavoriteSupportedType(type)) return false
        ensureLoaded()
        val now = nowEpochMsProvider()
        val result = synchronized(lock) {
            val activeProfile = loadedProfileId ?: activeProfileIdProvider()
            val existing = items.firstOrNull { current ->
                current.matchesIdentity(id = id, type = type, imdbId = imdbId, tmdbId = tmdbId)
            } ?: return@synchronized null
            items = items.filterNot { current ->
                current.matchesIdentity(id = id, type = type, imdbId = imdbId, tmdbId = tmdbId)
            }
            val newTombstone = FavoriteTombstone(
                key = existing.canonicalKey,
                deletedAtEpochMs = now,
                canonicalType = existing.canonicalType,
                imdbId = existing.resolvedImdbId ?: extractImdbId(imdbId),
                tmdbId = existing.resolvedTmdbId ?: tmdbId?.takeIf { it > 0 },
            )
            tombstones = (tombstones.filterNot { it.key == newTombstone.key } + newTombstone)
                .sortedByDescending { it.deletedAtEpochMs }
                .take(500)
            activeProfile to StoredFavoritesPayload(items = items, tombstones = tombstones)
        } ?: return false
        publish(result.second.items)
        persist(result.first, result.second)
        _localMutationEvents.tryEmit(Unit)
        return true
    }

    internal fun snapshotItems(profileId: Int = activeProfileIdProvider()): List<FavoriteItem> {
        if (profileId != activeProfileIdProvider()) {
            return loadStoredCleaned(profileId).items
        }
        ensureProfileLoaded(profileId)
        return synchronized(lock) { items }
    }

    internal fun exportForMariaDbJson(profileId: Int): String {
        if (profileId != activeProfileIdProvider()) {
            return FavoritesPayloadCodec.encode(loadStoredCleaned(profileId))
        }
        ensureProfileLoaded(profileId)
        val payload = synchronized(lock) {
            StoredFavoritesPayload(items = items, tombstones = tombstones)
        }
        return FavoritesPayloadCodec.encode(payload)
    }

    internal fun mergeFromMariaDbJson(profileId: Int, remoteJson: String) {
        val remotePayload = FavoritesPayloadCodec.decode(remoteJson)
        if (profileId != activeProfileIdProvider()) {
            val combined = mergeFavoritesPayloads(loadStoredCleaned(profileId), remotePayload)
            persist(profileId, combined)
            return
        }
        ensureProfileLoaded(profileId)
        val merged = synchronized(lock) {
            val localPayload = StoredFavoritesPayload(items = items, tombstones = tombstones)
            val combined = mergeFavoritesPayloads(localPayload, remotePayload)
            items = combined.items
            tombstones = combined.tombstones
            combined
        }
        publish(merged.items)
        persist(profileId, merged)
    }

    internal fun importItems(
        importedItems: List<FavoriteItem>,
        replace: Boolean,
        profileId: Int = activeProfileIdProvider(),
    ): Int {
        val valid = importedItems.filter { isFavoriteSupportedType(it.type) }
        val now = nowEpochMsProvider()
        if (profileId != activeProfileIdProvider()) {
            val existingPayload = loadStoredCleaned(profileId)
            val merged = computeImportedPayload(existingPayload, valid, replace, now)
            persist(profileId, merged)
            if (valid.isNotEmpty() || replace) {
                _localMutationEvents.tryEmit(Unit)
            }
            return valid.size
        }
        ensureProfileLoaded(profileId)
        val (payload, importedCount) = synchronized(lock) {
            val existingPayload = StoredFavoritesPayload(items = items, tombstones = tombstones)
            val merged = computeImportedPayload(existingPayload, valid, replace, now)
            items = merged.items
            tombstones = merged.tombstones
            merged to valid.size
        }
        publish(payload.items)
        persist(profileId, payload)
        if (importedCount > 0 || replace) {
            _localMutationEvents.tryEmit(Unit)
        }
        return importedCount
    }

    private fun computeImportedPayload(
        existing: StoredFavoritesPayload,
        valid: List<FavoriteItem>,
        replace: Boolean,
        now: Long,
    ): StoredFavoritesPayload {
        return if (replace) {
            val deduped = mergeFavoritesPayloads(
                local = StoredFavoritesPayload(),
                remote = StoredFavoritesPayload(items = valid),
            )
            // Create tombstones for previously favorited items removed by Replace so MariaDB sync
            // propagates the replacement instead of resurrecting deleted favorites.
            val removedTombstones = existing.items
                .filterNot { oldItem ->
                    deduped.items.any { kept ->
                        kept.matchesIdentity(
                            id = oldItem.id,
                            type = oldItem.type,
                            imdbId = oldItem.resolvedImdbId,
                            tmdbId = oldItem.resolvedTmdbId,
                        )
                    }
                }
                .map { oldItem ->
                    FavoriteTombstone(
                        key = oldItem.canonicalKey,
                        deletedAtEpochMs = now,
                        canonicalType = oldItem.canonicalType,
                        imdbId = oldItem.resolvedImdbId,
                        tmdbId = oldItem.resolvedTmdbId,
                    )
                }
            val retainedTombstones = existing.tombstones.filterNot { tomb ->
                deduped.items.any { kept -> tomb.matchesItem(kept) }
            }
            val combinedTombstones = linkedMapOf<String, FavoriteTombstone>().apply {
                retainedTombstones.forEach { put(it.key, it) }
                removedTombstones.forEach { tomb ->
                    val prev = get(tomb.key)
                    if (prev == null || tomb.deletedAtEpochMs >= prev.deletedAtEpochMs) {
                        put(tomb.key, tomb)
                    }
                }
            }.values.sortedByDescending { it.deletedAtEpochMs }.take(500)
            deduped.copy(tombstones = combinedTombstones)
        } else {
            val localPayload = StoredFavoritesPayload(items = existing.items, tombstones = emptyList())
            val incomingPayload = StoredFavoritesPayload(items = valid, tombstones = emptyList())
            val combined = mergeFavoritesPayloads(localPayload, incomingPayload)
            val survivingTombstones = existing.tombstones.filterNot { tomb ->
                combined.items.any { item -> tomb.matchesItem(item) }
            }
            combined.copy(tombstones = survivingTombstones)
        }
    }

    private fun ensureProfileLoaded(profileId: Int) {
        val needsLoad = synchronized(lock) { loadedProfileId != profileId }
        if (needsLoad) {
            loadProfile(profileId)
        }
    }

    private fun loadStoredCleaned(profileId: Int): StoredFavoritesPayload {
        val stored = try {
            storageLoader(profileId)
        } catch (err: Throwable) {
            log.w(err) { "Failed to load favorites for profile=$profileId" }
            StoredFavoritesPayload()
        }
        return mergeFavoritesPayloads(stored, StoredFavoritesPayload())
    }

    private fun loadProfile(profileId: Int) {
        val publishedItems = synchronized(loadLock) {
            val alreadyLoaded = synchronized(lock) { loadedProfileId == profileId }
            if (alreadyLoaded) return@synchronized null
            val cleaned = loadStoredCleaned(profileId)
            synchronized(lock) {
                loadedProfileId = profileId
                items = cleaned.items
                tombstones = cleaned.tombstones
            }
            cleaned.items
        }
        if (publishedItems != null) {
            publish(publishedItems)
        }
    }

    private fun publish(currentItems: List<FavoriteItem>) {
        _uiState.value = FavoritesUiState(
            items = currentItems,
            isLoaded = true,
        )
    }

    private fun persist(profileId: Int, payload: StoredFavoritesPayload) {
        synchronized(persistenceLock) {
            try {
                storageSaver(profileId, payload)
            } catch (err: Throwable) {
                log.w(err) { "Failed to persist favorites for profile=$profileId" }
            }
        }
    }
}
