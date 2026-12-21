package com.nuvio.app.core.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.nuvio.app.controller.ControllerManager
import com.nuvio.app.features.servers.MediaFileDetailsRequest
import com.nuvio.app.features.servers.ServerFileDetailEntry
import com.nuvio.app.features.servers.ServerItemFileDetails
import com.nuvio.app.features.servers.formatEpochDateTime
import com.nuvio.app.features.servers.formatExternalIdsSummary
import com.nuvio.app.features.servers.formatFileSizeWithBytes
import com.nuvio.app.features.servers.formatMediaFileDetailsReport
import com.nuvio.app.features.servers.loadMediaFileDetails
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.media_file_details_close
import nuvio.composeapp.generated.resources.media_file_details_copied
import nuvio.composeapp.generated.resources.media_file_details_copy
import nuvio.composeapp.generated.resources.media_file_details_displayed_title
import nuvio.composeapp.generated.resources.media_file_details_external_ids
import nuvio.composeapp.generated.resources.media_file_details_folders
import nuvio.composeapp.generated.resources.media_file_details_library
import nuvio.composeapp.generated.resources.media_file_details_loading
import nuvio.composeapp.generated.resources.media_file_details_local_artwork
import nuvio.composeapp.generated.resources.media_file_details_local_artwork_none
import nuvio.composeapp.generated.resources.media_file_details_location
import nuvio.composeapp.generated.resources.media_file_details_modified
import nuvio.composeapp.generated.resources.media_file_details_parsed_title
import nuvio.composeapp.generated.resources.media_file_details_path
import nuvio.composeapp.generated.resources.media_file_details_season_header
import nuvio.composeapp.generated.resources.media_file_details_section_files
import nuvio.composeapp.generated.resources.media_file_details_section_indexing
import nuvio.composeapp.generated.resources.media_file_details_section_source
import nuvio.composeapp.generated.resources.media_file_details_server
import nuvio.composeapp.generated.resources.media_file_details_size
import nuvio.composeapp.generated.resources.media_file_details_specials_header
import nuvio.composeapp.generated.resources.media_file_details_subtitles
import nuvio.composeapp.generated.resources.media_file_details_tags
import nuvio.composeapp.generated.resources.media_file_details_title
import nuvio.composeapp.generated.resources.media_file_details_tmdb_matched
import nuvio.composeapp.generated.resources.media_file_details_tmdb_unmatched
import nuvio.composeapp.generated.resources.media_file_details_unavailable
import org.jetbrains.compose.resources.stringResource

private data class MediaFileDetailsUiState(
    val isLoading: Boolean = true,
    val detailsList: List<ServerItemFileDetails> = emptyList(),
    val expandedSeasons: Set<String> = emptySet(),
)

