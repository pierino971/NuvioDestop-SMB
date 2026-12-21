package com.nuvio.app.features.library

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nuvio.app.controller.ControllerManager
import com.nuvio.app.core.diagnostics.AppDiagnostics
import com.nuvio.app.core.i18n.localizedByteUnit
import com.nuvio.app.core.ui.ComposePopupFocus
import com.nuvio.app.core.ui.LocalScreenActive
import com.nuvio.app.core.ui.MediaFileDetailsDialog
import com.nuvio.app.core.ui.NuvioLoadingIndicator
import com.nuvio.app.core.ui.NuvioScreen
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.PlatformBackHandler
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.core.ui.nuvioFocusBorder
import com.nuvio.app.core.ui.nuvioPrimaryContentEntry
import com.nuvio.app.core.ui.secondaryClick
import com.nuvio.app.features.home.components.HomeEmptyStateCard
import com.nuvio.app.features.servers.MediaFileDetailsRequest
import com.nuvio.app.features.servers.ServerProviders
import com.nuvio.app.features.servers.ServerRepository
import com.nuvio.app.features.servers.smb.SmbBrowseItem
import com.nuvio.app.features.servers.smb.SmbProvider
import com.nuvio.app.features.servers.smb.normalizeSmbRelativePath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_back
import nuvio.composeapp.generated.resources.action_play
import nuvio.composeapp.generated.resources.action_retry
import nuvio.composeapp.generated.resources.media_file_details_action
import nuvio.composeapp.generated.resources.smb_browser_empty_message
import nuvio.composeapp.generated.resources.smb_browser_empty_title
import nuvio.composeapp.generated.resources.smb_browser_load_failed
import nuvio.composeapp.generated.resources.smb_browser_refresh
import nuvio.composeapp.generated.resources.smb_browser_root
import nuvio.composeapp.generated.resources.smb_browser_up
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/**
 * Live, on-demand SMB folder browser for unindexed ("Temporary Files / Bookshelf") folders.
 * Lists ONLY the single currently opened directory and never touches the library index.
 */
