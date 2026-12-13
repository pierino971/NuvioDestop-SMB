package com.nuvio.app.core.sync.mariadb

import co.touchlab.kermit.Logger
import com.nuvio.app.core.diagnostics.AppDiagnostics
import com.nuvio.app.core.sync.ProfileSettingsSync
import com.nuvio.app.core.time.EpisodeReleaseDatePlatform
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.collection.Collection
import com.nuvio.app.features.collection.CollectionRepository
import com.nuvio.app.features.collection.CollectionSyncService
import com.nuvio.app.features.favorites.FavoritesRepository
import com.nuvio.app.features.library.LibraryItem
import com.nuvio.app.features.library.LibraryRepository
import com.nuvio.app.features.library.libraryItemKey
import com.nuvio.app.features.profiles.NuvioProfile
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.servers.ServerRepository
import com.nuvio.app.features.servers.SyncedServer
import com.nuvio.app.features.servers.mergeSyncedServers
import com.nuvio.app.features.servers.tailscale.TailscalePlatformBridge
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watched.watchedItemKey
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.home.HomeCatalogSettingsSyncService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray

internal object MariaDbSyncRepository {
    private const val CATEGORY_PROFILES = "profiles"
    private const val CATEGORY_LIBRARY = "library"
    private const val CATEGORY_WATCH_PROGRESS = "watch_progress"
    private const val CATEGORY_WATCHED_ITEMS = "watched_items"
    private const val CATEGORY_ADDONS = "addons"
    private const val CATEGORY_MEDIA_SERVERS = "media_servers"
    private const val CATEGORY_COLLECTIONS = "collections"
    private const val CATEGORY_SETTINGS = "settings"

    private const val KEY_PROFILE_SETTINGS_BLOB = "profile_settings_blob"
    private const val KEY_HOME_CATALOG_SETTINGS = "home_catalog_settings"
    private const val KEY_FAVORITES_V1 = "favorites_v1"
    private const val KEY_COLLECTIONS_LIST = "collections_list"
    private const val KEY_ADDONS_LIST = "addons_list"
    private const val AUTO_PUSH_DEBOUNCE_MS = 1800L

    private val log = Logger.withTag("MariaDbSyncRepository")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val syncMutex = Mutex()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val client by lazy { MariaDbBridgeClient() }

    private val _uiState = MutableStateFlow(
        MariaDbUiState(
            isSupported = TailscalePlatformBridge.isSupported,
        ),
    )
    val uiState: StateFlow<MariaDbUiState> = _uiState.asStateFlow()

    private var initialized = false
    private var autoObserveJob: Job? = null
    @kotlin.concurrent.Volatile
    private var isApplyingRemote = false
    @kotlin.concurrent.Volatile
    private var isStartupHydrating = false
    @kotlin.concurrent.Volatile
    private var lastAutoSyncCompletedAtMs = 0L
    private const val AUTO_SYNC_COOLDOWN_MS = 5_000L

    internal fun setStartupHydrating(hydrating: Boolean) {
        isStartupHydrating = hydrating
    }

    fun initialize() {
        val supported = TailscalePlatformBridge.isSupported
        if (initialized) {
            if (_uiState.value.isSupported != supported) {
                _uiState.update { it.copy(isSupported = supported) }
            }
            return
        }
        initialized = true
        val config = MariaDbConfigStorage.loadConfig()
        val lastSync = MariaDbConfigStorage.loadLastSyncEpochMs()
        _uiState.value = MariaDbUiState(
            isSupported = supported,
            config = config,
            lastSyncEpochMs = lastSync,
        )
        if (supported && config.enabled && config.isConfigured) {
            startAutoObserver()
        }
    }

    fun updateConfig(transform: (MariaDbConfig) -> MariaDbConfig) {
        initialize()
        val updated = transform(_uiState.value.config)
        MariaDbConfigStorage.saveConfig(updated)
        _uiState.update {
            it.copy(
                config = updated,
                errorMessage = null,
            )
        }
        if (updated.enabled && updated.isConfigured && TailscalePlatformBridge.isSupported) {
            startAutoObserver()
        } else {
            stopAutoObserver()
        }
    }

