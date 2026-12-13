package com.nuvio.app.features.library

import co.touchlab.kermit.Logger
import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.tracking.ensureTrackingProvidersRegistered
import com.nuvio.app.features.addons.ADDON_LIBRARY_RESOURCE
import com.nuvio.app.features.addons.AddonEventDispatcher
import com.nuvio.app.features.addons.AddonLibraryAction
import com.nuvio.app.features.library.sync.LibrarySyncAdapter
import com.nuvio.app.features.library.sync.SupabaseLibrarySyncAdapter
import com.nuvio.app.features.library.sync.consumeCursorPages
import com.nuvio.app.features.library.sync.libraryDeltaPageSize
import com.nuvio.app.features.library.sync.librarySnapshotPageSize
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.core.poster.CustomPosterUrlRepository
import com.nuvio.app.features.servers.ServerItemRef
import com.nuvio.app.features.servers.smb.SmbFilenameParser
import com.nuvio.app.features.settings.applyAppBranding
import com.nuvio.app.features.tracking.TrackingLibraryProvider
import com.nuvio.app.features.tracking.TrackingLibraryTab
import com.nuvio.app.features.tracking.TrackingLibraryTabKind
import com.nuvio.app.features.tracking.TrackingMembershipApplyResult
import com.nuvio.app.features.tracking.TrackingMembershipResolution
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.tracking.TrackingRefreshIntent
import com.nuvio.app.features.tracking.TrackingSettingsRepository
import com.nuvio.app.features.tracking.supportsContentType
import com.nuvio.app.features.tracking.effectiveLibrarySourceMode as resolveEffectiveLibrarySourceMode
import com.nuvio.app.features.tracking.providerId
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.library_local_tab_title
import nuvio.composeapp.generated.resources.library_server_title_unsupported
import nuvio.composeapp.generated.resources.library_other
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString

object LibraryRepository {
    private const val pushDebounceMs = 500L

    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val log = Logger.withTag("LibraryRepository")

    private val _uiState = MutableStateFlow(LibraryUiState())
    val uiState: StateFlow<LibraryUiState> = _uiState.asStateFlow()

    private val _localMutationEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
    internal val localMutationEvents: SharedFlow<Unit> = _localMutationEvents.asSharedFlow()

    private val localState = LibraryLocalState()
    private val loadLock = SynchronizedObject()
    private val nuvioSyncMutex = Mutex()
    private val persistenceLock = SynchronizedObject()
    private val lastPersistedRevisionByProfile = mutableMapOf<Int, Long>()
    internal var syncAdapter: LibrarySyncAdapter = SupabaseLibrarySyncAdapter

    init {
        ensureTrackingProvidersRegistered()
        syncScope.launch {
            TrackingProviderRegistry.connectedProviderIds.collectLatest {
                TrackingProviderRegistry.connectedLibraryProviders().forEach(TrackingLibraryProvider::prepare)
                activeLibraryProvider()?.let { provider ->
                    refreshLibraryProvider(
                        provider = provider,
                        reason = "connection state change",
                        intent = provider.connectionRefreshIntent,
                    )
                }
                publish()
            }
        }
        syncScope.launch {
            TrackingSettingsRepository.uiState
                .map { it.librarySourceMode }
                .distinctUntilChanged()
                .collectLatest {
                    publish()
                    activeLibraryProvider()?.let { provider ->
                        provider.prepare()
                        refreshLibraryProviderAsync(provider)
                    }
                }
        }
        TrackingProviderRegistry.libraryProviders().forEach { provider ->
            syncScope.launch {
                provider.changes.collectLatest {
                    if (TrackingProviderRegistry.isAuthenticated(provider.providerId)) {
                        publish()
                    }
                }
            }
        }
        syncScope.launch {
            kotlinx.coroutines.flow.combine(
                CustomPosterUrlRepository.pattern,
                CustomPosterUrlRepository.enabledScreens
            ) { _, _ -> Unit }
                .distinctUntilChanged()
                .drop(1)
                .collectLatest { publish() }
        }
    }

    fun ensureLoaded() {
        ensureTrackingProvidersRegistered()
        TrackingProviderRegistry.ensureLoaded()
        TrackingSettingsRepository.ensureLoaded()
        TrackingProviderRegistry.libraryProviders().forEach(TrackingLibraryProvider::ensureLoaded)
        while (true) {
            val activeProfileId = ProfileRepository.activeProfileId
            val snapshot = localState.snapshot()
            if (snapshot.hasLoaded && snapshot.token.profileId == activeProfileId) break
            loadFromDisk(activeProfileId)
        }
        TrackingProviderRegistry.connectedLibraryProviders().forEach(TrackingLibraryProvider::prepare)
        activeLibraryProvider()?.let(::refreshLibraryProviderAsync)
    }

    fun onProfileChanged(profileId: Int) {
        val current = localState.snapshot()
        if (profileId == current.token.profileId && current.hasLoaded) return

        if (!loadFromDisk(profileId)) return
        TrackingProviderRegistry.libraryProviders().forEach(TrackingLibraryProvider::onProfileChanged)
        TrackingProviderRegistry.connectedLibraryProviders().forEach(TrackingLibraryProvider::prepare)
        activeLibraryProvider()?.let(::refreshLibraryProviderAsync)
    }