@Composable
internal fun SmbFolderBrowserScreen(
    connectionId: String,
    rootPath: String,
    folderName: String,
    onBack: () -> Unit,
    onPlayFile: (connectionId: String, file: SmbBrowseItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = MaterialTheme.nuvio
    val normalizedRoot = remember(rootPath) {
        runCatching { normalizeSmbRelativePath(rootPath) }.getOrDefault("")
    }
    var currentPath by rememberSaveable(connectionId, normalizedRoot) { mutableStateOf(normalizedRoot) }
    var refreshTrigger by remember { mutableIntStateOf(0) }
    var isLoading by remember { mutableStateOf(true) }
    var entries by remember { mutableStateOf<List<SmbBrowseItem>>(emptyList()) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var inspectedItem by remember { mutableStateOf<SmbBrowseItem?>(null) }
    val firstEntryFocusRequester = remember { FocusRequester() }
    var firstEntryFocused by remember { mutableStateOf(false) }
    var lastSeededDirectoryKey by remember { mutableStateOf<String?>(null) }
    val screenActive = LocalScreenActive.current
    val isNavigationActive by ControllerManager.isNavigationActive.collectAsState()

    val smbProvider = remember {
        (ServerProviders.forId(SmbProvider.ID) as? SmbProvider) ?: SmbProvider.shared
    }
    val connectionName = remember(connectionId) {
        ServerRepository.connection(connectionId)?.name.orEmpty()
    }
    val isAtRoot = currentPath.equals(normalizedRoot, ignoreCase = true)

    fun navigateUpOrExit() {
        if (isAtRoot) {
            onBack()
        } else {
            val parent = currentPath.substringBeforeLast('/', "")
            currentPath = if (normalizedRoot.isNotEmpty() && !parent.startsWith(normalizedRoot, ignoreCase = true)) {
                normalizedRoot
            } else {
                parent
            }
        }
    }

    PlatformBackHandler(enabled = true) {
        navigateUpOrExit()
    }

    LaunchedEffect(connectionId, currentPath, refreshTrigger) {
        isLoading = true
        errorMessage = null
        try {
            val loaded = withContext(Dispatchers.Default) {
                smbProvider.browseDirectory(connectionId, currentPath)
            }
            entries = loaded
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Throwable) {
            AppDiagnostics.recordError(
                "SmbFolderBrowser",
                "Failed to list SMB directory '$currentPath': ${err.message}",
                err,
            )
            entries = emptyList()
            errorMessage = AppDiagnostics.userMessageFor(err, "Unable to list SMB folder")
        } finally {
            isLoading = false
        }
    }

    // Seed focus onto entry 0 after initial load and after every directory transition (isLoading true -> false).
    val directoryFocusKey = if (!isLoading && entries.isNotEmpty()) {
        "$currentPath:$refreshTrigger:${entries.first().relativePath}"
    } else {
        null
    }
    LaunchedEffect(directoryFocusKey, screenActive, isNavigationActive) {
        if (!screenActive || !isNavigationActive || directoryFocusKey == null) return@LaunchedEffect
        if (lastSeededDirectoryKey == directoryFocusKey) return@LaunchedEffect
        if (ComposePopupFocus.active != null) return@LaunchedEffect
        firstEntryFocused = false
        repeat(6) {
            withFrameNanos { }
            if (ComposePopupFocus.active != null) return@LaunchedEffect
            runCatching { firstEntryFocusRequester.requestFocus() }
            if (firstEntryFocused) {
                lastSeededDirectoryKey = directoryFocusKey
                return@LaunchedEffect
            }
        }
    }

    val rootLabel = folderName.ifBlank { stringResource(Res.string.smb_browser_root) }
    val breadcrumb = remember(currentPath, normalizedRoot, rootLabel, connectionName) {
        val relative = when {
            currentPath.equals(normalizedRoot, ignoreCase = true) -> ""
            normalizedRoot.isEmpty() -> currentPath
            currentPath.startsWith("$normalizedRoot/", ignoreCase = true) ->
                currentPath.substring(normalizedRoot.length + 1)
            else -> currentPath
        }
        buildString {
            if (connectionName.isNotBlank()) {
                append(connectionName).append(" · ")
            }
            append(rootLabel)
            if (relative.isNotEmpty()) {
                append(" / ").append(relative.replace("/", " / "))
            }
        }
    }

    NuvioScreen(
        modifier = modifier.fillMaxSize(),
        horizontalPadding = 16.dp,
    ) {
        item(key = "smb-browser-header") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    IconButton(
                        onClick = { navigateUpOrExit() },
                        modifier = Modifier.nuvioFocusBorder(CircleShape, borderWidth = 2.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(Res.string.action_back),
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isAtRoot) rootLabel else currentPath.substringAfterLast('/'),
                            style = MaterialTheme.typography.headlineSmall,
                            color = tokens.colors.textPrimary,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = breadcrumb,
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.colors.textMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (!isAtRoot) {
                        IconButton(
                            onClick = { navigateUpOrExit() },
                            modifier = Modifier.nuvioFocusBorder(CircleShape, borderWidth = 2.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ArrowUpward,
                                contentDescription = stringResource(Res.string.smb_browser_up),
                            )
                        }
                    }
                    IconButton(
                        onClick = { refreshTrigger++ },
                        enabled = !isLoading,
                        modifier = Modifier.nuvioFocusBorder(CircleShape, borderWidth = 2.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = stringResource(Res.string.smb_browser_refresh),
                        )
                    }
                }
            }
        }

        when {
            isLoading -> {
                item(key = "smb-browser-loading") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 36.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        NuvioLoadingIndicator(modifier = Modifier.size(32.dp))
                    }
                }
            }

            errorMessage != null -> {
                item(key = "smb-browser-error") {
                    HomeEmptyStateCard(
                        title = stringResource(Res.string.smb_browser_load_failed),
                        message = errorMessage.orEmpty(),
                        actionLabel = stringResource(Res.string.action_retry),
                        onActionClick = { refreshTrigger++ },
                    )
                }
            }

            entries.isEmpty() -> {
                item(key = "smb-browser-empty") {
                    HomeEmptyStateCard(
                        title = stringResource(Res.string.smb_browser_empty_title),
                        message = stringResource(Res.string.smb_browser_empty_message),
                        actionLabel = stringResource(Res.string.smb_browser_refresh),
                        onActionClick = { refreshTrigger++ },
                    )
                }
            }

            else -> {
                itemsIndexed(
                    items = entries,
                    key = { _, item -> "${if (item.isDirectory) "d" else "f"}:${item.relativePath}" },
                ) { index, entry ->
                    SmbBrowseItemRow(
                        item = entry,
                        onClick = {
                            if (entry.isDirectory) {
                                currentPath = entry.relativePath
                            } else {
                                onPlayFile(connectionId, entry)
                            }
                        },
                        onInspectDetails = { inspectedItem = entry },
                        modifier = if (index == 0) {
                            Modifier
                                .onFocusChanged { firstEntryFocused = it.hasFocus }
                                .nuvioPrimaryContentEntry(firstEntryFocusRequester, priority = 1)
                        } else {
                            Modifier
                        },
                    )
                }
                item(key = "smb-browser-bottom-spacer") {
                    Spacer(modifier = Modifier.height(24.dp))
                }
            }
        }
    }

    MediaFileDetailsDialog(
        request = inspectedItem?.let { item ->
            MediaFileDetailsRequest.DirectSmbBrowse(
                connectionId = connectionId,
                item = item,
            )
        },
        onDismiss = { inspectedItem = null },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SmbBrowseItemRow(
    item: SmbBrowseItem,
    onClick: () -> Unit,
    onInspectDetails: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = MaterialTheme.nuvio
    val shape = RoundedCornerShape(12.dp)
    val sizeText = if (!item.isDirectory && item.sizeBytes > 0L) {
        formatBrowseFileSize(item.sizeBytes)
    } else {
        null
    }
    val badges = remember(item) {
        listOfNotNull(item.resolution, item.hdr, item.container, sizeText).joinToString(" · ")
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(shape)
            .nuvioFocusBorder(shape, borderWidth = 2.dp)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onInspectDetails,
            )
            .secondaryClick(onInspectDetails),
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = if (item.isDirectory) Icons.Rounded.Folder else Icons.Rounded.Movie,
                contentDescription = null,
                modifier = Modifier.size(24.dp),
                tint = if (item.isDirectory) tokens.colors.accent else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = item.parsedTitle,
                    style = MaterialTheme.typography.titleSmall,
                    color = tokens.colors.textPrimary,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!item.isDirectory && item.name != item.parsedTitle) {
                    Text(
                        text = item.name,
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.colors.textMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (badges.isNotEmpty()) {
                    Text(
                        text = badges,
                        style = MaterialTheme.typography.labelSmall,
                        color = tokens.colors.accent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (!item.isDirectory) {
                Icon(
                    imageVector = Icons.Rounded.PlayArrow,
                    contentDescription = stringResource(Res.string.action_play),
                    tint = tokens.colors.textSecondary,
                )
            }
            IconButton(
                onClick = onInspectDetails,
                modifier = Modifier.nuvioFocusBorder(CircleShape, borderWidth = 2.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.MoreVert,
                    contentDescription = stringResource(Res.string.media_file_details_action),
                    tint = tokens.colors.textSecondary,
                )
            }
        }
    }
}

@Composable
private fun formatBrowseFileSize(bytes: Long): String {
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes >= gb -> "${((bytes / gb) * 10.0).roundToInt() / 10.0} ${localizedByteUnit("GB")}"
        bytes >= mb -> "${(bytes / mb).roundToInt()} ${localizedByteUnit("MB")}"
        bytes >= kb -> "${(bytes / kb).roundToInt()} ${localizedByteUnit("KB")}"
        else -> "$bytes B"
    }
}