    fun saveConfig(config: MariaDbConfig) {
        updateConfig { config }
    }

    suspend fun testConnection(configOverride: MariaDbConfig? = null): Boolean {
        initialize()
        val cfg = configOverride ?: _uiState.value.config
        if (!TailscalePlatformBridge.isSupported) {
            _uiState.update {
                it.copy(
                    isTesting = false,
                    lastTestOk = false,
                    errorMessage = "MariaDB native bridge is not bundled in this build.",
                )
            }
            return false
        }
        if (!cfg.isConfigured) {
            _uiState.update {
                it.copy(
                    isTesting = false,
                    lastTestOk = false,
                    errorMessage = "Enter host, port, database, and username.",
                )
            }
            return false
        }
        _uiState.update {
            it.copy(
                isTesting = true,
                errorMessage = null,
                statusMessage = null,
            )
        }
        return try {
            val res = client.testConnection(cfg)
            if (res.ok && res.tablesReady) {
                MariaDbConfigStorage.saveConfig(cfg)
                _uiState.update {
                    it.copy(
                        config = cfg,
                        isTesting = false,
                        lastTestOk = true,
                        lastTestVersion = res.serverVersion,
                        statusMessage = buildString {
                            append("Connected")
                            res.serverVersion?.takeIf { v -> v.isNotBlank() }?.let { v -> append(" (MariaDB $v)") }
                            append(" • schema ready")
                        },
                        errorMessage = null,
                    )
                }
                true
            } else {
                _uiState.update {
                    it.copy(
                        isTesting = false,
                        lastTestOk = false,
                        errorMessage = res.error ?: "Unable to connect to MariaDB",
                    )
                }
                false
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            log.w(error) { "MariaDB testConnection failed" }
            _uiState.update {
                it.copy(
                    isTesting = false,
                    lastTestOk = false,
                    errorMessage = error.message ?: "MariaDB test failed",
                )
            }
            false
        }
    }

    suspend fun syncIfEnabled(
        profileId: Int = ProfileRepository.activeProfileId,
        respectCooldown: Boolean = true,
    ): Boolean {
        initialize()
        val cfg = _uiState.value.config
        if (!TailscalePlatformBridge.isSupported || !cfg.enabled || !cfg.isConfigured) {
            return false
        }
        if (respectCooldown) {
            val now = EpisodeReleaseDatePlatform.nowEpochMs()
            if (lastAutoSyncCompletedAtMs > 0L && now - lastAutoSyncCompletedAtMs < AUTO_SYNC_COOLDOWN_MS) {
                return true
            }
        }
        return syncNow(profileId)
    }

    suspend fun syncNow(profileId: Int = ProfileRepository.activeProfileId): Boolean {
        initialize()
        val cfg = _uiState.value.config
        if (!TailscalePlatformBridge.isSupported) {
            _uiState.update { it.copy(errorMessage = "MariaDB native bridge is not bundled in this build.") }
            return false
        }
        if (!cfg.isConfigured) {
            _uiState.update { it.copy(errorMessage = "MariaDB connection settings are incomplete.") }
            return false
        }
        return syncMutex.withLock {
            _uiState.update {
                it.copy(
                    isSyncing = true,
                    errorMessage = null,
                    statusMessage = "Syncing with MariaDB…",
                )
            }
            try {
                val pulled = client.pull(config = cfg)
                val toPush = mergeAndApply(profileId = profileId, remoteEntities = pulled.entities)
                val pushResp = if (toPush.isNotEmpty()) {
                    client.push(config = cfg, entities = toPush)
                } else {
                    null
                }
                val syncedAt = pushResp?.serverEpochMs?.takeIf { it > 0L }
                    ?: pulled.serverEpochMs.takeIf { it > 0L }
                    ?: EpisodeReleaseDatePlatform.nowEpochMs()
                lastAutoSyncCompletedAtMs = EpisodeReleaseDatePlatform.nowEpochMs()
                MariaDbConfigStorage.saveLastSyncEpochMs(syncedAt)
                _uiState.update {
                    it.copy(
                        isSyncing = false,
                        lastSyncEpochMs = syncedAt,
                        statusMessage = "Synced (${pulled.entities.size} pulled, ${toPush.size} pushed)",
                        errorMessage = null,
                    )
                }
                true
            } catch (cancelled: CancellationException) {
                _uiState.update { it.copy(isSyncing = false) }
                throw cancelled
            } catch (error: Throwable) {
                log.w(error) { "MariaDB syncNow failed" }
                AppDiagnostics.recordError("MariaDbSync", "MariaDB sync failed: ${error.message}", error)
                _uiState.update {
                    it.copy(
                        isSyncing = false,
                        errorMessage = AppDiagnostics.userMessageFor(error, "MariaDB sync failed"),
                    )
                }
                false
            }
        }
    }

    @OptIn(FlowPreview::class)
    private fun startAutoObserver() {
        if (autoObserveJob?.isActive == true) return
        autoObserveJob = scope.launch {
            merge(
                LibraryRepository.localMutationEvents,
                FavoritesRepository.localMutationEvents,
                WatchProgressRepository.uiState.drop(1).map { Unit },
                WatchedRepository.uiState.drop(1).map { Unit },
                AddonRepository.uiState.drop(1).map { Unit },
                ServerRepository.localChanges.map { Unit },
                CollectionRepository.localChangeEvents.map { Unit },
                ProfileRepository.state.drop(1).map { Unit },
            )
                .debounce(AUTO_PUSH_DEBOUNCE_MS)
                .collect {
                    if (isApplyingRemote || isStartupHydrating) return@collect
                    val cfg = _uiState.value.config
                    if (!cfg.enabled || !cfg.isConfigured || !TailscalePlatformBridge.isSupported) return@collect
                    runCatching { pushLocalSnapshot(ProfileRepository.activeProfileId, cfg) }
                        .onFailure {
                            log.w(it) { "MariaDB debounced push failed" }
                            AppDiagnostics.recordError("MariaDbSync", "MariaDB auto-push failed", it)
                        }
                }
        }
    }

    private fun stopAutoObserver() {
        autoObserveJob?.cancel()
        autoObserveJob = null
    }

    private suspend fun pushLocalSnapshot(profileId: Int, cfg: MariaDbConfig) {
        if (syncMutex.isLocked) return
        syncMutex.withLock {
            val nowMs = EpisodeReleaseDatePlatform.nowEpochMs()
            val entities = collectAllLocalEntities(profileId, nowMs)
            if (entities.isEmpty()) return@withLock
            val res = client.push(config = cfg, entities = entities)
            val syncedAt = res.serverEpochMs.takeIf { it > 0L } ?: nowMs
            MariaDbConfigStorage.saveLastSyncEpochMs(syncedAt)
            _uiState.update { it.copy(lastSyncEpochMs = syncedAt) }
        }
    }

    private fun mergeAndApply(
        profileId: Int,
        remoteEntities: List<MariaDbEntityDto>,
    ): List<MariaDbEntityDto> {
        val nowMs = EpisodeReleaseDatePlatform.nowEpochMs()
        val lastSyncMs = _uiState.value.lastSyncEpochMs ?: 0L
        val pushEntities = mutableListOf<MariaDbEntityDto>()
        val byCategory = remoteEntities.groupBy { it.category }

        isApplyingRemote = true
        try {
            // 1. Profiles
            val remoteProfiles = byCategory[CATEGORY_PROFILES].orEmpty()
                .filter { !it.deleted }
                .mapNotNull { row ->
                    runCatching { json.decodeFromString<NuvioProfile>(row.payloadJson) }.getOrNull()
                }
            val localProfiles = ProfileRepository.exportProfilesForMariaDb()
            if (remoteProfiles.isNotEmpty()) {
                val mergedByIdx = linkedMapOf<Int, NuvioProfile>()
                localProfiles.forEach { mergedByIdx[it.profileIndex] = it }
                remoteProfiles.forEach { remote ->
                    if (!mergedByIdx.containsKey(remote.profileIndex) || remote.updatedAt >= mergedByIdx[remote.profileIndex]?.updatedAt.orEmpty()) {
                        mergedByIdx[remote.profileIndex] = remote
                    }
                }
                ProfileRepository.applyMariaDbProfiles(mergedByIdx.values.toList())
            }
            ProfileRepository.exportProfilesForMariaDb().forEach { profile ->
                pushEntities += MariaDbEntityDto(
                    category = CATEGORY_PROFILES,
                    profileId = profile.profileIndex,
                    itemKey = profile.profileIndex.toString(),
                    payloadJson = json.encodeToString(profile),
                    updatedAt = nowMs,
                )
            }

            // 2. Profile Settings & Home Catalog Settings
            val settingsRows = byCategory[CATEGORY_SETTINGS].orEmpty().filter { it.profileId == profileId && !it.deleted }
            settingsRows.firstOrNull { it.itemKey == KEY_PROFILE_SETTINGS_BLOB }?.let { blobRow ->
                if (blobRow.updatedAt > lastSyncMs) {
                    ProfileSettingsSync.applySettingsJsonString(blobRow.payloadJson)
                }
            }
            settingsRows.firstOrNull { it.itemKey == KEY_HOME_CATALOG_SETTINGS }?.let { homeRow ->
                if (homeRow.updatedAt > lastSyncMs) {
                    HomeCatalogSettingsSyncService.applyFromMariaDb(homeRow.payloadJson)
                }
            }
            settingsRows.firstOrNull { it.itemKey == KEY_FAVORITES_V1 }?.let { favoritesRow ->
                FavoritesRepository.mergeFromMariaDbJson(profileId, favoritesRow.payloadJson)
            }
            pushEntities += MariaDbEntityDto(
                category = CATEGORY_SETTINGS,
                profileId = profileId,
                itemKey = KEY_PROFILE_SETTINGS_BLOB,
                payloadJson = ProfileSettingsSync.exportSettingsJsonString(),
                updatedAt = nowMs,
            )
            pushEntities += MariaDbEntityDto(
                category = CATEGORY_SETTINGS,
                profileId = profileId,
                itemKey = KEY_HOME_CATALOG_SETTINGS,
                payloadJson = HomeCatalogSettingsSyncService.exportForMariaDb(),
                updatedAt = nowMs,
            )
            pushEntities += MariaDbEntityDto(
                category = CATEGORY_SETTINGS,
                profileId = profileId,
                itemKey = KEY_FAVORITES_V1,
                payloadJson = FavoritesRepository.exportForMariaDbJson(profileId),
                updatedAt = nowMs,
            )

            // 3. Addons
            val addonRow = byCategory[CATEGORY_ADDONS].orEmpty()
                .firstOrNull { it.profileId == profileId && !it.deleted && it.itemKey == KEY_ADDONS_LIST }
            val localAddons = AddonRepository.exportForMariaDb(profileId)
            val remoteAddons = addonRow?.let {
                runCatching { json.decodeFromString(ListSerializer(MariaDbAddonEntryDto.serializer()), it.payloadJson) }.getOrNull()
            }
            if (remoteAddons != null && (localAddons.isEmpty() || (addonRow.updatedAt > lastSyncMs))) {
                AddonRepository.applyMariaDbAddons(profileId, remoteAddons)
            }
            pushEntities += MariaDbEntityDto(
                category = CATEGORY_ADDONS,
                profileId = profileId,
                itemKey = KEY_ADDONS_LIST,
                payloadJson = json.encodeToString(ListSerializer(MariaDbAddonEntryDto.serializer()), AddonRepository.exportForMariaDb(profileId)),
                updatedAt = nowMs,
            )

            // 4. Saved Library Items (last-write-wins by savedAtEpochMs)
            val remoteLibraryRows = byCategory[CATEGORY_LIBRARY].orEmpty().filter { it.profileId == profileId }
            val localLibrary = LibraryRepository.exportForMariaDb(profileId)
            val mergedLibrary = linkedMapOf<String, LibraryItem>()
            localLibrary.forEach { item -> mergedLibrary[libraryItemKey(item.id, item.type)] = item }
            val remoteLibKeys = mutableSetOf<String>()
            remoteLibraryRows.forEach { row ->
                remoteLibKeys += row.itemKey
                if (row.deleted) {
                    val existing = mergedLibrary[row.itemKey]
                    if (existing != null && row.updatedAt >= existing.savedAtEpochMs) {
                        mergedLibrary.remove(row.itemKey)
                    }
                } else {
                    val decoded = runCatching { json.decodeFromString<LibraryItem>(row.payloadJson) }.getOrNull() ?: return@forEach
                    val existing = mergedLibrary[row.itemKey]
                    if (existing == null || decoded.savedAtEpochMs >= existing.savedAtEpochMs) {
                        mergedLibrary[row.itemKey] = decoded
                    }
                }
            }
            if (remoteLibraryRows.isNotEmpty()) {
                LibraryRepository.applyMariaDbItems(profileId, mergedLibrary.values.toList())
            }
            val currentLibKeys = mergedLibrary.keys
            mergedLibrary.forEach { (key, item) ->
                pushEntities += MariaDbEntityDto(
                    category = CATEGORY_LIBRARY,
                    profileId = profileId,
                    itemKey = key,
                    payloadJson = json.encodeToString(item),
                    updatedAt = item.savedAtEpochMs.takeIf { it > 0L } ?: nowMs,
                )
            }
            remoteLibKeys.filter { it !in currentLibKeys }.forEach { removedKey ->
                pushEntities += MariaDbEntityDto(
                    category = CATEGORY_LIBRARY,
                    profileId = profileId,
                    itemKey = removedKey,
                    payloadJson = "{}",
                    updatedAt = nowMs,
                    deleted = true,
                )
            }

            // 5. Watch Progress
            val remoteProgressRows = byCategory[CATEGORY_WATCH_PROGRESS].orEmpty().filter { it.profileId == profileId }
            val localProgress = WatchProgressRepository.exportForMariaDb(profileId)
            val mergedProgress = linkedMapOf<String, WatchProgressEntry>()
            localProgress.forEach { entry -> mergedProgress[entry.resolvedProgressKey()] = entry }
            remoteProgressRows.forEach { row ->
                if (!row.deleted) {
                    val decoded = runCatching { json.decodeFromString<WatchProgressEntry>(row.payloadJson) }.getOrNull()
                        ?: return@forEach
                    val key = decoded.progressKey?.takeIf { it.isNotBlank() } ?: row.itemKey
                    val existing = mergedProgress[key]
                    if (existing == null || decoded.lastUpdatedEpochMs >= existing.lastUpdatedEpochMs) {
                        mergedProgress[key] = decoded
                    }
                }
            }
            if (remoteProgressRows.isNotEmpty()) {
                WatchProgressRepository.applyMariaDbEntries(profileId, mergedProgress)
            }
            mergedProgress.forEach { (key, entry) ->
                pushEntities += MariaDbEntityDto(
                    category = CATEGORY_WATCH_PROGRESS,
                    profileId = profileId,
                    itemKey = key,
                    payloadJson = json.encodeToString(entry),
                    updatedAt = entry.lastUpdatedEpochMs.takeIf { it > 0L } ?: nowMs,
                )
            }

            // 6. Watched History
            val remoteWatchedRows = byCategory[CATEGORY_WATCHED_ITEMS].orEmpty().filter { it.profileId == profileId }
            val localWatched = WatchedRepository.exportForMariaDb(profileId)
            val mergedWatched = linkedMapOf<String, WatchedItem>()
            localWatched.forEach { item ->
                mergedWatched[watchedItemKey(item.type, item.id, item.season, item.episode)] = item
            }
            remoteWatchedRows.forEach { row ->
                if (!row.deleted) {
                    val decoded = runCatching { json.decodeFromString<WatchedItem>(row.payloadJson) }.getOrNull()
                        ?: return@forEach
                    val key = watchedItemKey(decoded.type, decoded.id, decoded.season, decoded.episode)
                    val existing = mergedWatched[key]
                    if (existing == null || decoded.markedAtEpochMs >= existing.markedAtEpochMs) {
                        mergedWatched[key] = decoded
                    }
                }
            }
            if (remoteWatchedRows.isNotEmpty()) {
                WatchedRepository.applyMariaDbItems(profileId, mergedWatched)
            }
            mergedWatched.forEach { (key, item) ->
                pushEntities += MariaDbEntityDto(
                    category = CATEGORY_WATCHED_ITEMS,
                    profileId = profileId,
                    itemKey = key,
                    payloadJson = json.encodeToString(item),
                    updatedAt = item.markedAtEpochMs.takeIf { it > 0L } ?: nowMs,
                )
            }

            // 7. Media Servers
            val remoteServers = byCategory[CATEGORY_MEDIA_SERVERS].orEmpty()
                .filter { it.profileId == profileId && !it.deleted }
                .mapNotNull { row ->
                    runCatching { json.decodeFromString<SyncedServer>(row.payloadJson) }.getOrNull()
                }
            ServerRepository.syncSnapshot(profileId)?.let { localSnapshot ->
                if (remoteServers.isNotEmpty()) {
                    val merged = mergeSyncedServers(localSnapshot.servers, remoteServers, localSnapshot.syncedKeys)
                    val remoteKeys = remoteServers.mapTo(mutableSetOf()) { it.key }
                    ServerRepository.applySync(localSnapshot, merged, remoteKeys)
                    ServerRepository.markPushed(localSnapshot)
                }
                val finalSnapshot = ServerRepository.syncSnapshot(profileId) ?: localSnapshot
                finalSnapshot.servers.forEach { server ->
                    pushEntities += MariaDbEntityDto(
                        category = CATEGORY_MEDIA_SERVERS,
                        profileId = profileId,
                        itemKey = server.key,
                        payloadJson = json.encodeToString(server),
                        updatedAt = nowMs,
                    )
                }
            }

            // 8. Collections
            val collectionsRow = byCategory[CATEGORY_COLLECTIONS].orEmpty()
                .firstOrNull { it.profileId == profileId && !it.deleted && it.itemKey == KEY_COLLECTIONS_LIST }
            if (collectionsRow != null && collectionsRow.updatedAt > lastSyncMs) {
                val parsed = runCatching {
                    json.decodeFromString<List<Collection>>(collectionsRow.payloadJson)
                }.getOrNull()
                val element = runCatching { json.parseToJsonElement(collectionsRow.payloadJson) }.getOrNull()
                if (parsed != null && element != null) {
                    CollectionSyncService.isSyncingFromRemote = true
                    try {
                        CollectionRepository.applyFromRemote(parsed, element)
                    } finally {
                        CollectionSyncService.isSyncingFromRemote = false
                    }
                }
            }
            pushEntities += MariaDbEntityDto(
                category = CATEGORY_COLLECTIONS,
                profileId = profileId,
                itemKey = KEY_COLLECTIONS_LIST,
                payloadJson = CollectionRepository.exportToJson(),
                updatedAt = nowMs,
            )
        } finally {
            isApplyingRemote = false
        }

        return pushEntities
    }

    private fun collectAllLocalEntities(profileId: Int, nowMs: Long): List<MariaDbEntityDto> {
        val entities = mutableListOf<MariaDbEntityDto>()
        ProfileRepository.exportProfilesForMariaDb().forEach { profile ->
            entities += MariaDbEntityDto(
                category = CATEGORY_PROFILES,
                profileId = profile.profileIndex,
                itemKey = profile.profileIndex.toString(),
                payloadJson = json.encodeToString(profile),
                updatedAt = nowMs,
            )
        }
        entities += MariaDbEntityDto(
            category = CATEGORY_SETTINGS,
            profileId = profileId,
            itemKey = KEY_PROFILE_SETTINGS_BLOB,
            payloadJson = ProfileSettingsSync.exportSettingsJsonString(),
            updatedAt = nowMs,
        )
        entities += MariaDbEntityDto(
            category = CATEGORY_SETTINGS,
            profileId = profileId,
            itemKey = KEY_HOME_CATALOG_SETTINGS,
            payloadJson = HomeCatalogSettingsSyncService.exportForMariaDb(),
            updatedAt = nowMs,
        )
        entities += MariaDbEntityDto(
            category = CATEGORY_SETTINGS,
            profileId = profileId,
            itemKey = KEY_FAVORITES_V1,
            payloadJson = FavoritesRepository.exportForMariaDbJson(profileId),
            updatedAt = nowMs,
        )
        entities += MariaDbEntityDto(
            category = CATEGORY_ADDONS,
            profileId = profileId,
            itemKey = KEY_ADDONS_LIST,
            payloadJson = json.encodeToString(ListSerializer(MariaDbAddonEntryDto.serializer()), AddonRepository.exportForMariaDb(profileId)),
            updatedAt = nowMs,
        )
        LibraryRepository.exportForMariaDb(profileId).forEach { item ->
            entities += MariaDbEntityDto(
                category = CATEGORY_LIBRARY,
                profileId = profileId,
                itemKey = libraryItemKey(item.id, item.type),
                payloadJson = json.encodeToString(item),
                updatedAt = item.savedAtEpochMs.takeIf { it > 0L } ?: nowMs,
            )
        }
        WatchProgressRepository.exportForMariaDb(profileId).forEach { entry ->
            entities += MariaDbEntityDto(
                category = CATEGORY_WATCH_PROGRESS,
                profileId = profileId,
                itemKey = entry.resolvedProgressKey(),
                payloadJson = json.encodeToString(entry),
                updatedAt = entry.lastUpdatedEpochMs.takeIf { it > 0L } ?: nowMs,
            )
        }
        WatchedRepository.exportForMariaDb(profileId).forEach { item ->
            entities += MariaDbEntityDto(
                category = CATEGORY_WATCHED_ITEMS,
                profileId = profileId,
                itemKey = watchedItemKey(item.type, item.id, item.season, item.episode),
                payloadJson = json.encodeToString(item),
                updatedAt = item.markedAtEpochMs.takeIf { it > 0L } ?: nowMs,
            )
        }
        ServerRepository.syncSnapshot(profileId)?.servers.orEmpty().forEach { server ->
            entities += MariaDbEntityDto(
                category = CATEGORY_MEDIA_SERVERS,
                profileId = profileId,
                itemKey = server.key,
                payloadJson = json.encodeToString(server),
                updatedAt = nowMs,
            )
        }
        entities += MariaDbEntityDto(
            category = CATEGORY_COLLECTIONS,
            profileId = profileId,
            itemKey = KEY_COLLECTIONS_LIST,
            payloadJson = CollectionRepository.exportToJson().ifBlank { JsonArray(emptyList()).toString() },
            updatedAt = nowMs,
        )
        return entities
    }

    private fun WatchProgressEntry.resolvedProgressKey(): String =
        progressKey?.takeIf { it.isNotBlank() } ?: "$parentMetaType:$parentMetaId:$videoId"
}
