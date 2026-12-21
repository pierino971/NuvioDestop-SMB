package com.nuvio.app.features.library

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import com.nuvio.app.core.ui.nuvioDesktopDragScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.ViewAgenda
import com.nuvio.app.core.ui.DisintegratingContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.controller.ControllerFocusZone
import com.nuvio.app.controller.ControllerManager
import com.nuvio.app.controller.PlatformVirtualKeyboard
import com.nuvio.app.controller.controllerFocusable
import com.nuvio.app.core.diagnostics.AppDiagnostics
import com.nuvio.app.core.ui.ComposePopupFocus
import com.nuvio.app.core.ui.ContentEntry
import com.nuvio.app.core.ui.FocusPresence
import com.nuvio.app.core.ui.LocalScreenActive
import com.nuvio.app.core.ui.ScreenActivityEffect
import com.nuvio.app.core.ui.TopBarFocus
import com.nuvio.app.core.ui.nuvioFocusBorder
import com.nuvio.app.core.ui.nuvioPrimaryContentEntry
import com.nuvio.app.core.i18n.localizedByteUnit
import com.nuvio.app.core.network.NetworkCondition
import com.nuvio.app.core.network.NetworkStatusRepository
import com.nuvio.app.core.ui.DisintegrationRequest
import com.nuvio.app.core.ui.NuvioDropdownChip
import com.nuvio.app.core.ui.NuvioDropdownOption
import com.nuvio.app.core.ui.NuvioNetworkOfflineCard
import com.nuvio.app.core.ui.NuvioScreen
import com.nuvio.app.core.ui.NuvioScreenHeader
import com.nuvio.app.core.ui.NuvioShelfSection
import com.nuvio.app.core.ui.NuvioStatusModal
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.core.ui.NuvioViewAllPillSize
import com.nuvio.app.core.ui.ScopedDisintegrationTracker
import com.nuvio.app.core.ui.SkeletonBlock
import com.nuvio.app.core.ui.nuvioConsumePointerEvents
import com.nuvio.app.core.ui.posterGridColumnCountForViewport
import com.nuvio.app.features.home.components.posterGridColumnCountForWidth
import com.nuvio.app.isDesktop
import com.nuvio.app.core.ui.rememberPosterCardStyleUiState
import com.nuvio.app.core.ui.shimmer
import com.nuvio.app.core.ui.LocalVerticalBarPadding
import com.nuvio.app.core.ui.nuvioHorizontalScrollBleed
import com.nuvio.app.features.cloud.CloudLibraryFile
import com.nuvio.app.features.cloud.CloudLibraryItem
import com.nuvio.app.features.cloud.CloudLibraryItemType
import com.nuvio.app.features.cloud.CloudLibraryRepository
import com.nuvio.app.features.cloud.CloudLibraryUiState
import com.nuvio.app.features.debrid.DebridSettingsRepository
import com.nuvio.app.features.favorites.FavoriteItem
import com.nuvio.app.features.favorites.FavoritesRepository
import com.nuvio.app.features.favorites.toLibraryItem
import com.nuvio.app.features.favorites.toMetaPreview
import com.nuvio.app.features.home.HomeCatalogSection
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.home.components.HomeEmptyStateCard
import com.nuvio.app.features.home.components.PosterGridRow
import com.nuvio.app.features.servers.ServerItemRef
import com.nuvio.app.features.servers.ServerLibraryRef
import com.nuvio.app.features.servers.ServerProviders
import com.nuvio.app.features.servers.ServerRepository
import com.nuvio.app.features.servers.message
import com.nuvio.app.features.servers.smb.SmbIndexPhase
import com.nuvio.app.features.servers.smb.SmbIndexProgress
import com.nuvio.app.features.servers.smb.SmbProvider
import com.nuvio.app.features.servers.tailscale.TailnetPlatformService
import com.nuvio.app.features.servers.tailscale.TailscaleConnectionState
import com.nuvio.app.features.servers.tailscale.TailscaleRepository
import com.nuvio.app.features.home.components.HomePosterCard
import com.nuvio.app.features.home.components.HomeSkeletonRow
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.tracking.TrackingRefreshIntent
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watching.application.WatchingState
import com.nuvio.app.core.poster.CustomPosterScreen
import com.nuvio.app.core.poster.CustomPosterUrlRepository
import com.nuvio.app.core.poster.withCustomPosterUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