@Composable
fun MediaFileDetailsDialog(
    request: MediaFileDetailsRequest?,
    onDismiss: () -> Unit,
) {
    if (request == null) return

    val tokens = MaterialTheme.nuvio
    val clipboard = LocalClipboardManager.current
    val copiedToast = stringResource(Res.string.media_file_details_copied)
    val closeFocusRequester = remember { FocusRequester() }

    var uiState by remember(request) { mutableStateOf(MediaFileDetailsUiState()) }

    LaunchedEffect(request) {
        uiState = MediaFileDetailsUiState(isLoading = true)
        val loaded = try {
            loadMediaFileDetails(request)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            emptyList()
        }
        // Expand the first season by default for multi-season series so the dialog opens cleanly.
        val initialExpanded = buildSet {
            loaded.forEachIndexed { idx, details ->
                val seasons = details.files.mapNotNull { it.season }.distinct().sorted()
                if (seasons.size > 1) {
                    val preferred = when (request) {
                        is MediaFileDetailsRequest.ServerItem -> request.season
                        is MediaFileDetailsRequest.CatalogItem -> request.season
                        else -> null
                    }
                    val toExpand = preferred?.takeIf { it in seasons } ?: seasons.first()
                    add("$idx:$toExpand")
                }
            }
        }
        uiState = MediaFileDetailsUiState(
            isLoading = false,
            detailsList = loaded,
            expandedSeasons = initialExpanded,
        )
    }

    LaunchedEffect(request) {
        if (!ControllerManager.isNavigationActive.value) return@LaunchedEffect
        delay(220)
        runCatching { closeFocusRequester.requestFocus() }
    }

    val currentState = uiState
    val detailsList = currentState.detailsList
    val expandedSeasons = currentState.expandedSeasons

    DialogSurface(
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.media_file_details_title),
        modifier = Modifier.widthIn(max = 640.dp),
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        when {
            currentState.isLoading -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 28.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    NuvioLoadingIndicator(modifier = Modifier.size(24.dp))
                    Text(
                        text = stringResource(Res.string.media_file_details_loading),
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.colors.textSecondary,
                    )
                }
            }

            detailsList.isEmpty() -> {
                Text(
                    text = stringResource(Res.string.media_file_details_unavailable),
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.colors.textSecondary,
                    modifier = Modifier.padding(vertical = 12.dp),
                )
            }

            else -> {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .focusProperties { canFocus = false },
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    detailsList.forEachIndexed { sourceIndex, details ->
                        item(key = "source-$sourceIndex") {
                            FileDetailsCard(
                                header = stringResource(Res.string.media_file_details_section_source),
                                icon = Icons.Rounded.Folder,
                            ) {
                                DetailKeyValueRow(
                                    label = stringResource(Res.string.media_file_details_server),
                                    value = "${details.serverName} (${details.providerName})",
                                )
                                if (details.shareOrServerUrl.isNotBlank()) {
                                    DetailKeyValueRow(
                                        label = stringResource(Res.string.media_file_details_location),
                                        value = details.shareOrServerUrl,
                                    )
                                }
                                details.libraryName?.takeIf { it.isNotBlank() }?.let { libName ->
                                    val kindSuffix = details.libraryKind?.let { " · ${it.name}" }.orEmpty()
                                    DetailKeyValueRow(
                                        label = stringResource(Res.string.media_file_details_library),
                                        value = "$libName$kindSuffix",
                                    )
                                }
                                if (details.folderPaths.isNotEmpty()) {
                                    DetailKeyValueRow(
                                        label = stringResource(Res.string.media_file_details_folders),
                                        value = details.folderPaths.joinToString("\n"),
                                    )
                                }
                            }
                        }

                        item(key = "indexing-$sourceIndex") {
                            FileDetailsCard(
                                header = stringResource(Res.string.media_file_details_section_indexing),
                                icon = Icons.Rounded.Info,
                            ) {
                                DetailKeyValueRow(
                                    label = stringResource(Res.string.media_file_details_displayed_title),
                                    value = details.displayTitle,
                                )
                                details.parsedTitle?.takeIf { it.isNotBlank() }?.let { parsed ->
                                    val yearPart = details.parsedYear?.let { " ($it)" }.orEmpty()
                                    DetailKeyValueRow(
                                        label = stringResource(Res.string.media_file_details_parsed_title),
                                        value = "$parsed$yearPart",
                                    )
                                }
                                formatExternalIdsSummary(details.externalIds)?.let { ids ->
                                    DetailKeyValueRow(
                                        label = stringResource(Res.string.media_file_details_external_ids),
                                        value = ids,
                                    )
                                }
                                details.tmdbMatched?.let { matched ->
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        modifier = Modifier.padding(top = 2.dp),
                                    ) {
                                        Icon(
                                            imageVector = if (matched) Icons.Rounded.CheckCircle else Icons.Rounded.Warning,
                                            contentDescription = null,
                                            tint = if (matched) tokens.colors.accent else tokens.colors.danger,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Text(
                                            text = stringResource(
                                                if (matched) {
                                                    Res.string.media_file_details_tmdb_matched
                                                } else {
                                                    Res.string.media_file_details_tmdb_unmatched
                                                },
                                            ),
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (matched) tokens.colors.accent else tokens.colors.danger,
                                        )
                                    }
                                }
                                DetailKeyValueRow(
                                    label = stringResource(Res.string.media_file_details_local_artwork),
                                    value = if (details.localArtworkPaths.isNotEmpty()) {
                                        details.localArtworkPaths.joinToString("\n")
                                    } else {
                                        stringResource(Res.string.media_file_details_local_artwork_none)
                                    },
                                )
                                details.note?.takeIf { it.isNotBlank() }?.let { note ->
                                    Text(
                                        text = note,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = tokens.colors.textMuted,
                                    )
                                }
                            }
                        }

                        if (details.files.isNotEmpty()) {
                            item(key = "files-header-$sourceIndex") {
                                Text(
                                    text = stringResource(Res.string.media_file_details_section_files, details.files.size),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = tokens.colors.textSecondary,
                                    modifier = Modifier.padding(top = 4.dp, start = 2.dp),
                                )
                            }

                            val distinctSeasons = details.files.mapNotNull { it.season }.distinct().sorted()
                            if (distinctSeasons.size > 1) {
                                val grouped = details.files.groupBy { it.season ?: -1 }
                                distinctSeasons.forEach { seasonNum ->
                                    val seasonFiles = grouped[seasonNum].orEmpty()
                                    val seasonKey = "$sourceIndex:$seasonNum"
                                    val isExpanded = seasonKey in expandedSeasons
                                    item(key = "season-toggle-$seasonKey") {
                                        SeasonCollapsibleHeader(
                                            title = if (seasonNum == 0) {
                                                stringResource(Res.string.media_file_details_specials_header, seasonFiles.size)
                                            } else {
                                                stringResource(Res.string.media_file_details_season_header, seasonNum, seasonFiles.size)
                                            },
                                            expanded = isExpanded,
                                            onToggle = {
                                                val nextExpanded = if (isExpanded) {
                                                    uiState.expandedSeasons - seasonKey
                                                } else {
                                                    uiState.expandedSeasons + seasonKey
                                                }
                                                uiState = uiState.copy(expandedSeasons = nextExpanded)
                                            },
                                        )
                                    }
                                    if (isExpanded) {
                                        itemsIndexed(
                                            items = seasonFiles,
                                            key = { fileIndex, file -> "file-$sourceIndex-$seasonNum-$fileIndex-${file.episode}-${file.relativePath}" },
                                        ) { _, file ->
                                            FileEntryCard(file = file)
                                        }
                                    }
                                }
                                val ungrouped = grouped[-1].orEmpty()
                                if (ungrouped.isNotEmpty()) {
                                    itemsIndexed(
                                        items = ungrouped,
                                        key = { fileIndex, file -> "file-$sourceIndex-other-$fileIndex-${file.relativePath}" },
                                    ) { _, file ->
                                        FileEntryCard(file = file)
                                    }
                                }
                            } else {
                                itemsIndexed(
                                    items = details.files,
                                    key = { fileIndex, file -> "file-$sourceIndex-$fileIndex-${file.season}-${file.episode}-${file.relativePath}" },
                                ) { _, file ->
                                    FileEntryCard(file = file)
                                }
                            }
                        }
                    }
                }
            }
        }

        DialogButtons {
            if (detailsList.isNotEmpty()) {
                DialogButton(
                    text = stringResource(Res.string.media_file_details_copy),
                    style = DialogButtonStyle.Secondary,
                    onClick = {
                        val report = formatMediaFileDetailsReport(detailsList)
                        clipboard.setText(AnnotatedString(report))
                        NuvioToastController.show(copiedToast)
                    },
                )
            }
            DialogButton(
                text = stringResource(Res.string.media_file_details_close),
                style = DialogButtonStyle.Primary,
                modifier = Modifier.focusRequester(closeFocusRequester),
                onClick = onDismiss,
            )
        }
    }
}