    fun clearLocalState() {
        val transition = synchronized(loadLock) { localState.reset() }
        transition.detachedPushJob?.cancel()
        TrackingProviderRegistry.libraryProviders().forEach(TrackingLibraryProvider::clearLocalState)
        _uiState.value = LibraryUiState()
    }

    internal fun runAccountStorageWipe(wipeStorage: () -> Unit) {
        synchronized(loadLock) {
            val transition = localState.reset()
            transition.detachedPushJob?.cancel()
            synchronized(persistenceLock) {
                try {
                    wipeStorage()
                } finally {
                    lastPersistedRevisionByProfile.clear()
                }
            }
        }
    }

    private fun loadFromDisk(profileId: Int): Boolean {
        var shouldPublish = false
        val loaded = synchronized(loadLock) {
            if (ProfileRepository.activeProfileId != profileId) return@synchronized false
            val current = localState.snapshot()
            if (current.hasLoaded && current.token.profileId == profileId) {
                return@synchronized true
            }

            val transition = localState.beginProfileLoad(profileId)
            transition.detachedPushJob?.cancel()
            shouldPublish = completeLoadFromDisk(transition.snapshot.token)
            shouldPublish
        }
        if (shouldPublish) publish()
        return loaded
    }

    private fun completeLoadFromDisk(token: LibraryProfileToken): Boolean {
        val storedPayload = try {
            LibraryStorage.loadStoredPayload(token.profileId)
        } catch (err: Throwable) {
            log.w(err) { "Failed to load library from disk for profile=${token.profileId}" }
            StoredLibraryPayload()
        }

        return localState.completeProfileLoad(
            token = token,
            activeProfileId = ProfileRepository.activeProfileId,
            items = storedPayload.items,
            deltaCursorEventId = storedPayload.deltaCursorEventId,
            deltaInitialized = storedPayload.deltaInitialized,
            pendingUpsertKeys = storedPayload.pendingUpsertKeys,
            pendingDeleteKeys = storedPayload.pendingDeleteKeys,
        ) != null
    }