@Composable
fun LibraryScreen(
    modifier: Modifier = Modifier,
    topChromePadding: Dp? = null,
    scrollToTopRequests: Flow<Unit> = emptyFlow(),
    onPosterClick: ((LibraryItem) -> Unit)? = null,
    onPosterLongClick: ((LibraryItem, LibrarySection) -> Unit)? = null,
    onSectionViewAllClick: ((LibrarySection, LibrarySortOption) -> Unit)? = null,
    onCloudFilePlay: ((CloudLibraryItem, CloudLibraryFile) -> Unit)? = null,
    onConnectCloudClick: (() -> Unit)? = null,
    onCatalogClick: ((HomeCatalogSection) -> Unit)? = null,
    onPreviewClick: ((MetaPreview) -> Unit)? = null,
    onPreviewLongClick: ((MetaPreview) -> Unit)? = null,
    onDownloadsClick: (() -> Unit)? = null,
    onBrowseSmbFolder: ((connectionId: String, rootPath: String, folderName: String) -> Unit)? = null,
    disintegrationRequest: DisintegrationRequest<String>? = null,
) {
    val uiState by remember {
        LibraryRepository.ensureLoaded()
        LibraryRepository.uiState
    }.collectAsStateWithLifecycle()
    val favoritesUiState by remember {
        FavoritesRepository.ensureLoaded()
        FavoritesRepository.uiState
    }.collectAsStateWithLifecycle()
    val libraryPosterPattern by remember {
        CustomPosterUrlRepository.ensureLoaded()
        CustomPosterUrlRepository.pattern
    }.collectAsStateWithLifecycle()
    val libraryPosterScreens by CustomPosterUrlRepository.enabledScreens.collectAsStateWithLifecycle()
    val effectivePosterPattern = remember(libraryPosterPattern, libraryPosterScreens) {
        if (CustomPosterScreen.LIBRARY in libraryPosterScreens) libraryPosterPattern else ""
    }
    val cloudUiState by CloudLibraryRepository.uiState.collectAsStateWithLifecycle()
    val cloudSettings by remember {
        DebridSettingsRepository.ensureLoaded()
        DebridSettingsRepository.uiState
    }.collectAsStateWithLifecycle()
    val watchedUiState by remember {
        WatchedRepository.ensureLoaded()
        WatchedRepository.uiState
    }.collectAsStateWithLifecycle()
    val fullyWatchedSeriesKeys by WatchedRepository.fullyWatchedSeriesKeys.collectAsStateWithLifecycle()
    val displaySettings by remember {
        LibraryDisplaySettingsRepository.ensureLoaded()
        LibraryDisplaySettingsRepository.uiState
    }.collectAsStateWithLifecycle()
    val networkStatusUiState by NetworkStatusRepository.uiState.collectAsStateWithLifecycle()
    var observedOfflineState by remember { mutableStateOf(false) }
    val serversUiState by remember {
        ServerRepository.ensureLoaded()
        ServerRepository.uiState
    }.collectAsStateWithLifecycle()
    val hasServers = serversUiState.connections.any { it.enabled }
    val browseOnlyFolders = remember(serversUiState.connections) {
        serversUiState.connections
            .filter { it.enabled }
            .flatMap { conn -> conn.browseOnlyLibraries.map { lib -> ServerLibraryRef(conn, lib) } }
    }
    var sourceModeName by rememberSaveable { mutableStateOf(LibraryViewMode.Saved.name) }
    val sourceMode = remember(sourceModeName, hasServers) {
        runCatching { LibraryViewMode.valueOf(sourceModeName) }.getOrDefault(LibraryViewMode.Saved)
            .takeUnless { it == LibraryViewMode.Servers && !hasServers }
            ?: LibraryViewMode.Saved
    }
    var serverShelves by remember { mutableStateOf<List<LibraryServerShelf>?>(null) }
    var serverShelvesRequest by remember { mutableStateOf(0) }
    var selectedProviderId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedTypeName by rememberSaveable { mutableStateOf<String?>(null) }
    var cloudSearchQuery by rememberSaveable { mutableStateOf("") }
    val selectedType = remember(selectedTypeName) {
        selectedTypeName?.let { runCatching { CloudLibraryItemType.valueOf(it) }.getOrNull() }
    }
    var selectedCloudItemKey by rememberSaveable { mutableStateOf<String?>(null) }
    var libraryGenre by rememberSaveable { mutableStateOf<String?>(null) }
    var libraryYear by rememberSaveable { mutableStateOf<String?>(null) }
    var libraryWatchedFilterName by rememberSaveable { mutableStateOf(LibraryWatchedFilter.ALL.name) }
    val libraryWatchedFilter = remember(libraryWatchedFilterName) {
        runCatching { LibraryWatchedFilter.valueOf(libraryWatchedFilterName) }.getOrDefault(LibraryWatchedFilter.ALL)
    }
    var favoritesFilterName by rememberSaveable { mutableStateOf(FavoritesTypeFilter.ALL.name) }
    val favoritesFilter = remember(favoritesFilterName) {
        runCatching { FavoritesTypeFilter.valueOf(favoritesFilterName) }.getOrDefault(FavoritesTypeFilter.ALL)
    }
    var isUpdatingAll by remember { mutableStateOf(false) }
    var isCleaningLibrary by remember { mutableStateOf(false) }
    var showCleanConfirm by remember { mutableStateOf(false) }
    val smbProvider = remember {
        (ServerProviders.forId(SmbProvider.ID) as? SmbProvider) ?: SmbProvider.shared
    }
    val isSmbIndexing by remember(smbProvider) {
        smbProvider.progress.map { it.isNotEmpty() }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = smbProvider.progress.value.isNotEmpty())
    val smbSummariesMap by smbProvider.summaries.collectAsStateWithLifecycle()
    val smbIndexFailures by smbProvider.indexFailures.collectAsStateWithLifecycle()
    val tailscaleUiState by TailscaleRepository.uiState.collectAsStateWithLifecycle()
    val unifiedSummaryStats by produceState(
        initialValue = UnifiedLibraryStats(),
        key1 = uiState.items,
        key2 = serversUiState.connections,
        key3 = smbSummariesMap,
    ) {
        value = withContext(Dispatchers.Default) {
            val enabledSmbIds = serversUiState.connections
                .asSequence()
                .filter { it.enabled && it.providerId == SmbProvider.ID }
                .map { it.id }
                .toSet()
            val uniqueItems = uiState.items.distinctBy { libraryDisplayItemKey(it) }
            val savedSmbConnectionIds = uniqueItems
                .asSequence()
                .mapNotNull { ServerItemRef.parse(it.id)?.connectionId }
                .filter { it in enabledSmbIds }
                .toSet()
            val smbUnified = smbProvider.unifiedStatsFor(serversUiState.connections, savedSmbConnectionIds)
            val movies = uniqueItems.count { it.type.equals("movie", ignoreCase = true) }
            val series = uniqueItems.count {
                it.type.equals("series", ignoreCase = true) ||
                    it.type.equals("tv", ignoreCase = true) ||
                    it.type.equals("show", ignoreCase = true)
            }
            UnifiedLibraryStats(
                totalTitles = uniqueItems.size,
                movieCount = movies,
                seriesCount = series,
                episodeCount = smbUnified.episodeCount,
                fileCount = smbUnified.fileCount,
            )
        }
    }
    val coroutineScope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    val displayedServerShelves = remember(serverShelves, displaySettings.sortOption) {
        val serverSort = effectiveServerSortOption(displaySettings.sortOption)
        serverShelves?.map { shelf ->
            val section = shelf.section ?: return@map shelf
            shelf.copy(section = section.copy(items = sortMetaPreviews(section.items, serverSort)))
        }
    }
    val effectiveCloudSort = effectiveCloudSortOption(displaySettings.sortOption)
    val effectiveFavoritesSort = effectiveLibrarySortOption(
        selected = displaySettings.sortOption,
        sourceMode = LibrarySourceMode.LOCAL,
    )
    val filteredFavoriteItems = remember(favoritesUiState.items, favoritesFilter, effectiveFavoritesSort) {
        val filtered = favoritesUiState.items.filter { item ->
            when (favoritesFilter) {
                FavoritesTypeFilter.ALL -> true
                FavoritesTypeFilter.MOVIES -> item.canonicalType == "movie"
                FavoritesTypeFilter.SERIES -> item.canonicalType == "series"
            }
        }
        val asLibrary = filtered.map { it.toLibraryItem() }
        val sortedLibrary = sortLibraryItems(
            items = asLibrary,
            selected = effectiveFavoritesSort,
            sourceMode = LibrarySourceMode.LOCAL,
        )
        val byKey = filtered.associateBy { "${it.type}:${it.id}" }
        sortedLibrary.mapNotNull { byKey["${it.type}:${it.id}"] }
    }

    ScreenActivityEffect(listState) { screenActive ->
        if (!screenActive) listState.stopScroll()
    }
    val isRemoteSource = uiState.sourceMode != LibrarySourceMode.LOCAL
    val effectiveSortOption = effectiveLibrarySortOption(
        selected = displaySettings.sortOption,
        sourceMode = uiState.sourceMode,
    )
    val orderListKeys = if (sourceMode != LibraryViewMode.Saved) emptyList() else {
        if (displaySettings.layoutMode == LibraryLayoutMode.HORIZONTAL) uiState.sections.map { it.type }
        else listOfNotNull(uiState.sections.firstOrNull { it.type == displaySettings.selectedSectionKey }?.type
            ?: uiState.sections.firstOrNull()?.type)
    }
    val providerOrders = rememberLibraryProviderOrders(uiState.sourceMode, orderListKeys, effectiveSortOption)
    val visibleSortOption = if (providerOrders.failed) LibrarySortOption.DEFAULT else effectiveSortOption
    val sortedSections by produceState(
        initialValue = emptyList<LibrarySection>(),
        uiState.sections,
        displaySettings,
        uiState.sourceMode,
        sourceMode,
        providerOrders,
    ) {
        value = if (sourceMode == LibraryViewMode.Saved && displaySettings.layoutMode == LibraryLayoutMode.HORIZONTAL) {
            withContext(Dispatchers.Default) {
                sortLibrarySections(
                    sections = uiState.sections,
                    selected = visibleSortOption,
                    sourceMode = uiState.sourceMode,
                    providerOrders = providerOrders.ranks,
                )
            }
        } else {
            emptyList()
        }
    }
    val emptyVerticalProjection = remember {
        LibraryVerticalProjection(
            availableSections = emptyList(),
            selectedSectionKey = null,
            availableTypes = emptyList(),
            selectedType = null,
            entries = emptyList(),
        )
    }
    val verticalProjection by produceState(
        initialValue = emptyVerticalProjection,
        uiState.sections,
        uiState.sourceMode,
        libraryGenre,
        libraryYear,
        libraryWatchedFilter,
        watchedUiState.watchedKeys,
        fullyWatchedSeriesKeys,
        displaySettings,
        sourceMode,
        providerOrders,
    ) {
        value = if (sourceMode == LibraryViewMode.Saved && displaySettings.layoutMode == LibraryLayoutMode.VERTICAL) {
            withContext(Dispatchers.Default) {
                buildLibraryVerticalProjection(
                    sections = uiState.sections,
                    sourceMode = uiState.sourceMode,
                    selectedSectionKey = displaySettings.selectedSectionKey,
                    selectedType = displaySettings.selectedType,
                    sortOption = visibleSortOption,
                    providerOrders = providerOrders.ranks,
                    selectedGenre = libraryGenre,
                    selectedYear = libraryYear,
                    watchedFilter = libraryWatchedFilter,
                    isWatched = { item ->
                        WatchingState.isPosterWatched(
                            watchedKeys = watchedUiState.watchedKeys,
                            item = item.toMetaPreview(),
                            fullyWatchedSeriesKeys = fullyWatchedSeriesKeys,
                        )
                    },
                )
            }
        } else {
            emptyVerticalProjection
        }
    }
    val retryLibraryLoad: () -> Unit = {
        NetworkStatusRepository.requestRefresh(force = true)
        coroutineScope.launch {
            LibraryRepository.pullFromServer(
                profileId = ProfileRepository.activeProfileId,
                refreshIntent = TrackingRefreshIntent.USER_INITIATED,
            )
        }
    }

    ScreenActivityEffect(networkStatusUiState.condition, isRemoteSource) { screenActive ->
        if (!screenActive) return@ScreenActivityEffect
        when (networkStatusUiState.condition) {
            NetworkCondition.NoInternet,
            NetworkCondition.ServersUnreachable,
            -> {
                observedOfflineState = true
            }

            NetworkCondition.Online -> {
                if (!observedOfflineState) return@ScreenActivityEffect
                observedOfflineState = false
                if (isRemoteSource) {
                    coroutineScope.launch {
                        LibraryRepository.pullFromServer(ProfileRepository.activeProfileId)
                    }
                }
            }

            NetworkCondition.Unknown,
            NetworkCondition.Checking,
            -> Unit
        }
    }

    ScreenActivityEffect(scrollToTopRequests) { screenActive ->
        if (!screenActive) return@ScreenActivityEffect
        scrollToTopRequests.collect {
            listState.animateScrollToItem(0)
        }
    }

    val enabledSmbConfigSignature = remember(serversUiState.connections) {
        serversUiState.connections
            .filter { it.enabled && it.providerId == SmbProvider.ID }
            .joinToString("|") { conn ->
                "${conn.id}:${conn.selectedLibraries.joinToString(",") { it.id }}"
            }
    }
    var lastSyncedSmbSignature by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(enabledSmbConfigSignature, tailscaleUiState.state) {
        if (lastSyncedSmbSignature != enabledSmbConfigSignature) {
            lastSyncedSmbSignature = enabledSmbConfigSignature
            withContext(Dispatchers.Default) {
                runCatching { smbProvider.syncAllEnabledConnectionsToSaved(autoIndexMissing = false) }
                    .onFailure { err ->
                        if (err is CancellationException) throw err
                        AppDiagnostics.recordError("LibraryScreen", "SMB Saved sync failed: ${err.message}", err)
                    }
            }
        }
        if (sourceMode == LibraryViewMode.Servers && tailscaleUiState.state == TailscaleConnectionState.CONNECTED) {
            serverShelvesRequest++
        }
    }

    LaunchedEffect(sourceMode, serversUiState.revision, serverShelvesRequest) {
        if (sourceMode == LibraryViewMode.Servers) serverShelves = loadServerShelves()
    }

    ScreenActivityEffect(sourceMode, cloudSettings.cloudLibraryEnabled, cloudSettings.providerApiKeys) { screenActive ->
        if (screenActive && sourceMode == LibraryViewMode.Cloud) {
            CloudLibraryRepository.ensureLoaded()
            selectedCloudItemKey = null
        }
    }

    val disintegration = remember { LibraryDisintegrationHolder() }
    val librarySectionsDisplay = if (
        sourceMode == LibraryViewMode.Saved &&
        displaySettings.layoutMode == LibraryLayoutMode.HORIZONTAL &&
        uiState.isLoaded &&
        sortedSections.isNotEmpty()
    ) {
        disintegration.sync(
            sourceMode = uiState.sourceMode,
            sections = sortedSections,
            previewLimit = LIBRARY_SECTION_PREVIEW_LIMIT,
            request = disintegrationRequest,
        )
    } else {
        disintegration.reset()
        emptyList()
    }

    val screenActive = LocalScreenActive.current
    val isNavigationActive by ControllerManager.isNavigationActive.collectAsState()
    val loadedServerShelves = displayedServerShelves.orEmpty()
    val hasServerContent = loadedServerShelves.any { !it.section?.items.isNullOrEmpty() } || browseOnlyFolders.isNotEmpty()
    var lastSeededServerKey by remember { mutableStateOf<String?>(null) }
    val serverReadyKey = if (sourceMode == LibraryViewMode.Servers && hasServerContent) {
        "servers:$serverShelvesRequest:${loadedServerShelves.size}:${browseOnlyFolders.size}"
    } else {
        null
    }
    LaunchedEffect(serverReadyKey, screenActive, isNavigationActive) {
        if (!screenActive || !isNavigationActive || serverReadyKey == null) return@LaunchedEffect
        if (lastSeededServerKey == serverReadyKey) return@LaunchedEffect
        if (TopBarFocus.hasFocus || ComposePopupFocus.active != null || FocusPresence.hasAnyFocus) return@LaunchedEffect
        repeat(6) {
            withFrameNanos { }
            if (TopBarFocus.hasFocus || ComposePopupFocus.active != null) return@LaunchedEffect
            if (ContentEntry.request()) {
                lastSeededServerKey = serverReadyKey
                return@LaunchedEffect
            }
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val posterCardStyle = rememberPosterCardStyleUiState()
        val gridColumns = remember(maxWidth, maxHeight, posterCardStyle.widthDp, isDesktop) {
            if (isDesktop) {
                posterGridColumnCountForViewport(maxWidth, maxHeight, posterCardStyle.widthDp)
            } else {
                posterGridColumnCountForWidth(maxWidth)
            }
        }

        NuvioScreen(
            modifier = Modifier.fillMaxSize(),
            horizontalPadding = 0.dp,
            topPadding = 0.dp,
            listState = listState,
        ) {
            stickyHeader {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .nuvioHorizontalScrollBleed(LocalVerticalBarPadding.current),
                ) {
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .background(MaterialTheme.colorScheme.background)
                            .nuvioConsumePointerEvents(),
                    )
                    androidx.compose.foundation.layout.Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(LocalVerticalBarPadding.current),
                    ) {
                        NuvioScreenHeader(
                            title = if (sourceMode != LibraryViewMode.Saved) {
                                stringResource(Res.string.library_title)
                            } else {
                                when (uiState.sourceMode) {
                                    LibrarySourceMode.LOCAL -> stringResource(Res.string.library_title)
                                    LibrarySourceMode.TRAKT -> stringResource(Res.string.library_trakt_title)
                                    LibrarySourceMode.SIMKL -> stringResource(Res.string.library_simkl_title)
                                    LibrarySourceMode.MDBLIST -> stringResource(Res.string.library_mdblist_title)
                                }
                            },
                            modifier = Modifier.padding(horizontal = 16.dp),
                            topPadding = topChromePadding,
                            actions = {
                                if (sourceMode == LibraryViewMode.Saved) {
                                    LibraryListManagementButton()
                                }
                                if (sourceMode == LibraryViewMode.Saved || sourceMode == LibraryViewMode.Favorites) {
                                    val targetLayout = if (displaySettings.layoutMode == LibraryLayoutMode.HORIZONTAL) {
                                        LibraryLayoutMode.VERTICAL
                                    } else {
                                        LibraryLayoutMode.HORIZONTAL
                                    }
                                    val layoutActionLabel = if (targetLayout == LibraryLayoutMode.VERTICAL) {
                                        stringResource(Res.string.library_layout_show_vertical)
                                    } else {
                                        stringResource(Res.string.library_layout_show_horizontal)
                                    }
                                    IconButton(
                                        modifier = Modifier
                                            .nuvioFocusBorder(CircleShape, borderWidth = 2.dp)
                                            .controllerFocusable(
                                                id = "library_header_layout_toggle",
                                                zone = ControllerFocusZone.Content,
                                                groupKey = "library_header_actions",
                                                cornerRadius = 20.dp,
                                                selectLabel = layoutActionLabel,
                                                onSelect = { LibraryDisplaySettingsRepository.setLayoutMode(targetLayout) },
                                            ),
                                        onClick = {
                                            LibraryDisplaySettingsRepository.setLayoutMode(targetLayout)
                                        },
                                    ) {
                                        Crossfade(
                                            targetState = targetLayout,
                                            animationSpec = tween(durationMillis = 140),
                                            label = "libraryLayoutAction",
                                        ) { animatedTargetLayout ->
                                            Icon(
                                                imageVector = if (animatedTargetLayout == LibraryLayoutMode.VERTICAL) {
                                                    Icons.Rounded.GridView
                                                } else {
                                                    Icons.Rounded.ViewAgenda
                                                },
                                                contentDescription = if (animatedTargetLayout == LibraryLayoutMode.VERTICAL) {
                                                    stringResource(Res.string.library_layout_show_vertical)
                                                } else {
                                                    stringResource(Res.string.library_layout_show_horizontal)
                                                },
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                                if (onDownloadsClick != null) {
                                    LibraryDownloadsButton(onClick = onDownloadsClick)
                                }
                            },
                        )
                        val activeSortOptions = when (sourceMode) {
                            LibraryViewMode.Saved -> availableLibrarySortOptions(uiState.sourceMode)
                            LibraryViewMode.Favorites -> availableLibrarySortOptions(LibrarySourceMode.LOCAL)
                            LibraryViewMode.Servers -> ServerLibrarySortOptions
                            LibraryViewMode.Cloud -> CloudLibrarySortOptions
                        }
                        val activeSortOption = when (sourceMode) {
                            LibraryViewMode.Saved -> visibleSortOption
                            LibraryViewMode.Favorites -> effectiveFavoritesSort
                            LibraryViewMode.Servers -> effectiveServerSortOption(displaySettings.sortOption)
                            LibraryViewMode.Cloud -> effectiveCloudSort
                        }
                        LibrarySourceToolbar(
                            selectedMode = sourceMode,
                            showServers = hasServers,
                            showQuickBrowseChip = browseOnlyFolders.isNotEmpty() && onBrowseSmbFolder != null,
                            onModeSelected = { mode ->
                                if (sourceModeName != mode.name) {
                                    sourceModeName = mode.name
                                    com.nuvio.app.controller.ControllerFocusEngine.clearContentGroupFocusMemory()
                                    coroutineScope.launch { listState.scrollToItem(0) }
                                }
                            },
                            onQuickBrowseClick = {
                                if (browseOnlyFolders.size == 1 && onBrowseSmbFolder != null) {
                                    val single = browseOnlyFolders.first()
                                    onBrowseSmbFolder(single.connection.id, single.library.id, single.library.name)
                                } else {
                                    sourceModeName = LibraryViewMode.Servers.name
                                    com.nuvio.app.controller.ControllerFocusEngine.clearContentGroupFocusMemory()
                                    coroutineScope.launch { listState.scrollToItem(0) }
                                }
                            },
                            isUpdatingAll = isUpdatingAll,
                            isCleaningLibrary = isCleaningLibrary,
                            onUpdateAllClick = {
                                if (isUpdatingAll || isCleaningLibrary) return@LibrarySourceToolbar
                                isUpdatingAll = true
                                coroutineScope.launch {
                                    try {
                                        val result = withContext(Dispatchers.Default) {
                                            updateAllLibrarySources()
                                        }
                                        // Refresh Tailnet peers AFTER SMB/Saved updates finish so peer probing
                                        // doesn't contend with SMB indexing or recomposition on 2 GB RAM devices.
                                        TailnetPlatformService.refreshPeers()
                                        serverShelvesRequest++
                                        val msg = if (result.failedSources > 0) {
                                            getString(Res.string.library_update_all_partial, result.failedSources)
                                        } else {
                                            getString(Res.string.library_update_all_done)
                                        }
                                        NuvioToastController.show(msg)
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (err: Throwable) {
                                        AppDiagnostics.recordError(
                                            "LibraryScreen",
                                            "Update all library sources failed: ${err.message}",
                                            err,
                                        )
                                        val detail = AppDiagnostics.userMessageFor(err, "Unknown error")
                                        NuvioToastController.show(
                                            getString(Res.string.library_update_failed, detail),
                                            durationMillis = 4500L,
                                        )
                                    } finally {
                                        isUpdatingAll = false
                                    }
                                }
                            },
                            onCleanClick = {
                                if (!isUpdatingAll && !isCleaningLibrary) {
                                    showCleanConfirm = true
                                }
                            },
                            sortOptions = activeSortOptions,
                            selectedSortOption = activeSortOption,
                            isServerOrCloudSort = sourceMode != LibraryViewMode.Saved && sourceMode != LibraryViewMode.Favorites,
                            onSortSelected = LibraryDisplaySettingsRepository::setSortOption,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                        LibrarySmbProgressBanner(
                            isUpdatingAll = isUpdatingAll,
                            smbProvider = smbProvider,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                        if (sourceMode == LibraryViewMode.Saved && unifiedSummaryStats.totalTitles > 0) {
                            Spacer(modifier = Modifier.height(6.dp))
                            LibraryUnifiedStatsStrip(
                                stats = unifiedSummaryStats,
                                modifier = Modifier.padding(horizontal = 16.dp),
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                    }
                }
            }

            if (sourceMode == LibraryViewMode.Favorites) {
                favoritesLibraryContent(
                    allFavorites = favoritesUiState.items,
                    filteredFavorites = filteredFavoriteItems,
                    selectedFilter = favoritesFilter,
                    layoutMode = displaySettings.layoutMode,
                    columns = gridColumns,
                    watchedKeys = watchedUiState.watchedKeys,
                    fullyWatchedSeriesKeys = fullyWatchedSeriesKeys,
                    posterPattern = effectivePosterPattern,
                    onFilterSelected = { filter -> favoritesFilterName = filter.name },
                    onFavoriteClick = { fav ->
                        val libItem = fav.toLibraryItem()
                        when {
                            onPosterClick != null -> onPosterClick(libItem)
                            onPreviewClick != null -> onPreviewClick(fav.toMetaPreview())
                        }
                    },
                    onFavoriteLongClick = { fav ->
                        val preview = fav.toMetaPreview()
                        when {
                            onPreviewLongClick != null -> onPreviewLongClick(preview)
                            onPosterLongClick != null -> onPosterLongClick(
                                fav.toLibraryItem(),
                                LibrarySection(
                                    type = fav.canonicalType,
                                    displayTitle = fav.canonicalType.toLibraryDisplayTitle(),
                                    items = emptyList(),
                                ),
                            )
                        }
                    },
                )
            } else if (sourceMode == LibraryViewMode.Cloud) {
                cloudLibraryContent(
                    uiState = cloudUiState,
                    selectedProviderId = selectedProviderId,
                    selectedType = selectedType,
                    selectedCloudItemKey = selectedCloudItemKey,
                    searchQuery = cloudSearchQuery,
                    sortOption = effectiveCloudSort,
                    onSearchQueryChange = {
                        cloudSearchQuery = it
                        selectedCloudItemKey = null
                    },
                    onProviderSelected = {
                        selectedProviderId = it
                        selectedTypeName = null
                        selectedCloudItemKey = null
                    },
                    onTypeSelected = {
                        selectedTypeName = it?.name
                        selectedCloudItemKey = null
                    },
                    onItemSelected = { item ->
                        val playableFiles = item.playableFiles
                        when {
                            playableFiles.size == 1 -> onCloudFilePlay?.invoke(item, playableFiles.first())
                            playableFiles.size > 1 -> selectedCloudItemKey = item.stableKey
                        }
                    },
                    onFileSelected = { item, file -> onCloudFilePlay?.invoke(item, file) },
                    onBackToItems = { selectedCloudItemKey = null },
                    onRefresh = { CloudLibraryRepository.refresh() },
                    onConnectCloudClick = onConnectCloudClick,
                )
            } else if (sourceMode == LibraryViewMode.Servers) {
                serverLibraryContent(
                    shelves = displayedServerShelves,
                    browseOnlyFolders = browseOnlyFolders,
                    watchedKeys = watchedUiState.watchedKeys,
                    fullyWatchedSeriesKeys = fullyWatchedSeriesKeys,
                    onCatalogClick = onCatalogClick,
                    onPosterClick = onPreviewClick,
                    onPosterLongClick = onPreviewLongClick,
                    onBrowseSmbFolder = onBrowseSmbFolder,
                    onRetry = {
                        TailnetPlatformService.refreshPeers()
                        serverShelvesRequest++
                    },
                )
            } else {
                when {
                    !uiState.isLoaded || (uiState.isLoading && uiState.sections.isEmpty()) -> {
                        if (displaySettings.layoutMode == LibraryLayoutMode.VERTICAL) {
                            libraryVerticalSkeletonItems(gridColumns)
                        } else {
                            items(3) {
                                HomeSkeletonRow(
                                    horizontalPadding = 16.dp,
                                )
                            }
                        }
                    }

                    !uiState.errorMessage.isNullOrBlank() && uiState.sections.isEmpty() -> {
                        item {
                            if (networkStatusUiState.isOfflineLike) {
                                NuvioNetworkOfflineCard(
                                    condition = networkStatusUiState.condition,
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    onRetry = retryLibraryLoad,
                                )
                            } else {
                                HomeEmptyStateCard(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    title = when (uiState.sourceMode) {
                                        LibrarySourceMode.LOCAL -> stringResource(Res.string.library_load_failed)
                                        LibrarySourceMode.TRAKT -> stringResource(Res.string.library_trakt_load_failed)
                                        LibrarySourceMode.SIMKL -> stringResource(Res.string.library_simkl_load_failed)
                                        LibrarySourceMode.MDBLIST -> stringResource(Res.string.library_mdblist_load_failed)
                                    },
                                    message = uiState.errorMessage.orEmpty(),
                                    actionLabel = stringResource(Res.string.action_retry),
                                    onActionClick = retryLibraryLoad,
                                )
                            }
                        }
                    }

                    uiState.sections.isEmpty() -> {
                        val firstSmbFailure = serversUiState.connections
                            .firstOrNull { it.enabled && it.id in smbIndexFailures }
                            ?.let { it to smbIndexFailures[it.id] }
                        when {
                            isSmbIndexing && uiState.sourceMode == LibrarySourceMode.LOCAL -> {
                                if (displaySettings.layoutMode == LibraryLayoutMode.VERTICAL) {
                                    libraryVerticalSkeletonItems(gridColumns)
                                } else {
                                    items(3) { HomeSkeletonRow(horizontalPadding = 16.dp) }
                                }
                            }
                            firstSmbFailure != null && uiState.sourceMode == LibrarySourceMode.LOCAL -> {
                                val (failedConn, failure) = firstSmbFailure
                                item {
                                    HomeEmptyStateCard(
                                        modifier = Modifier.padding(horizontal = 16.dp),
                                        title = stringResource(Res.string.library_server_load_failed, failedConn.name),
                                        message = failure?.let { stringResource(it.message()) }.orEmpty(),
                                        actionLabel = stringResource(Res.string.action_retry),
                                        onActionClick = {
                                            if (!isUpdatingAll && !isCleaningLibrary) {
                                                isUpdatingAll = true
                                                coroutineScope.launch {
                                                    try {
                                                        withContext(Dispatchers.Default) {
                                                            updateAllLibrarySources()
                                                        }
                                                        serverShelvesRequest++
                                                    } catch (cancelled: CancellationException) {
                                                        throw cancelled
                                                    } catch (err: Throwable) {
                                                        AppDiagnostics.recordError(
                                                            "LibraryScreen",
                                                            "Library retry failed: ${err.message}",
                                                            err,
                                                        )
                                                        val detail = AppDiagnostics.userMessageFor(err, "Unknown error")
                                                        NuvioToastController.show(
                                                            getString(Res.string.library_update_failed, detail),
                                                            durationMillis = 4500L,
                                                        )
                                                    } finally {
                                                        isUpdatingAll = false
                                                    }
                                                }
                                            }
                                        },
                                    )
                                }
                            }
                            else -> item {
                                HomeEmptyStateCard(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    title = when (uiState.sourceMode) {
                                        LibrarySourceMode.LOCAL -> stringResource(Res.string.library_empty_title)
                                        LibrarySourceMode.TRAKT -> stringResource(Res.string.library_trakt_empty_title)
                                        LibrarySourceMode.SIMKL -> stringResource(Res.string.library_simkl_empty_title)
                                        LibrarySourceMode.MDBLIST -> stringResource(Res.string.library_mdblist_empty_title)
                                    },
                                    message = when (uiState.sourceMode) {
                                        LibrarySourceMode.LOCAL -> stringResource(Res.string.library_empty_message)
                                        LibrarySourceMode.TRAKT -> stringResource(Res.string.library_trakt_empty_message)
                                        LibrarySourceMode.SIMKL -> stringResource(Res.string.library_simkl_empty_message)
                                        LibrarySourceMode.MDBLIST -> stringResource(Res.string.library_mdblist_empty_message)
                                    },
                                )
                            }
                        }
                    }

                    else -> {
                        if (displaySettings.layoutMode == LibraryLayoutMode.VERTICAL) {
                            item(
                                key = "library-saved-controls:${uiState.sourceMode}:" +
                                    "${displaySettings.layoutMode}:$effectiveSortOption",
                            ) {
                                LibrarySavedControls(
                                    layoutMode = displaySettings.layoutMode,
                                    sourceMode = uiState.sourceMode,
                                    sortOption = effectiveSortOption,
                                    verticalProjection = verticalProjection,
                                    watchedFilter = libraryWatchedFilter,
                                    onSectionSelected = LibraryDisplaySettingsRepository::setSelectedSection,
                                    onTypeSelected = LibraryDisplaySettingsRepository::setSelectedType,
                                    onGenreSelected = { genre -> libraryGenre = genre },
                                    onYearSelected = { year -> libraryYear = year },
                                    onWatchedFilterSelected = { filter -> libraryWatchedFilterName = filter.name },
                                    onSortSelected = LibraryDisplaySettingsRepository::setSortOption,
                                    modifier = libraryContentTransitionModifier()
                                        .padding(horizontal = 16.dp),
                                )
                            }
                        }
                        when (displaySettings.layoutMode) {
                            LibraryLayoutMode.HORIZONTAL -> librarySections(
                                displaySections = librarySectionsDisplay,
                                watchedKeys = watchedUiState.watchedKeys,
                                fullyWatchedSeriesKeys = fullyWatchedSeriesKeys,
                                sortOption = effectiveSortOption,
                                posterPattern = effectivePosterPattern,
                                onPosterClick = onPosterClick,
                                onSectionViewAllClick = onSectionViewAllClick,
                                onPosterLongClick = onPosterLongClick,
                                onDisintegrated = disintegration::onExited,
                            )
                            LibraryLayoutMode.VERTICAL -> libraryVerticalContent(
                                projection = verticalProjection,
                                columns = gridColumns,
                                watchedKeys = watchedUiState.watchedKeys,
                                fullyWatchedSeriesKeys = fullyWatchedSeriesKeys,
                                posterPattern = effectivePosterPattern,
                                onPosterClick = onPosterClick,
                                onPosterLongClick = onPosterLongClick,
                            )
                        }
                    }
                }
            }
        }
    }

    NuvioStatusModal(
        title = stringResource(Res.string.library_clean_confirm_title),
        message = stringResource(Res.string.library_clean_confirm_message),
        isVisible = showCleanConfirm,
        isBusy = isCleaningLibrary,
        destructive = false,
        confirmText = stringResource(Res.string.library_clean_confirm_action),
        dismissText = stringResource(Res.string.action_cancel),
        onConfirm = {
            if (isCleaningLibrary) return@NuvioStatusModal
            isCleaningLibrary = true
            coroutineScope.launch {
                try {
                    val result = withContext(Dispatchers.Default) {
                        cleanLibrary()
                    }
                    serverShelvesRequest++
                    showCleanConfirm = false
                    val msg = if (result.removedItems > 0) {
                        getString(Res.string.library_clean_done, result.removedItems)
                    } else {
                        getString(Res.string.library_clean_empty)
                    }
                    NuvioToastController.show(msg)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (err: Throwable) {
                    AppDiagnostics.recordError(
                        "LibraryScreen",
                        "Clean library failed: ${err.message}",
                        err,
                    )
                    showCleanConfirm = false
                    val detail = AppDiagnostics.userMessageFor(err, "Unknown error")
                    NuvioToastController.show(
                        getString(Res.string.library_clean_failed, detail),
                        durationMillis = 5000L,
                    )
                } finally {
                    isCleaningLibrary = false
                }
            }
        },
        onDismiss = {
            if (!isCleaningLibrary) {
                showCleanConfirm = false
            }
        },
    )
}

private fun LazyListScope.cloudLibraryContent(
    uiState: CloudLibraryUiState,
    selectedProviderId: String?,
    selectedType: CloudLibraryItemType?,
    selectedCloudItemKey: String?,
    searchQuery: String,
    sortOption: LibrarySortOption,
    onSearchQueryChange: (String) -> Unit,
    onProviderSelected: (String?) -> Unit,
    onTypeSelected: (CloudLibraryItemType?) -> Unit,
    onItemSelected: (CloudLibraryItem) -> Unit,
    onFileSelected: (CloudLibraryItem, CloudLibraryFile) -> Unit,
    onBackToItems: () -> Unit,
    onRefresh: () -> Unit,
    onConnectCloudClick: (() -> Unit)?,
) {
    when {
        !uiState.isLoaded -> {
            cloudLibrarySkeletonItems()
        }

        !uiState.isEnabled -> {
            item {
                HomeEmptyStateCard(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    title = stringResource(Res.string.cloud_library_disabled_title),
                    message = stringResource(Res.string.cloud_library_disabled_message),
                    actionLabel = stringResource(Res.string.cloud_library_disabled_action),
                    onActionClick = onConnectCloudClick,
                )
            }
        }

        !uiState.hasConnectedProvider -> {
            item {
                HomeEmptyStateCard(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    title = stringResource(Res.string.cloud_library_connect_title),
                    message = stringResource(Res.string.cloud_library_connect_message),
                    actionLabel = stringResource(Res.string.cloud_library_connect_action),
                    onActionClick = onConnectCloudClick,
                )
            }
        }

        else -> {
            val providerItems = uiState.items
                .filter { item -> selectedProviderId == null || item.providerId == selectedProviderId }
            val availableTypes = providerItems
                .map { item -> item.type }
                .distinct()
                .sortedBy { type -> type.ordinal }
            val effectiveSelectedType = selectedType?.takeIf { type -> type in availableTypes }
            val typeFilteredItems = providerItems
                .filter { item -> effectiveSelectedType == null || item.type == effectiveSelectedType }
            // Local filter over the already-loaded library. Matches the item name or any of its
            // file names, since the useful identifier is often in the filename, not the title.
            val trimmedQuery = searchQuery.trim()
            val hasActiveFilter = selectedProviderId != null || effectiveSelectedType != null || trimmedQuery.isNotEmpty()
            val filteredItems = if (trimmedQuery.isEmpty()) {
                typeFilteredItems
            } else {
                typeFilteredItems.filter { item ->
                    item.name.contains(trimmedQuery, ignoreCase = true) ||
                        item.files.any { file -> file.name.contains(trimmedQuery, ignoreCase = true) }
                }
            }
            val displayedItems = sortCloudLibraryItems(filteredItems, sortOption)
            val selectedItem = displayedItems.firstOrNull { it.stableKey == selectedCloudItemKey }

            if (selectedItem != null) {
                item {
                    CloudLibraryFilePicker(
                        item = selectedItem,
                        onBack = onBackToItems,
                        onFileSelected = { file -> onFileSelected(selectedItem, file) },
                    )
                }
            } else {
                item {
                    CloudLibraryToolbar(
                        uiState = uiState,
                        selectedProviderId = selectedProviderId,
                        selectedType = effectiveSelectedType,
                        availableTypes = availableTypes,
                        onProviderSelected = onProviderSelected,
                        onTypeSelected = onTypeSelected,
                        onRefresh = onRefresh,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }

                item(key = "cloud-library-search") {
                    CloudLibrarySearchField(
                        query = searchQuery,
                        onQueryChange = onSearchQueryChange,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }

                val visibleProviderStates = uiState.providers.filter { providerState ->
                    selectedProviderId == null || providerState.providerId == selectedProviderId
                }
                val failedProviderStates = visibleProviderStates.filter { providerState ->
                    !providerState.errorMessage.isNullOrBlank() && providerState.items.isEmpty()
                }
                failedProviderStates.forEach { providerState ->
                    item(key = "cloud-error-${providerState.providerId}") {
                        HomeEmptyStateCard(
                            modifier = Modifier.padding(horizontal = 16.dp),
                            title = stringResource(Res.string.cloud_library_load_failed, providerState.providerName),
                            message = providerState.errorMessage.orEmpty(),
                            actionLabel = stringResource(Res.string.action_retry),
                            onActionClick = onRefresh,
                        )
                    }
                }

                if (uiState.isRefreshing && displayedItems.isEmpty()) {
                    cloudLibrarySkeletonItems()
                } else if (displayedItems.isEmpty() && failedProviderStates.isEmpty()) {
                    item {
                        HomeEmptyStateCard(
                            modifier = Modifier.padding(horizontal = 16.dp),
                            title = stringResource(
                                if (hasActiveFilter) {
                                    Res.string.cloud_library_no_matches_title
                                } else {
                                    Res.string.cloud_library_empty_title
                                },
                            ),
                            message = stringResource(
                                if (hasActiveFilter) {
                                    Res.string.cloud_library_no_matches_message
                                } else {
                                    Res.string.cloud_library_empty_message
                                },
                            ),
                            actionLabel = if (hasActiveFilter) null else stringResource(Res.string.action_retry),
                            onActionClick = if (hasActiveFilter) null else onRefresh,
                        )
                    }
                } else {
                    items(
                        items = displayedItems,
                        key = { item -> item.stableKey },
                    ) { item ->
                        CloudLibraryRow(
                            item = item,
                            onClick = { onItemSelected(item) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CloudLibrarySearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier
            .fillMaxWidth()
            .focusRequester(focusRequester)
            .nuvioFocusBorder(RoundedCornerShape(12.dp), borderWidth = 2.dp)
            .controllerFocusable(
                id = "cloud_library_search",
                zone = ControllerFocusZone.Content,
                groupKey = "cloud_library_search",
                isTextInput = true,
                shape = RoundedCornerShape(12.dp),
                cornerRadius = 12.dp,
                selectLabel = stringResource(Res.string.cloud_library_search_label),
                onSelect = {
                    focusRequester.requestFocus()
                    PlatformVirtualKeyboard.show()
                },
            ),
        singleLine = true,
        shape = RoundedCornerShape(12.dp),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(
            onSearch = {
                PlatformVirtualKeyboard.hide()
                focusManager.moveFocus(FocusDirection.Down)
            },
        ),
        placeholder = { Text(stringResource(Res.string.cloud_library_search_label)) },
        leadingIcon = {
            Icon(
                imageVector = Icons.Rounded.Search,
                contentDescription = null,
            )
        },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(
                    onClick = { onQueryChange("") },
                    modifier = Modifier.nuvioFocusBorder(CircleShape, borderWidth = 2.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(Res.string.compose_search_clear),
                    )
                }
            }
        },
    )
}

private fun LazyListScope.cloudLibrarySkeletonItems() {
    item(key = "cloud-library-skeleton-toolbar") {
        CloudLibrarySkeletonToolbar(
            modifier = Modifier.padding(horizontal = 16.dp),
        )
    }
    items(3) {
        CloudLibrarySkeletonRow()
    }
}

@Composable
private fun LibrarySourceToolbar(
    selectedMode: LibraryViewMode,
    showServers: Boolean,
    showQuickBrowseChip: Boolean = false,
    onModeSelected: (LibraryViewMode) -> Unit,
    onQuickBrowseClick: () -> Unit = {},
    isUpdatingAll: Boolean,
    isCleaningLibrary: Boolean,
    onUpdateAllClick: () -> Unit,
    onCleanClick: () -> Unit,
    sortOptions: List<LibrarySortOption>,
    selectedSortOption: LibrarySortOption,
    isServerOrCloudSort: Boolean,
    onSortSelected: (LibrarySortOption) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tabsScrollState = rememberScrollState()
    val actionsScrollState = rememberScrollState()
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val isCompactWidth = maxWidth < 560.dp
        val actionsGroupKey = if (isCompactWidth) "library_toolbar_actions" else "library_toolbar"
        val sortDropdown: @Composable () -> Unit = {
            NuvioDropdownChip(
                title = stringResource(Res.string.library_filter_sort),
                label = librarySortOptionLabel(selectedSortOption, isServerOrCloud = isServerOrCloudSort),
                selectedKey = selectedSortOption.name,
                options = sortOptions.map { option ->
                    NuvioDropdownOption(
                        key = option.name,
                        label = librarySortOptionLabel(option, isServerOrCloud = isServerOrCloudSort),
                    )
                },
                enabled = sortOptions.size > 1,
                onSelected = { option ->
                    LibrarySortOption.entries
                        .firstOrNull { it.name == option.key }
                        ?.let(onSortSelected)
                },
                focusId = "library_toolbar_sort",
                groupKey = actionsGroupKey,
                leadingIcon = Icons.AutoMirrored.Rounded.Sort,
                modifier = Modifier.widthIn(max = 220.dp),
            )
        }
        val modeChips: @Composable () -> Unit = {
            LibraryChip(
                label = stringResource(Res.string.library_source_saved),
                selected = selectedMode == LibraryViewMode.Saved,
                focusId = "library_tab_saved",
                modifier = Modifier.nuvioPrimaryContentEntry(
                    enabled = selectedMode == LibraryViewMode.Saved,
                    priority = 1,
                ),
                onClick = { onModeSelected(LibraryViewMode.Saved) },
            )
            LibraryChip(
                label = stringResource(Res.string.library_source_favorites),
                selected = selectedMode == LibraryViewMode.Favorites,
                focusId = "library_tab_favorites",
                modifier = Modifier.nuvioPrimaryContentEntry(
                    enabled = selectedMode == LibraryViewMode.Favorites,
                    priority = 1,
                ),
                onClick = { onModeSelected(LibraryViewMode.Favorites) },
            )
            LibraryChip(
                label = stringResource(Res.string.library_source_cloud),
                selected = selectedMode == LibraryViewMode.Cloud,
                focusId = "library_tab_cloud",
                modifier = Modifier.nuvioPrimaryContentEntry(
                    enabled = selectedMode == LibraryViewMode.Cloud,
                    priority = 1,
                ),
                onClick = { onModeSelected(LibraryViewMode.Cloud) },
            )
            if (showServers) {
                LibraryChip(
                    label = stringResource(Res.string.library_source_servers),
                    selected = selectedMode == LibraryViewMode.Servers,
                    focusId = "library_tab_servers",
                    modifier = Modifier.nuvioPrimaryContentEntry(
                        enabled = selectedMode == LibraryViewMode.Servers,
                        priority = 1,
                    ),
                    onClick = { onModeSelected(LibraryViewMode.Servers) },
                )
            }
        }
        val actionChips: @Composable () -> Unit = {
            if (showQuickBrowseChip) {
                LibraryActionChip(
                    label = stringResource(Res.string.smb_bookshelf_open_action),
                    icon = Icons.Rounded.FolderOpen,
                    enabled = !isUpdatingAll && !isCleaningLibrary,
                    focusId = "library_action_browse_folders",
                    groupKey = actionsGroupKey,
                    onClick = onQuickBrowseClick,
                )
            }
            LibraryActionChip(
                label = stringResource(
                    if (isUpdatingAll) Res.string.library_action_updating else Res.string.library_action_update_all,
                ),
                icon = Icons.Rounded.Refresh,
                loading = isUpdatingAll,
                enabled = !isUpdatingAll && !isCleaningLibrary,
                focusId = "library_action_update_all",
                groupKey = actionsGroupKey,
                onClick = onUpdateAllClick,
            )
            LibraryActionChip(
                label = stringResource(Res.string.library_action_clean),
                icon = Icons.Rounded.DeleteSweep,
                loading = isCleaningLibrary,
                enabled = !isUpdatingAll && !isCleaningLibrary,
                focusId = "library_action_clean",
                groupKey = actionsGroupKey,
                onClick = onCleanClick,
            )
        }

        if (isCompactWidth) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusProperties { canFocus = false }
                        .horizontalScroll(tabsScrollState),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    modeChips()
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .focusProperties { canFocus = false }
                            .horizontalScroll(actionsScrollState),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        actionChips()
                    }
                    sortDropdown()
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .nuvioDesktopDragScroll(actionsScrollState)
                        .focusProperties { canFocus = false }
                        .horizontalScroll(actionsScrollState),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    modeChips()
                    actionChips()
                }
                sortDropdown()
            }
        }
    }
}

@Composable
private fun LibraryActionChip(
    label: String,
    icon: ImageVector,
    loading: Boolean = false,
    enabled: Boolean = true,
    focusId: String? = null,
    groupKey: String = "library_toolbar",
    onClick: () -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(18.dp)
    Surface(
        modifier = Modifier
            .clip(shape)
            .nuvioFocusBorder(shape, borderWidth = 2.dp)
            .then(
                if (focusId != null) {
                    Modifier.controllerFocusable(
                        id = focusId,
                        zone = ControllerFocusZone.Content,
                        groupKey = groupKey,
                        enabled = enabled,
                        shape = shape,
                        cornerRadius = 18.dp,
                        selectLabel = label,
                        onSelect = onClick,
                    )
                } else {
                    Modifier
                },
            )
            .clickable(enabled = enabled, onClick = onClick),
        shape = shape,
        color = colorScheme.surfaceContainerHigh,
    ) {
        Row(
            modifier = Modifier
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .shimmer(loading),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = if (enabled) colorScheme.onSurface else colorScheme.onSurface.copy(alpha = 0.45f),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = if (enabled) colorScheme.onSurface else colorScheme.onSurface.copy(alpha = 0.45f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun CloudLibraryToolbar(
    uiState: CloudLibraryUiState,
    selectedProviderId: String?,
    selectedType: CloudLibraryItemType?,
    availableTypes: List<CloudLibraryItemType>,
    onProviderSelected: (String?) -> Unit,
    onTypeSelected: (CloudLibraryItemType?) -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val providerOptions = buildList {
        add(NuvioDropdownOption(key = "", label = stringResource(Res.string.cloud_library_provider_all)))
        addAll(
            uiState.providers.map { provider ->
                NuvioDropdownOption(
                    key = provider.providerId,
                    label = provider.providerName,
                )
            },
        )
    }
    val typeOptions = buildList {
        add(NuvioDropdownOption(key = "", label = stringResource(Res.string.cloud_library_type_all)))
        addAll(
            availableTypes.map { type ->
                NuvioDropdownOption(
                    key = type.name,
                    label = cloudLibraryTypeLabel(type),
                )
            },
        )
    }
    val selectedProviderName = uiState.providers
        .firstOrNull { provider -> provider.providerId == selectedProviderId }
        ?.providerName
        ?: stringResource(Res.string.cloud_library_provider_all)
    val selectedTypeLabel = selectedType?.let { type -> cloudLibraryTypeLabel(type) }
        ?: stringResource(Res.string.cloud_library_type_all)

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val filterScrollState = rememberScrollState()
            Row(
                modifier = Modifier
                    .weight(1f)
                    .nuvioDesktopDragScroll(filterScrollState)
                    .focusProperties { canFocus = false }
                    .horizontalScroll(filterScrollState),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NuvioDropdownChip(
                    title = stringResource(Res.string.cloud_library_select_provider),
                    label = selectedProviderName,
                    selectedKey = selectedProviderId.orEmpty(),
                    options = providerOptions,
                    enabled = providerOptions.size > 1,
                    focusId = "cloud_library_provider_filter",
                    groupKey = "cloud_library_filters",
                    onSelected = { option ->
                        onProviderSelected(option.key.ifBlank { null })
                    },
                )
                NuvioDropdownChip(
                    title = stringResource(Res.string.cloud_library_select_type),
                    label = selectedTypeLabel,
                    selectedKey = selectedType?.name.orEmpty(),
                    options = typeOptions,
                    enabled = typeOptions.size > 1,
                    focusId = "cloud_library_type_filter",
                    groupKey = "cloud_library_filters",
                    onSelected = { option ->
                        val type = option.key
                            .takeIf { it.isNotBlank() }
                            ?.let(CloudLibraryItemType::valueOf)
                        onTypeSelected(type)
                    },
                )
            }
            LibraryActionChip(
                label = stringResource(Res.string.cloud_library_refresh),
                icon = Icons.Rounded.Refresh,
                focusId = "cloud_library_refresh",
                groupKey = "cloud_library_filters",
                onClick = onRefresh,
            )
        }
    }
}

@Composable
private fun LibraryChip(
    label: String,
    selected: Boolean,
    loading: Boolean = false,
    error: Boolean = false,
    focusId: String? = null,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(18.dp)
    Surface(
        modifier = modifier
            .clip(shape)
            .nuvioFocusBorder(shape, borderWidth = 2.dp)
            .then(
                if (focusId != null) {
                    Modifier.controllerFocusable(
                        id = focusId,
                        zone = ControllerFocusZone.Content,
                        groupKey = "library_toolbar",
                        shape = shape,
                        cornerRadius = 18.dp,
                        selectLabel = label,
                        onSelect = onClick,
                    )
                } else {
                    Modifier
                },
            )
            .clickable(onClick = onClick),
        shape = shape,
        color = if (selected) colorScheme.primary else colorScheme.surfaceContainerHigh,
        border = if (!selected) BorderStroke(1.dp, colorScheme.outline) else null,
    ) {
        Text(
            text = label,
            modifier = Modifier
                .padding(horizontal = 14.dp, vertical = 8.dp)
                .shimmer(loading),
            style = MaterialTheme.typography.labelMedium,
            color = when {
                error -> colorScheme.error
                selected -> colorScheme.onPrimary
                else -> colorScheme.onSurface
            },
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CloudLibraryRow(
    item: CloudLibraryItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val playableCount = item.playableFiles.size
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .nuvioFocusBorder(MaterialTheme.shapes.medium)
            .controllerFocusable(
                id = "cloud_library_${item.stableKey}",
                zone = ControllerFocusZone.Content,
                groupKey = "cloud_library_row_${item.stableKey}",
                enabled = playableCount > 0,
                shape = MaterialTheme.shapes.medium,
                selectLabel = item.name,
                onSelect = onClick,
            )
            .clickable(enabled = playableCount > 0, onClick = onClick),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = item.name,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = cloudLibrarySubtitle(item),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = cloudLibraryStatusLine(item),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (playableCount > 0) {
                    IconButton(
                        onClick = onClick,
                        modifier = Modifier.nuvioFocusBorder(CircleShape, borderWidth = 2.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = stringResource(Res.string.action_play),
                        )
                    }
                }
            }
            item.progressFraction?.takeIf { it in 0f..0.999f }?.let { progress ->
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun CloudLibraryFilePicker(
    item: CloudLibraryItem,
    onBack: () -> Unit,
    onFileSelected: (CloudLibraryFile) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier
                        .nuvioFocusBorder(CircleShape, borderWidth = 2.dp)
                        .controllerFocusable(
                            id = "cloud_picker_back",
                            zone = ControllerFocusZone.Content,
                            groupKey = "cloud_picker_header",
                            shape = CircleShape,
                            selectLabel = stringResource(Res.string.action_back),
                            onSelect = onBack,
                        ),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(Res.string.action_back),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.name,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = stringResource(Res.string.cloud_library_file_picker_title),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            val files = item.playableFiles
            if (files.isEmpty()) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(Res.string.cloud_library_no_files_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(Res.string.cloud_library_no_files_message),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                files.forEach { file ->
                    CloudLibraryFileRow(
                        file = file,
                        onClick = { onFileSelected(file) },
                    )
                }
            }
        }
    }
}

@Composable
private fun CloudLibraryFileRow(
    file: CloudLibraryFile,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .nuvioFocusBorder(RoundedCornerShape(8.dp), borderWidth = 2.dp)
            .controllerFocusable(
                id = "cloud_file_${file.stableKey}",
                zone = ControllerFocusZone.Content,
                groupKey = "cloud_file_${file.stableKey}",
                shape = RoundedCornerShape(8.dp),
                cornerRadius = 8.dp,
                selectLabel = file.name,
                onSelect = onClick,
            )
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.58f),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    modifier = Modifier
                        .padding(top = 2.dp)
                        .size(18.dp),
                    imageVector = Icons.AutoMirrored.Filled.InsertDriveFile,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    modifier = Modifier.weight(1f),
                    text = file.name,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = file.sizeBytes?.let { size -> formatCloudBytes(size) }.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    imageVector = Icons.Rounded.PlayArrow,
                    contentDescription = stringResource(Res.string.cloud_library_play_file),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun cloudLibrarySubtitle(item: CloudLibraryItem): String {
    val fileLine = when (val playableCount = item.playableFiles.size) {
        0 -> stringResource(Res.string.cloud_library_no_playable_files)
        1 -> item.playableFiles.first().name
        else -> stringResource(Res.string.cloud_library_playable_file_count, playableCount)
    }
    return listOf(item.providerName, cloudLibraryTypeLabel(item.type), fileLine).joinToString(" • ")
}

@Composable
private fun cloudLibraryStatusLine(item: CloudLibraryItem): String {
    val fallback = if (item.playableFiles.isEmpty()) {
        stringResource(Res.string.cloud_library_no_playable_files)
    } else {
        stringResource(Res.string.cloud_library_status_ready)
    }
    return listOfNotNull(
        item.status?.toDisplayStatus(),
        item.sizeBytes?.let(::formatCloudBytes),
        item.progressFraction?.let { "${(it * 100f).toInt()}%" },
    ).joinToString(" • ").ifBlank { fallback }
}

@Composable
private fun cloudLibraryTypeLabel(type: CloudLibraryItemType): String =
    when (type) {
        CloudLibraryItemType.Torrent -> stringResource(Res.string.cloud_library_type_torrents)
        CloudLibraryItemType.Usenet -> stringResource(Res.string.cloud_library_type_usenet)
        CloudLibraryItemType.WebDownload -> stringResource(Res.string.cloud_library_type_web)
        CloudLibraryItemType.File -> stringResource(Res.string.cloud_library_type_files)
    }

private fun formatCloudBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 ${localizedByteUnit("B")}"
    val kib = 1024.0
    val mib = kib * 1024.0
    val gib = mib * 1024.0
    val value = bytes.toDouble()
    return when {
        value >= gib -> "${((value / gib) * 10.0).toInt() / 10.0} ${localizedByteUnit("GB")}"
        value >= mib -> "${((value / mib) * 10.0).toInt() / 10.0} ${localizedByteUnit("MB")}"
        value >= kib -> "${((value / kib) * 10.0).toInt() / 10.0} ${localizedByteUnit("KB")}"
        else -> "$bytes ${localizedByteUnit("B")}"
    }
}

private fun String.toDisplayStatus(): String =
    replace('_', ' ')
        .lowercase()
        .replaceFirstChar { it.titlecase() }

@Composable
private fun CloudLibrarySkeletonToolbar(
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SkeletonBlock(width = 112.dp, height = 36.dp, cornerRadius = 12.dp)
            SkeletonBlock(width = 92.dp, height = 36.dp, cornerRadius = 12.dp)
        }
    }
}

@Composable
private fun CloudLibrarySkeletonRow(
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    SkeletonBlock(
                        modifier = Modifier.fillMaxWidth(0.74f),
                        height = 18.dp,
                        cornerRadius = 6.dp,
                    )
                    SkeletonBlock(
                        modifier = Modifier.fillMaxWidth(0.9f),
                        height = 14.dp,
                        cornerRadius = 6.dp,
                    )
                    SkeletonBlock(
                        modifier = Modifier.fillMaxWidth(0.52f),
                        height = 12.dp,
                        cornerRadius = 6.dp,
                    )
                }
                SkeletonBlock(width = 48.dp, height = 48.dp, cornerRadius = 24.dp)
            }
        }
    }
}

private enum class LibraryViewMode {
    Saved,
    Favorites,
    Cloud,
    Servers,
}

private enum class FavoritesTypeFilter {
    ALL,
    MOVIES,
    SERIES,
}

private fun LazyListScope.favoritesLibraryContent(
    allFavorites: List<FavoriteItem>,
    filteredFavorites: List<FavoriteItem>,
    selectedFilter: FavoritesTypeFilter,
    layoutMode: LibraryLayoutMode,
    columns: Int,
    watchedKeys: Set<String>,
    fullyWatchedSeriesKeys: Set<String>,
    posterPattern: String,
    onFilterSelected: (FavoritesTypeFilter) -> Unit,
    onFavoriteClick: (FavoriteItem) -> Unit,
    onFavoriteLongClick: (FavoriteItem) -> Unit,
) {
    if (allFavorites.isEmpty()) {
        item(key = "favorites-empty") {
            HomeEmptyStateCard(
                modifier = Modifier.padding(horizontal = 16.dp),
                title = stringResource(Res.string.library_favorites_empty_title),
                message = stringResource(Res.string.library_favorites_empty_message),
            )
        }
        return
    }

    val movieCount = allFavorites.count { it.canonicalType == "movie" }
    val seriesCount = allFavorites.count { it.canonicalType == "series" }
    item(key = "favorites-filter-bar") {
        val scrollState = rememberScrollState()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .nuvioDesktopDragScroll(scrollState)
                .focusProperties { canFocus = false }
                .horizontalScroll(scrollState),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LibraryChip(
                label = "${stringResource(Res.string.library_favorites_filter_all)} (${allFavorites.size})",
                selected = selectedFilter == FavoritesTypeFilter.ALL,
                focusId = "library_favorites_filter_all",
                onClick = { onFilterSelected(FavoritesTypeFilter.ALL) },
            )
            LibraryChip(
                label = "${stringResource(Res.string.library_favorites_filter_movies)} ($movieCount)",
                selected = selectedFilter == FavoritesTypeFilter.MOVIES,
                focusId = "library_favorites_filter_movies",
                onClick = { onFilterSelected(FavoritesTypeFilter.MOVIES) },
            )
            LibraryChip(
                label = "${stringResource(Res.string.library_favorites_filter_series)} ($seriesCount)",
                selected = selectedFilter == FavoritesTypeFilter.SERIES,
                focusId = "library_favorites_filter_series",
                onClick = { onFilterSelected(FavoritesTypeFilter.SERIES) },
            )
        }
    }

    if (filteredFavorites.isEmpty()) {
        item(key = "favorites-filter-empty") {
            HomeEmptyStateCard(
                modifier = Modifier.padding(horizontal = 16.dp),
                title = stringResource(Res.string.library_favorites_empty_title),
                message = stringResource(Res.string.library_favorites_empty_message),
            )
        }
        return
    }

    val deduped = filteredFavorites.distinctBy { it.canonicalKey }
    if (layoutMode == LibraryLayoutMode.HORIZONTAL) {
        val groups = buildList {
            val movies = deduped.filter { it.canonicalType == "movie" }
            val series = deduped.filter { it.canonicalType == "series" }
            if (movies.isNotEmpty()) add("movie" to movies)
            if (series.isNotEmpty()) add("series" to series)
        }
        items(
            items = groups,
            key = { (type, _) -> "favorites-horizontal:$type" },
        ) { (type, groupItems) ->
            val label = if (type == "movie") {
                stringResource(Res.string.library_favorites_filter_movies)
            } else {
                stringResource(Res.string.library_favorites_filter_series)
            }
            NuvioShelfSection(
                title = "$label (${groupItems.size})",
                entries = groupItems,
                modifier = libraryContentTransitionModifier(),
                headerHorizontalPadding = 16.dp,
                rowContentPadding = PaddingValues(horizontal = 16.dp),
                key = { fav -> "fav-card:${fav.canonicalKey}" },
                animatePlacement = true,
            ) { fav ->
                val posterItem = remember(fav, posterPattern) {
                    fav.toMetaPreview().let {
                        if (posterPattern.isNotBlank()) it.withCustomPosterUrl(posterPattern) else it
                    }
                }
                HomePosterCard(
                    item = posterItem,
                    isWatched = WatchingState.isPosterWatched(
                        watchedKeys = watchedKeys,
                        item = posterItem,
                        fullyWatchedSeriesKeys = fullyWatchedSeriesKeys,
                    ),
                    onClick = { onFavoriteClick(fav) },
                    onLongClick = { onFavoriteLongClick(fav) },
                    focusId = "fav:$type:${fav.canonicalKey}",
                )
            }
        }
    } else {
        items(
            items = deduped.chunked(columns),
            key = { row -> "favorites-vertical:${row.first().canonicalKey}" },
        ) { rowItems ->
            val previews = remember(rowItems, posterPattern) {
                rowItems.map { fav ->
                    fav.toMetaPreview().let {
                        if (posterPattern.isNotBlank()) it.withCustomPosterUrl(posterPattern) else it
                    }
                }
            }
            PosterGridRow(
                items = previews,
                columns = columns,
                modifier = libraryContentTransitionModifier()
                    .padding(horizontal = 16.dp),
                watchedKeys = watchedKeys,
                fullyWatchedSeriesKeys = fullyWatchedSeriesKeys,
                onPosterClick = { preview ->
                    rowItems.firstOrNull { it.id == preview.id && it.type == preview.type }
                        ?.let(onFavoriteClick)
                },
                onPosterLongClick = { preview ->
                    rowItems.firstOrNull { it.id == preview.id && it.type == preview.type }
                        ?.let(onFavoriteLongClick)
                },
            )
        }
    }
}

private data class UnifiedLibraryStats(
    val totalTitles: Int = 0,
    val movieCount: Int = 0,
    val seriesCount: Int = 0,
    val episodeCount: Int = 0,
    val fileCount: Int = 0,
)

@Composable
private fun LibrarySmbProgressBanner(
    isUpdatingAll: Boolean,
    smbProvider: SmbProvider,
    modifier: Modifier = Modifier,
) {
    val smbProgressMap by smbProvider.progress.collectAsStateWithLifecycle()
    val activeSmbProgress = remember(smbProgressMap) { smbProgressMap.values.firstOrNull() }
    if (isUpdatingAll || activeSmbProgress != null) {
        Spacer(modifier = Modifier.height(8.dp))
        LibraryUpdateProgressBar(
            isUpdatingAll = isUpdatingAll,
            smbProgress = activeSmbProgress,
            modifier = modifier,
        )
    }
}

@Composable
private fun LibraryUpdateProgressBar(
    isUpdatingAll: Boolean,
    smbProgress: SmbIndexProgress?,
    modifier: Modifier = Modifier,
) {
    val colorScheme = MaterialTheme.colorScheme
    val label = when {
        smbProgress != null && smbProgress.phase == SmbIndexPhase.SCANNING ->
            stringResource(Res.string.smb_index_scanning, smbProgress.scannedDirs, smbProgress.foundVideos)
        smbProgress != null && smbProgress.phase == SmbIndexPhase.ENRICHING ->
            stringResource(Res.string.smb_index_enriching, smbProgress.enrichedItems, smbProgress.totalToEnrich)
        isUpdatingAll -> stringResource(Res.string.library_updating_progress)
        else -> return
    }
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (smbProgress != null && smbProgress.phase == SmbIndexPhase.ENRICHING && smbProgress.totalToEnrich > 0) {
            val fraction = (smbProgress.enrichedItems.toFloat() / smbProgress.totalToEnrich.toFloat()).coerceIn(0f, 1f)
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth(),
                color = colorScheme.primary,
                trackColor = colorScheme.surfaceVariant,
            )
        } else {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = colorScheme.primary,
                trackColor = colorScheme.surfaceVariant,
            )
        }
    }
}

@Composable
private fun LibraryUnifiedStatsStrip(
    stats: UnifiedLibraryStats,
    modifier: Modifier = Modifier,
) {
    val parts = buildList {
        add(stringResource(Res.string.library_summary_titles, stats.totalTitles))
        if (stats.movieCount > 0) add(stringResource(Res.string.library_summary_movies, stats.movieCount))
        if (stats.seriesCount > 0) add(stringResource(Res.string.library_summary_series, stats.seriesCount))
        if (stats.episodeCount > 0) add(stringResource(Res.string.library_summary_episodes, stats.episodeCount))
        if (stats.fileCount > 0) add(stringResource(Res.string.library_summary_files, stats.fileCount))
    }
    Text(
        text = parts.joinToString(" · "),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.fillMaxWidth(),
    )
}

private fun LazyListScope.librarySections(
    displaySections: List<LibraryDisplaySection>,
    watchedKeys: Set<String>,
    fullyWatchedSeriesKeys: Set<String>,
    sortOption: LibrarySortOption,
    posterPattern: String,
    onPosterClick: ((LibraryItem) -> Unit)?,
    onSectionViewAllClick: ((LibrarySection, LibrarySortOption) -> Unit)?,
    onPosterLongClick: ((LibraryItem, LibrarySection) -> Unit)?,
    onDisintegrated: (String) -> Unit,
) {
    items(
        items = displaySections,
        key = { section -> "library-horizontal:${section.type}" },
    ) { section ->
        val totalInSection = section.source?.items?.size ?: section.previewEntries.size
        val baseTitle = localizedLibrarySectionTitle(section.type, section.displayTitle)
        val titleWithCount = if (totalInSection > 0) "$baseTitle ($totalInSection)" else baseTitle
        NuvioShelfSection(
            title = titleWithCount,
            entries = section.previewEntries,
            modifier = libraryContentTransitionModifier(),
            headerHorizontalPadding = 16.dp,
            rowContentPadding = PaddingValues(horizontal = 16.dp),
            onViewAllClick = section.source
                ?.takeIf { it.items.size > LIBRARY_SECTION_PREVIEW_LIMIT }
                ?.let { source -> onSectionViewAllClick?.let { { it(source, sortOption) } } },
            viewAllPillSize = NuvioViewAllPillSize.Compact,
            key = { entry -> entry.globalKey },
            animatePlacement = true,
        ) { entry ->
            val item = entry.item
            val posterItem = remember(item, posterPattern) {
                item.toMetaPreview().let {
                    if (posterPattern.isNotBlank()) it.withCustomPosterUrl(posterPattern) else it
                }
            }
            val entrySource = entry.section
            DisintegratingContainer(
                disintegrating = entry.exiting,
                onDisintegrated = { onDisintegrated(entry.globalKey) },
            ) {
                HomePosterCard(
                    item = posterItem,
                    isWatched = WatchingState.isPosterWatched(
                        watchedKeys = watchedKeys,
                        item = posterItem,
                        fullyWatchedSeriesKeys = fullyWatchedSeriesKeys,
                    ),
                    onClick = if (entry.exiting) null else onPosterClick?.let { { it(item) } },
                    onLongClick = if (entry.exiting || entrySource == null) {
                        null
                    } else {
                        onPosterLongClick?.let { { it(item, entrySource) } }
                    },
                    focusId = "lib:${section.type}:${entry.globalKey}",
                )
            }
        }
    }
}

private const val LIBRARY_SECTION_PREVIEW_LIMIT = 18

private data class LibraryDisplayEntry(
    val globalKey: String,
    val item: LibraryItem,
    val section: LibrarySection?,
    val exiting: Boolean,
)

private data class LibraryDisplaySection(
    val source: LibrarySection?,
    val type: String,
    val displayTitle: String,
    val previewEntries: List<LibraryDisplayEntry>,
)

private class LibraryExitingEntry(
    val item: LibraryItem,
    val sectionType: String,
    val sectionTitle: String,
    val index: Int,
)

private class LibraryDisintegrationHolder {
    private val tracker = ScopedDisintegrationTracker<LibrarySourceMode, String, LibraryExitingEntry> { entry ->
        librarySectionItemKey(entry.sectionType, entry.item)
    }

    fun onExited(globalKey: String) {
        tracker.onDisintegrated(globalKey)
    }

    fun reset() {
        tracker.reset()
    }

    fun sync(
        sourceMode: LibrarySourceMode,
        sections: List<LibrarySection>,
        previewLimit: Int,
        request: DisintegrationRequest<String>?,
    ): List<LibraryDisplaySection> {
        val current = ArrayList<LibraryExitingEntry>()
        sections.forEach { section ->
            section.items.take(previewLimit).forEachIndexed { index, item ->
                current += LibraryExitingEntry(item, section.type, section.displayTitle, index)
            }
        }
        val exitingBySection = tracker.sync(sourceMode, current, request)
            .asSequence()
            .filter { entry -> entry.exiting }
            .map { entry -> entry.item }
            .groupBy { entry -> entry.sectionType }
        val seenTypes = HashSet<String>(sections.size)
        val result = ArrayList<LibraryDisplaySection>(sections.size + 1)

        for (section in sections) {
            if (!seenTypes.add(section.type)) continue
            val entries = ArrayList<LibraryDisplayEntry>(previewLimit + 1)
            val seenEntryKeys = HashSet<String>(previewLimit + 1)
            section.items.take(previewLimit).forEach { item ->
                val key = librarySectionItemKey(section.type, item)
                if (seenEntryKeys.add(key)) {
                    entries += LibraryDisplayEntry(
                        globalKey = key,
                        item = item,
                        section = section,
                        exiting = false,
                    )
                }
            }
            exitingBySection[section.type]?.sortedBy { it.index }?.forEach { ex ->
                val key = librarySectionItemKey(section.type, ex.item)
                if (seenEntryKeys.add(key)) {
                    entries.add(
                        ex.index.coerceIn(0, entries.size),
                        LibraryDisplayEntry(key, ex.item, section, exiting = true),
                    )
                }
            }
            result += LibraryDisplaySection(section, section.type, section.displayTitle, entries)
        }

        for ((type, list) in exitingBySection) {
            if (type in seenTypes) continue
            val sorted = list.sortedBy { it.index }
            val entries = sorted.map { ex ->
                LibraryDisplayEntry(librarySectionItemKey(type, ex.item), ex.item, section = null, exiting = true)
            }.distinctBy { it.globalKey }
            if (entries.isNotEmpty()) {
                result += LibraryDisplaySection(null, type, sorted.first().sectionTitle, entries)
            }
        }

        return result
    }
}