@Composable
private fun FileDetailsCard(
    header: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    content: @Composable () -> Unit,
) {
    val tokens = MaterialTheme.nuvio
    val shape = RoundedCornerShape(12.dp)
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .nuvioFocusBorder(shape, borderWidth = 2.dp)
            .focusable(),
        shape = shape,
        color = tokens.colors.surfaceCard,
        border = BorderStroke(tokens.borders.thin, SurfaceEdge),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = tokens.colors.accent,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = header,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = tokens.colors.textPrimary,
                )
            }
            content()
        }
    }
}

@Composable
private fun SeasonCollapsibleHeader(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val tokens = MaterialTheme.nuvio
    val shape = RoundedCornerShape(10.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .nuvioFocusBorder(shape, borderWidth = 2.dp)
            .background(tokens.colors.textPrimary.copy(alpha = tokens.opacity.subtle))
            .clickable(role = Role.Button, onClick = onToggle)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = tokens.colors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Icon(
            imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
            contentDescription = null,
            tint = tokens.colors.textSecondary,
        )
    }
}

@Composable
private fun FileEntryCard(
    file: ServerFileDetailEntry,
) {
    val tokens = MaterialTheme.nuvio
    val shape = RoundedCornerShape(10.dp)
    val epPrefix = if (file.season != null && file.episode != null) {
        "S${file.season.toString().padStart(2, '0')}E${file.episode.toString().padStart(2, '0')} · "
    } else {
        ""
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .nuvioFocusBorder(shape, borderWidth = 2.dp)
            .focusable(),
        shape = shape,
        color = tokens.colors.surfaceCard.copy(alpha = 0.88f),
        border = BorderStroke(tokens.borders.thin, SurfaceEdge),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.InsertDriveFile,
                    contentDescription = null,
                    tint = tokens.colors.textSecondary,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = "$epPrefix${file.fileName}",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = tokens.colors.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            DetailKeyValueRow(
                label = stringResource(Res.string.media_file_details_path),
                value = file.relativePath,
            )
            file.sizeBytes?.takeIf { it > 0L }?.let { bytes ->
                DetailKeyValueRow(
                    label = stringResource(Res.string.media_file_details_size),
                    value = formatFileSizeWithBytes(bytes),
                )
            }
            file.lastModifiedEpochMs?.takeIf { it > 0L }?.let { ts ->
                DetailKeyValueRow(
                    label = stringResource(Res.string.media_file_details_modified),
                    value = formatEpochDateTime(ts),
                )
            }
            if (file.qualityTags.isNotEmpty()) {
                DetailKeyValueRow(
                    label = stringResource(Res.string.media_file_details_tags),
                    value = file.qualityTags.joinToString(" · "),
                )
            }
            if (file.sidecarSubtitles.isNotEmpty()) {
                DetailKeyValueRow(
                    label = stringResource(Res.string.media_file_details_subtitles),
                    value = file.sidecarSubtitles.joinToString("\n"),
                )
            }
        }
    }
}

@Composable
private fun DetailKeyValueRow(
    label: String,
    value: String,
) {
    val tokens = MaterialTheme.nuvio
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = tokens.colors.textMuted,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = tokens.colors.textPrimary,
        )
    }
}