    suspend fun pullFromServer(
        profileId: Int,
        refreshIntent: TrackingRefreshIntent = TrackingRefreshIntent.AUTOMATIC,
    ) {
        val operationToken = activeOperationToken(profileId) ?: run {
            log.d { "Skipping library pull for inactive profile $profileId" }
            return
        }

        activeLibraryProvider()?.let { provider ->
            refreshLibraryProvider(
                provider = provider,
                reason = "explicit pull",
                intent = refreshIntent,
            )
            if (!isActiveOperation(operationToken)) return
            publish()
            return
        }

        nuvioSyncMutex.withLock {
            val serializedToken = activeOperationToken(profileId) ?: return@withLock
            val pullSnapshot = localState.markPullStarted(serializedToken) ?: return@withLock

            try {
                if (!pullSnapshot.deltaInitialized) {
                    val cursorBeforeSnapshot = syncAdapter.getDeltaCursor(profileId)
                    val serverItems = syncAdapter.pullSnapshot(
                        profileId = profileId,
                        pageSize = librarySnapshotPageSize,
                    )
                    val applyResult = localState.applyServerItems(
                        pullSnapshot = pullSnapshot,
                        serverItems = serverItems,
                        cursorEventId = cursorBeforeSnapshot,
                    ) ?: return@withLock
                    persist(applyResult.snapshot)
                    publish()
                    if (applyResult.preservedLocalItems) {
                        log.i {
                            "Merged pending local library changes during snapshot bootstrap " +
                                "profile=$profileId items=${applyResult.snapshot.items.size}"
                        }
                    }
                }
                pullLibraryDelta(serializedToken, profileId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                log.e(error) { "Failed to pull library from server" }
            }
        }
    }

    private suspend fun pullLibraryDelta(
        token: LibraryProfileToken,
        profileId: Int,
    ) {
        val initialSnapshot = localState.snapshot()
        if (initialSnapshot.token != token) return
        consumeCursorPages(
            initialCursor = initialSnapshot.deltaCursorEventId,
            pageSize = libraryDeltaPageSize,
            fetchPage = { cursor, limit ->
                if (isActiveOperation(token)) {
                    syncAdapter.pullDelta(
                        profileId = profileId,
                        sinceEventId = cursor,
                        limit = limit,
                    )
                } else {
                    emptyList()
                }
            },
            applyPage = { events, _ ->
                if (!isActiveOperation(token)) {
                    null
                } else {
                    localState.applyDeltaEvents(token, events)?.also { snapshot ->
                        persist(snapshot)
                        publish()
                    }?.deltaCursorEventId
                }
            },
        )
    }

    private fun activeOperationToken(profileId: Int): LibraryProfileToken? {
        if (ProfileRepository.activeProfileId != profileId) return null
        if (!loadFromDisk(profileId)) return null
        return localState.currentTokenIfLoaded(profileId)
            ?.takeIf { ProfileRepository.activeProfileId == profileId }
    }

    private fun isActiveOperation(token: LibraryProfileToken): Boolean =
        localState.isCurrent(token) && ProfileRepository.activeProfileId == token.profileId

    suspend fun toggleSaved(
        item: LibraryItem,
        confirmedRemovalProviders: Set<TrackingProviderId> = emptySet(),
    ): TrackingMembershipApplyResult = withAddonLibraryEvent(item.id, item.type) {
        toggleSavedInternal(item, confirmedRemovalProviders)
    }

    private suspend fun toggleSavedInternal(
        item: LibraryItem,
        confirmedRemovalProviders: Set<TrackingProviderId>,
    ): TrackingMembershipApplyResult {
        ensureLoaded()

        activeLibraryProvider()?.let { provider ->
            if (item.isServerItem) throw IllegalStateException(getString(Res.string.library_server_title_unsupported))
            val providerMembership = provider.membership(item)
            val desiredMembership = provider.toggledDefaultMembership(providerMembership)
            log.i {
                "toggleSaved routed to ${provider.providerId.storageId} library source " +
                    "item=${item.id} type=${item.type} profile=${localState.snapshot().token.profileId}"
            }
            return applyMembershipChanges(
                item = item,
                desiredMembership = desiredMembership,
                confirmedRemovalProviders = confirmedRemovalProviders,
                targetProviderIds = setOf(provider.providerId),
                updateLocal = false,
            )
        }

        return toggleLocalSavedInternal(item)
    }

    fun toggleLocalSaved(item: LibraryItem) {
        ensureLoaded()
        withAddonLibraryEvent(item.id, item.type) {
            toggleLocalSavedInternal(item)
        }
    }

    private fun toggleLocalSavedInternal(item: LibraryItem): TrackingMembershipApplyResult {
        val result = localState.toggle(
            item.copy(savedAtEpochMs = LibraryClock.nowEpochMs()),
        )
        if (result.isSaved) {
            log.i {
                "Saving local library item item=${item.id} type=${item.type} " +
                    "profile=${result.snapshot.token.profileId}"
            }
        } else {
            log.i {
                "Removing local library item id=${item.id} type=${item.type} " +
                    "profile=${result.snapshot.token.profileId}"
            }
        }
        persist(result.snapshot)
        publish()
        if (!ServerItemRef.isServerId(item.id)) {
            _localMutationEvents.tryEmit(Unit)
        }
        pushToServer(result.snapshot)
        return TrackingMembershipApplyResult()
    }

    fun save(item: LibraryItem) {
        ensureLoaded()
        val snapshot = localState.upsert(item.copy(savedAtEpochMs = LibraryClock.nowEpochMs()))
        log.i {
            "Saving local library item item=${item.id} type=${item.type} profile=${snapshot.token.profileId}"
        }
        persist(snapshot)
        publish()
        if (!ServerItemRef.isServerId(item.id)) {
            _localMutationEvents.tryEmit(Unit)
        }
        pushToServer(snapshot)
    }

    internal fun syncServerConnectionItems(connectionId: String, items: List<LibraryItem>) {
        ensureLoaded()
        val result = localState.replaceServerConnectionItems(connectionId, items)
        if (result.affectedCount > 0) {
            log.i {
                "Synced device-local server items connection=$connectionId " +
                    "count=${items.size} affected=${result.affectedCount} persist=${result.needsPersist} " +
                    "profile=${result.snapshot.token.profileId}"
            }
            if (result.needsPersist) {
                persist(result.snapshot)
            }
            publish()
        }
    }

    internal fun removeServerConnectionItems(connectionId: String) {
        syncServerConnectionItems(connectionId, emptyList())
    }

    /**
     * Removes orphaned or stale device-local server items (`srv1:`) matching [shouldRemove]
     * without touching manually saved titles or queuing cloud deletes.
     */
    internal fun pruneServerItems(shouldRemove: (ServerItemRef) -> Boolean): Int {
        ensureLoaded()
        val result = localState.pruneServerItems(shouldRemove)
        if (result.affectedCount > 0) {
            log.i {
                "Pruned orphaned server library items count=${result.affectedCount} profile=${result.snapshot.token.profileId}"
            }
            persist(result.snapshot)
            publish()
        }
        return result.affectedCount
    }

    internal fun serverItemCount(connectionId: String): Int {
        ensureLoaded()
        return localState.serverItemCount(connectionId)
    }

    /**
     * Removes all saved items from the local library state (including auto-added server titles),
     * persists, publishes, and schedules cloud deletes for non-server items.
     */
    fun clearAllLocalItems(): Int {
        ensureLoaded()
        val result = localState.clearAll()
        if (result.affectedCount > 0) {
            log.i {
                "Cleared all local library items count=${result.affectedCount} profile=${result.snapshot.token.profileId}"
            }
            persist(result.snapshot)
            publish()
            if (result.nonServerAffected) {
                _localMutationEvents.tryEmit(Unit)
            }
            if (result.snapshot.hasPendingPush) {
                pushToServer(result.snapshot)
            }
        }
        return result.affectedCount
    }

    fun remove(id: String) {
        ensureLoaded()
        val removedType = if (AddonEventDispatcher.hasEnabledAddonFor(ADDON_LIBRARY_RESOURCE)) savedItem(id)?.type else null
        val result = localState.removeById(id)
        if (result.affectedCount > 0) {
            removedType?.let { type ->
                AddonEventDispatcher.library(type = type, id = id, action = AddonLibraryAction.LIBRARY_REMOVE)
            }
            log.i {
                "Removing local library item id=$id profile=${result.snapshot.token.profileId} " +
                    "removed=${result.affectedCount}"
            }
            persist(result.snapshot)
            publish()
            if (result.nonServerAffected) {
                _localMutationEvents.tryEmit(Unit)
            }
            pushToServer(result.snapshot)
        }
    }

    private fun remove(id: String, type: String) {
        ensureLoaded()
        val result = localState.remove(id, type)
        if (result.affectedCount > 0) {
            log.i {
                "Removing local library item id=$id type=$type profile=${result.snapshot.token.profileId}"
            }
            persist(result.snapshot)
            publish()
            if (result.nonServerAffected) {
                _localMutationEvents.tryEmit(Unit)
            }
            pushToServer(result.snapshot)
        }
    }

    fun isSaved(id: String, type: String? = null): Boolean {
        ensureLoaded()

        if (ServerItemRef.isServerId(id)) {
            return if (type != null) {
                localState.contains(id, type)
            } else {
                localState.containsId(id)
            }
        }

        activeLibraryProvider()?.let { provider -> return provider.contains(id, type) }

        return if (type != null) {
            localState.contains(id, type)
        } else {
            localState.containsId(id)
        }
    }

    fun savedItem(id: String): LibraryItem? {
        ensureLoaded()

        if (ServerItemRef.isServerId(id)) {
            return localState.findById(id)
        }

        activeLibraryProvider()?.let { provider -> return provider.find(id) }

        return localState.findById(id)
    }

    fun libraryListTabs(item: LibraryItem? = null): List<TrackingLibraryTab> =
        libraryTabsWithLocal(
            TrackingProviderRegistry.connectedLibraryProviders()
                .flatMap { provider -> provider.snapshot().tabs },
        ).filter { tab ->
            item == null || (tab.supportsContentType(item.type) && (!item.isServerItem || tab.key == LOCAL_LIBRARY_LIST_KEY))
        }

    internal fun listManagementContext(): LibraryManagementContext? {
        val source = effectiveLibrarySourceMode()
        val provider = activeLibraryProvider(source) ?: return null
        if (provider.listManager == null) return null
        val account = TrackingProviderRegistry.authProvider(provider.providerId) ?: return null
        return LibraryManagementContext(ProfileRepository.activeProfileId, source, account.accountGeneration)
    }

    internal fun listManager(context: LibraryManagementContext): com.nuvio.app.features.tracking.TrackingListManager {
        check(context == listManagementContext()) { "Library account changed" }
        return requireNotNull(activeLibraryProvider(context.source)?.listManager)
    }

    suspend fun getMembershipSnapshot(item: LibraryItem): Map<String, Boolean> {
        ensureLoaded()
        val inLocal = localState.contains(item.id, item.type)
        val memberships = linkedMapOf<String, Boolean>()
        if (!item.isServerItem) {
            TrackingProviderRegistry.connectedLibraryProviders().forEach { provider ->
                memberships += provider.membership(item)
            }
        }
        return libraryMembershipWithLocal(inLocal = inLocal, providerMembership = memberships)
    }

    suspend fun applyMembershipChanges(
        item: LibraryItem,
        desiredMembership: Map<String, Boolean>,
        confirmedRemovalProviders: Set<TrackingProviderId> = emptySet(),
    ): TrackingMembershipApplyResult = withAddonLibraryEvent(item.id, item.type) {
        applyMembershipChanges(
            item = item,
            desiredMembership = desiredMembership,
            confirmedRemovalProviders = confirmedRemovalProviders,
            targetProviderIds = null,
            updateLocal = true,
        )
    }

    private inline fun <T> withAddonLibraryEvent(id: String, type: String, mutation: () -> T): T {
        if (!AddonEventDispatcher.hasEnabledAddonFor(ADDON_LIBRARY_RESOURCE)) return mutation()
        val wasSaved = isSaved(id, type)
        val result = mutation()
        val isSavedNow = isSaved(id, type)
        if (wasSaved != isSavedNow) {
            AddonEventDispatcher.library(
                type = type,
                id = id,
                action = if (isSavedNow) AddonLibraryAction.LIBRARY_ADD else AddonLibraryAction.LIBRARY_REMOVE,
            )
        }
        return result
    }

    private suspend fun applyMembershipChanges(
        item: LibraryItem,
        desiredMembership: Map<String, Boolean>,
        confirmedRemovalProviders: Set<TrackingProviderId>,
        targetProviderIds: Set<TrackingProviderId>?,
        updateLocal: Boolean,
    ): TrackingMembershipApplyResult {
        ensureLoaded()
        val localDesired = desiredMembership[LOCAL_LIBRARY_LIST_KEY] == true
        val currentlyInLocal = localState.contains(item.id, item.type)
        val profileId = localState.snapshot().token.profileId
        val requestedChanges = TrackingProviderRegistry.connectedLibraryProviders()
            .filter { provider -> targetProviderIds == null || provider.providerId in targetProviderIds }
            .mapNotNull { provider ->
                val providerListKeys = provider.snapshot().tabs.mapTo(mutableSetOf(), TrackingLibraryTab::key)
                val providerMembership = desiredMembership.filterKeys(providerListKeys::contains)
                providerMembership.takeIf { membership -> membership.isNotEmpty() }?.let { membership ->
                    provider to membership
                }
            }
        if (item.isServerItem && requestedChanges.any { (_, membership) -> membership.values.any { it } }) {
            throw IllegalStateException(getString(Res.string.library_server_title_unsupported))
        }
        val providerChanges = if (item.isServerItem) emptyList() else requestedChanges
        val requiredConfirmations = providerChanges.mapNotNull { (provider, providerMembership) ->
            provider.membershipRemovalConfirmation(item, providerMembership)
                ?.takeUnless { confirmation -> confirmation.providerId in confirmedRemovalProviders }
        }
        log.i {
            "Applying library membership item=${item.id} type=${item.type} profile=$profileId " +
                "localDesired=$localDesired currentlyInLocal=$currentlyInLocal " +
                "connectedProviders=${TrackingProviderRegistry.connectedProviderIdsSnapshot()}"
        }
        if (requiredConfirmations.isNotEmpty()) {
            return TrackingMembershipApplyResult(
                requiredRemovalConfirmations = requiredConfirmations,
            )
        }
        if (updateLocal && localDesired != currentlyInLocal) {
            if (localDesired) {
                save(item)
            } else {
                remove(item.id, item.type)
            }
        }

        var firstFailure: Throwable? = null
        val resolutions = mutableListOf<TrackingMembershipResolution>()
        providerChanges.forEach { (provider, providerMembership) ->
            try {
                provider.applyMembership(
                    profileId = profileId,
                    item = item,
                    desiredMembership = providerMembership,
                    destructiveRemovalConfirmed = provider.providerId in confirmedRemovalProviders,
                )?.let(resolutions::add)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (firstFailure == null) firstFailure = error
                log.e(error) { "Failed to update ${provider.providerId.storageId} library membership" }
            }
        }
        publish()
        firstFailure?.let { throw it }
        return TrackingMembershipApplyResult(resolutions = resolutions)
    }

    suspend fun removeFromList(
        item: LibraryItem,
        listKey: String,
        confirmedRemovalProviders: Set<TrackingProviderId> = emptySet(),
    ): TrackingMembershipApplyResult = withAddonLibraryEvent(item.id, item.type) {
        removeFromListInternal(item, listKey, confirmedRemovalProviders)
    }

    private suspend fun removeFromListInternal(
        item: LibraryItem,
        listKey: String,
        confirmedRemovalProviders: Set<TrackingProviderId>,
    ): TrackingMembershipApplyResult {
        ensureLoaded()
        val targetProvider = TrackingProviderRegistry.connectedLibraryProviders()
            .firstOrNull { provider -> provider.snapshot().tabs.any { tab -> tab.key == listKey } }
        val currentMembership = if (listKey == LOCAL_LIBRARY_LIST_KEY) {
            mapOf(LOCAL_LIBRARY_LIST_KEY to localState.contains(item.id, item.type))
        } else {
            targetProvider?.membership(item).orEmpty()
        }
        val desiredMembership = libraryMembershipWithRemovedList(
            currentMembership = currentMembership,
            listKey = listKey,
        )
        return applyMembershipChanges(
            item = item,
            desiredMembership = desiredMembership,
            confirmedRemovalProviders = confirmedRemovalProviders,
            targetProviderIds = targetProvider?.let { provider -> setOf(provider.providerId) }.orEmpty(),
            updateLocal = listKey == LOCAL_LIBRARY_LIST_KEY,
        )
    }

    private fun pushToServer(
        snapshot: LibraryLocalSnapshot,
        delayMs: Long = pushDebounceMs,
    ) {
        if (!snapshot.hasPendingPush) return
        val authState = AuthRepository.state.value
        val profileId = snapshot.token.profileId
        if (authState !is AuthState.Authenticated) {
            log.w { "Skipping library push: auth state is ${authState::class.simpleName} profile=$profileId" }
            return
        }
        if (authState.isAnonymous) {
            log.w { "Skipping library push: anonymous auth user=${authState.userId} profile=$profileId" }
            return
        }
        val pushJob = syncScope.launch(start = CoroutineStart.LAZY) {
            delay(delayMs)
            nuvioSyncMutex.withLock {
                if (!localState.isCurrent(snapshot)) {
                    val current = localState.snapshot()
                    log.d {
                        "Skipping stale debounced library push scheduled=${snapshot.token} " +
                            "current=${current.token} scheduledRevision=${snapshot.revision} " +
                            "currentRevision=${current.revision}"
                    }
                    return@withLock
                }
                val currentAuthState = AuthRepository.state.value
                if (currentAuthState !is AuthState.Authenticated || currentAuthState.isAnonymous) {
                    return@withLock
                }
                runCatching {
                    val itemsByKey = snapshot.items.associateBy { item ->
                        libraryItemKey(item.id, item.type)
                    }
                    val upsertItems = snapshot.pendingUpsertKeys.mapNotNull { key ->
                        itemsByKey[libraryItemKey(key.contentId, key.contentType)]
                    }.filterNot { ServerItemRef.isServerId(it.id) }
                    syncAdapter.pushItems(profileId, upsertItems)
                    syncAdapter.deleteItems(profileId, snapshot.pendingDeleteKeys.filterNot { ServerItemRef.isServerId(it.contentId) })
                    localState.markPushCompleted(snapshot)?.let(::persist)
                    log.i {
                        "Library delta push completed profile=$profileId " +
                            "upserts=${upsertItems.size} deletes=${snapshot.pendingDeleteKeys.size}"
                    }
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    log.e(error) {
                        "Failed to push library delta profile=$profileId " +
                            "upserts=${snapshot.pendingUpsertKeys.size} deletes=${snapshot.pendingDeleteKeys.size}"
                    }
                }
            }
        }
        pushJob.invokeOnCompletion { localState.clearPushJob(pushJob) }

        val installResult = localState.installPushJob(snapshot, pushJob)
        if (!installResult.installed) {
            pushJob.cancel()
            return
        }
        installResult.detachedPushJob?.cancel()
        pushJob.start()
    }

    internal fun exportForMariaDb(profileId: Int): List<LibraryItem> {
        ensureLoaded()
        if (localState.snapshot().token.profileId != profileId) {
            loadFromDisk(profileId)
        }
        return localState.snapshot().items.filterNot { ServerItemRef.isServerId(it.id) }
    }

    internal fun applyMariaDbItems(profileId: Int, mergedItems: List<LibraryItem>) {
        ensureLoaded()
        if (localState.snapshot().token.profileId != profileId) {
            loadFromDisk(profileId)
        }
        val result = localState.applyMariaDbItems(mergedItems)
        if (result.needsPersist) {
            persist(result.snapshot)
            publish()
        }
    }

    internal fun exportAllLocalItems(profileId: Int = ProfileRepository.activeProfileId): List<LibraryItem> {
        ensureLoaded()
        if (localState.snapshot().token.profileId != profileId) {
            loadFromDisk(profileId)
        }
        return localState.snapshot().items
    }

    internal fun importBackupItems(
        items: List<LibraryItem>,
        replace: Boolean,
        profileId: Int = ProfileRepository.activeProfileId,
    ): Int {
        ensureLoaded()
        if (localState.snapshot().token.profileId != profileId) {
            loadFromDisk(profileId)
        }
        val result = localState.importBackupItems(items, replace)
        if (result.needsPersist) {
            persist(result.snapshot)
        }
        publish()
        if (result.nonServerAffected) {
            _localMutationEvents.tryEmit(Unit)
            pushToServer(result.snapshot)
        }
        return items.size
    }

    private fun publish() {
        val localSnapshot = localState.snapshot()
        val sourceMode = effectiveLibrarySourceMode()
        activeLibraryProvider(sourceMode)?.let { provider ->
            val providerSnapshot = provider.snapshot()
            val localServerItems = localSnapshot.items
                .filter { ServerItemRef.isServerId(it.id) }
                .sortedByDescending { it.savedAtEpochMs }
            val mergedItems = mergeProviderAndLocalServerItems(providerSnapshot.items, localServerItems)
            val mergedSections = mergeProviderAndLocalServerSections(providerSnapshot.sections, localServerItems)
            val newUiState = LibraryUiState(
                sourceMode = sourceMode,
                items = mergedItems,
                sections = mergedSections,
                isLoaded = providerSnapshot.hasLoaded || localServerItems.isNotEmpty(),
                isLoading = providerSnapshot.isLoading,
                errorMessage = providerSnapshot.errorMessage,
            )
            localState.runIfTokenCurrent(localSnapshot.token) {
                _uiState.value = newUiState
            }
            return
        }

        val items = deduplicateServerLibraryItems(
            localSnapshot.items.sortedByDescending { it.savedAtEpochMs },
        )
        val sections = items
            .groupBy { it.type }
            .map { (type, typeItems) ->
                LibrarySection(
                    type = type,
                    displayTitle = type.toLibraryDisplayTitle(),
                    items = typeItems.sortedByDescending { it.savedAtEpochMs },
                )
            }
            .sortedBy { it.displayTitle }

        val newUiState = LibraryUiState(
            sourceMode = LibrarySourceMode.LOCAL,
            items = items,
            sections = sections,
            isLoaded = localSnapshot.hasLoaded,
            isLoading = localSnapshot.isLoading,
            errorMessage = null,
        )
        localState.runIfCurrent(localSnapshot) {
            _uiState.value = newUiState
        }
    }

    private fun persist(snapshot: LibraryLocalSnapshot) {
        val storedPayload = try {
            LibraryStoragePayloadCodec.toStoredPayload(snapshot)
        } catch (err: Throwable) {
            log.w(err) { "Failed to prepare library payload for persistence profile=${snapshot.token.profileId}" }
            return
        }
        synchronized(persistenceLock) {
            val profileId = snapshot.token.profileId
            val lastPersistedRevision = lastPersistedRevisionByProfile[profileId] ?: Long.MIN_VALUE
            if (snapshot.revision <= lastPersistedRevision) return@synchronized
            if (!localState.isCurrent(snapshot.token)) return@synchronized
            try {
                LibraryStorage.saveStoredPayload(profileId, storedPayload)
                lastPersistedRevisionByProfile[profileId] = snapshot.revision
            } catch (err: Throwable) {
                log.w(err) { "Failed to persist library snapshot profile=$profileId revision=${snapshot.revision}" }
            }
        }
    }

    private fun refreshLibraryProviderAsync(provider: TrackingLibraryProvider) {
        syncScope.launch {
            refreshLibraryProvider(
                provider = provider,
                reason = "background refresh",
                intent = TrackingRefreshIntent.AUTOMATIC,
            )
            publish()
        }
    }

    private suspend fun refreshLibraryProvider(
        provider: TrackingLibraryProvider,
        reason: String,
        intent: TrackingRefreshIntent,
    ) {
        log.i {
            "Tracking library refresh request provider=${provider.providerId.storageId} " +
                "reason=$reason intent=$intent"
        }
        try {
            provider.refresh(intent)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            log.e(error) {
                "Failed to refresh ${provider.providerId.storageId} library during $reason"
            }
        }
    }

    private fun selectedLibrarySourceMode(): LibrarySourceMode {
        TrackingSettingsRepository.ensureLoaded()
        return TrackingSettingsRepository.uiState.value.librarySourceMode
    }

    private fun effectiveLibrarySourceMode(): LibrarySourceMode =
        resolveEffectiveLibrarySourceMode(
            requestedSource = selectedLibrarySourceMode(),
            isProviderAuthenticated = { providerId ->
                TrackingProviderRegistry.libraryProvider(providerId) != null &&
                    TrackingProviderRegistry.isAuthenticated(providerId)
            },
        )

    private fun activeLibraryProvider(
        sourceMode: LibrarySourceMode = effectiveLibrarySourceMode(),
    ): TrackingLibraryProvider? =
        sourceMode.providerId?.let(TrackingProviderRegistry::libraryProvider)
}

internal const val LOCAL_LIBRARY_LIST_KEY = "local"

internal fun mergeProviderAndLocalServerItems(
    providerItems: List<LibraryItem>,
    localServerItems: List<LibraryItem>,
): List<LibraryItem> {
    if (localServerItems.isEmpty()) return providerItems
    val dedupedServerItems = deduplicateServerLibraryItems(localServerItems)
    val existingKeys = providerItems.mapTo(mutableSetOf()) { libraryItemKey(it.id, it.type) }
    val extras = dedupedServerItems.filterNot { libraryItemKey(it.id, it.type) in existingKeys }
    return if (extras.isEmpty()) providerItems else providerItems + extras
}

internal fun deduplicateServerLibraryItems(items: List<LibraryItem>): List<LibraryItem> {
    if (items.size <= 1) return items
    fun richnessScore(item: LibraryItem): Int =
        (if (!item.poster.isNullOrBlank()) 4 else 0) +
            (if (!item.banner.isNullOrBlank()) 2 else 0) +
            (if (item.tmdbId != null) 2 else 0) +
            (if (!item.imdbId.isNullOrBlank()) 2 else 0) +
            (if (!item.description.isNullOrBlank()) 1 else 0)

    fun isSeriesType(type: String): Boolean {
        val t = type.trim().lowercase()
        return t == "series" || t == "tv" || t == "show"
    }

    fun sameServerLogicalItem(a: LibraryItem, b: LibraryItem): Boolean {
        val aSeries = isSeriesType(a.type)
        val bSeries = isSeriesType(b.type)
        if (aSeries != bSeries) return false
        if (!aSeries && !a.type.trim().equals(b.type.trim(), ignoreCase = true)) return false
        if (a.tmdbId != null && b.tmdbId != null && a.tmdbId != b.tmdbId) return false
        if (!a.imdbId.isNullOrBlank() && !b.imdbId.isNullOrBlank() && !a.imdbId.equals(b.imdbId, ignoreCase = true)) {
            return false
        }
        if ((a.tmdbId != null && a.tmdbId == b.tmdbId) ||
            (!a.imdbId.isNullOrBlank() && a.imdbId.equals(b.imdbId, ignoreCase = true))
        ) {
            return true
        }
        if (aSeries) {
            val normA = SmbFilenameParser.normalizeSeriesTitleKey(a.name)
            val normB = SmbFilenameParser.normalizeSeriesTitleKey(b.name)
            if (normA.isNotEmpty() && normA == normB) return true
        }
        return false
    }

    fun typeBucket(type: String): String =
        if (isSeriesType(type)) "series" else type.trim().lowercase()

    val result = ArrayList<LibraryItem>(items.size)
    val byTmdb = HashMap<Pair<String, Int>, MutableList<Int>>()
    val byImdb = HashMap<Pair<String, String>, MutableList<Int>>()
    val bySeriesTitle = HashMap<String, MutableList<Int>>()

    fun indexItem(idx: Int, item: LibraryItem) {
        val bucket = typeBucket(item.type)
        item.tmdbId?.let { tmdb ->
            val list = byTmdb.getOrPut(bucket to tmdb) { mutableListOf() }
            if (idx !in list) list += idx
        }
        item.imdbId?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let { imdb ->
            val list = byImdb.getOrPut(bucket to imdb) { mutableListOf() }
            if (idx !in list) list += idx
        }
        if (isSeriesType(item.type)) {
            val norm = SmbFilenameParser.normalizeSeriesTitleKey(item.name)
            if (norm.isNotEmpty()) {
                val list = bySeriesTitle.getOrPut(norm) { mutableListOf() }
                if (idx !in list) list += idx
            }
        }
    }

    for (item in items) {
        if (!ServerItemRef.isServerId(item.id)) {
            result += item
            continue
        }
        val bucket = typeBucket(item.type)
        var matchIdx = Int.MAX_VALUE
        fun considerCandidates(candidates: List<Int>?) {
            if (candidates == null) return
            for (idx in candidates) {
                if (idx < matchIdx && sameServerLogicalItem(result[idx], item)) {
                    matchIdx = idx
                }
            }
        }
        item.tmdbId?.let { considerCandidates(byTmdb[bucket to it]) }
        item.imdbId?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let { considerCandidates(byImdb[bucket to it]) }
        if (isSeriesType(item.type)) {
            val norm = SmbFilenameParser.normalizeSeriesTitleKey(item.name)
            if (norm.isNotEmpty()) considerCandidates(bySeriesTitle[norm])
        }

        if (matchIdx == Int.MAX_VALUE) {
            val newIdx = result.size
            result += item
            indexItem(newIdx, item)
        } else {
            val existing = result[matchIdx]
            val existingScore = richnessScore(existing)
            val candidateScore = richnessScore(item)
            if (candidateScore > existingScore || (candidateScore == existingScore && item.savedAtEpochMs > existing.savedAtEpochMs)) {
                result[matchIdx] = item
                indexItem(matchIdx, item)
            }
        }
    }
    return result
}

internal fun mergeProviderAndLocalServerSections(
    providerSections: List<LibrarySection>,
    localServerItems: List<LibraryItem>,
): List<LibrarySection> {
    if (localServerItems.isEmpty()) return providerSections
    val byType = localServerItems.groupBy { it.type }
    val consumedTypes = mutableSetOf<String>()
    val updated = providerSections.map { section ->
        val matching = byType[section.type]
        if (matching.isNullOrEmpty()) {
            section
        } else {
            consumedTypes += section.type
            section.copy(items = mergeProviderAndLocalServerItems(section.items, matching))
        }
    }
    val extraSections = byType
        .filterKeys { it !in consumedTypes }
        .map { (type, items) ->
            LibrarySection(
                type = type,
                displayTitle = type.toLibraryDisplayTitle(),
                items = deduplicateServerLibraryItems(items.sortedByDescending { it.savedAtEpochMs }),
            )
        }
        .sortedBy { it.displayTitle }
    return updated + extraSections
}

private val LibraryItem.isServerItem: Boolean
    get() = ServerItemRef.isServerId(id)
private const val DEFAULT_LOCAL_LIBRARY_TAB_TITLE = "Nuvio Library"
private const val DEFAULT_LIBRARY_OTHER_TITLE = "Other"

internal fun localLibraryListTab(): TrackingLibraryTab =
    TrackingLibraryTab(
        key = LOCAL_LIBRARY_LIST_KEY,
        title = localizedStringOrDefault(
            resource = Res.string.library_local_tab_title,
            fallback = DEFAULT_LOCAL_LIBRARY_TAB_TITLE,
        ).applyAppBranding(),
        providerId = null,
        kind = TrackingLibraryTabKind.WATCHLIST,
    )

internal fun libraryTabsWithLocal(providerTabs: List<TrackingLibraryTab>): List<TrackingLibraryTab> =
    listOf(localLibraryListTab()) + providerTabs

internal fun libraryMembershipWithLocal(
    inLocal: Boolean,
    providerMembership: Map<String, Boolean> = emptyMap(),
): Map<String, Boolean> =
    linkedMapOf<String, Boolean>(LOCAL_LIBRARY_LIST_KEY to inLocal).apply {
        putAll(providerMembership)
    }

internal fun libraryMembershipWithRemovedList(
    currentMembership: Map<String, Boolean>,
    listKey: String,
): Map<String, Boolean> =
    currentMembership.toMutableMap().apply {
        this[listKey] = false
    }

internal fun String.toLibraryDisplayTitle(): String {
    val normalized = trim()
    if (normalized.isBlank()) return localizedLibraryOtherTitle()

    return normalized
        .split('-', '_', ' ')
        .filter { it.isNotBlank() }
        .joinToString(" ") { token ->
            token.lowercase().replaceFirstChar { char -> char.uppercase() }
        }
        .ifBlank { localizedLibraryOtherTitle() }
}

private fun localizedLibraryOtherTitle(): String =
    localizedStringOrDefault(
        resource = Res.string.library_other,
        fallback = DEFAULT_LIBRARY_OTHER_TITLE,
    )

private fun localizedStringOrDefault(resource: StringResource, fallback: String): String =
    runCatching { runBlocking { getString(resource) } }
        .getOrDefault(fallback)
