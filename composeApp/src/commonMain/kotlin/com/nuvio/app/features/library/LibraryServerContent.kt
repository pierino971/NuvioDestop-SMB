package com.nuvio.app.features.library

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nuvio.app.controller.ControllerFocusZone
import com.nuvio.app.controller.controllerFocusable
import com.nuvio.app.core.diagnostics.AppDiagnostics
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.core.ui.nuvioFocusBorder
import com.nuvio.app.features.home.HomeCatalogSection
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.home.components.HomeCatalogRowSection
import com.nuvio.app.features.home.components.HomeEmptyStateCard
import com.nuvio.app.features.home.components.HomeSkeletonRow
import com.nuvio.app.features.servers.ServerCatalog
import com.nuvio.app.features.servers.ServerFailure
import com.nuvio.app.features.servers.ServerLibraryRef
import com.nuvio.app.features.servers.message
import com.nuvio.app.features.servers.serverFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_retry
import nuvio.composeapp.generated.resources.library_server_load_failed
import nuvio.composeapp.generated.resources.library_servers_empty_message
import nuvio.composeapp.generated.resources.library_servers_empty_title
import nuvio.composeapp.generated.resources.smb_bookshelf_open_action
import nuvio.composeapp.generated.resources.smb_bookshelf_section_subtitle
import nuvio.composeapp.generated.resources.smb_bookshelf_section_title
import nuvio.composeapp.generated.resources.smb_folder_browse_only_badge
import org.jetbrains.compose.resources.stringResource

internal data class LibraryServerShelf(
    val ref: ServerLibraryRef,
    val section: HomeCatalogSection? = null,
    val failure: ServerFailure? = null,
)

internal suspend fun loadServerShelves(): List<LibraryServerShelf> = coroutineScope {
    ServerCatalog.libraries().map { ref ->
        async {
            try {
                LibraryServerShelf(ref, section = ServerCatalog.librarySection(ref, SERVER_SHELF_LIMIT))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                AppDiagnostics.recordError(
                    "LibraryServers",
                    "Failed loading server shelf ${ref.title}: ${error.message}",
                    error,
                )
                LibraryServerShelf(ref, failure = error.serverFailure())
            }
        }
    }.awaitAll()
}

internal fun LazyListScope.serverLibraryContent(
    shelves: List<LibraryServerShelf>?,
    browseOnlyFolders: List<ServerLibraryRef> = emptyList(),
    watchedKeys: Set<String>,
    fullyWatchedSeriesKeys: Set<String>,
    onCatalogClick: ((HomeCatalogSection) -> Unit)?,
    onPosterClick: ((MetaPreview) -> Unit)?,
    onPosterLongClick: ((MetaPreview) -> Unit)?,
    onBrowseSmbFolder: ((connectionId: String, rootPath: String, folderName: String) -> Unit)? = null,
    onRetry: () -> Unit,
) {
    if (browseOnlyFolders.isNotEmpty() && onBrowseSmbFolder != null) {
        item(key = "smb-bookshelf-header") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = stringResource(Res.string.smb_bookshelf_section_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.nuvio.colors.textPrimary,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(Res.string.smb_bookshelf_section_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.nuvio.colors.textMuted,
                )
            }
        }
        items(
            items = browseOnlyFolders,
            key = { ref -> "smb-browse-folder:${ref.connection.id}:${ref.library.id}" },
        ) { ref ->
            BrowseOnlyFolderCard(
                ref = ref,
                onClick = { onBrowseSmbFolder(ref.connection.id, ref.library.id, ref.library.name) },
            )
        }
    }

    when {
        shelves == null -> items(3) { HomeSkeletonRow(horizontalPadding = 16.dp) }

        shelves.isEmpty() -> {
            if (browseOnlyFolders.isEmpty()) {
                item {
                    HomeEmptyStateCard(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        title = stringResource(Res.string.library_servers_empty_title),
                        message = stringResource(Res.string.library_servers_empty_message),
                        actionLabel = stringResource(Res.string.action_retry),
                        onActionClick = onRetry,
                    )
                }
            }
        }

        shelves.all { it.section?.items.isNullOrEmpty() && it.failure == null } -> {
            if (browseOnlyFolders.isEmpty()) {
                item {
                    HomeEmptyStateCard(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        title = stringResource(Res.string.library_servers_empty_title),
                        message = stringResource(Res.string.library_servers_empty_message),
                        actionLabel = stringResource(Res.string.action_retry),
                        onActionClick = onRetry,
                    )
                }
            }
        }

        else -> {
            val seenShelfKeys = HashSet<String>(shelves.size)
            shelves.forEach { shelf ->
                val section = shelf.section
                if (section != null && section.items.isNotEmpty()) {
                    val shelfKey = "server-shelf:${section.key}"
                    if (!seenShelfKeys.add(shelfKey)) return@forEach
                    val displaySection = if (section.availableItemCount > 0) {
                        section.copy(title = "${section.title} (${section.availableItemCount})")
                    } else {
                        section
                    }
                    item(key = shelfKey) {
                        HomeCatalogRowSection(
                            section = displaySection,
                            watchedKeys = watchedKeys,
                            fullyWatchedSeriesKeys = fullyWatchedSeriesKeys,
                            onViewAllClick = onCatalogClick?.takeIf { section.hasMore }?.let { open -> { open(section) } },
                            onPosterClick = onPosterClick,
                            onPosterLongClick = onPosterLongClick,
                        )
                    }
                } else if (shelf.failure != null) {
                    val errKey = "server-shelf-error:${shelf.ref.connection.id}:${shelf.ref.library.id}"
                    if (!seenShelfKeys.add(errKey)) return@forEach
                    item(key = errKey) {
                        HomeEmptyStateCard(
                            modifier = Modifier.padding(horizontal = 16.dp),
                            title = stringResource(Res.string.library_server_load_failed, shelf.ref.title),
                            message = stringResource(shelf.failure.message()),
                            actionLabel = stringResource(Res.string.action_retry),
                            onActionClick = onRetry,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BrowseOnlyFolderCard(
    ref: ServerLibraryRef,
    onClick: () -> Unit,
) {
    val tokens = MaterialTheme.nuvio
    val shape = RoundedCornerShape(14.dp)
    val folderFocusKey = "smb_bookshelf_${ref.connection.id}_${ref.library.id}"
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(shape)
            .nuvioFocusBorder(shape, borderWidth = 2.dp)
            .controllerFocusable(
                id = folderFocusKey,
                zone = ControllerFocusZone.Content,
                groupKey = folderFocusKey,
                shape = shape,
                cornerRadius = 14.dp,
                selectLabel = ref.library.name,
                onSelect = onClick,
            )
            .clickable(onClick = onClick),
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.FolderOpen,
                contentDescription = null,
                modifier = Modifier.size(24.dp),
                tint = tokens.colors.accent,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = ref.library.name,
                    style = MaterialTheme.typography.titleSmall,
                    color = tokens.colors.textPrimary,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${ref.connection.name} · ${stringResource(Res.string.smb_folder_browse_only_badge)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = tokens.colors.accent.copy(alpha = 0.16f),
            ) {
                Text(
                    text = stringResource(Res.string.smb_bookshelf_open_action),
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = tokens.colors.accent,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

private const val SERVER_SHELF_LIMIT = 18
