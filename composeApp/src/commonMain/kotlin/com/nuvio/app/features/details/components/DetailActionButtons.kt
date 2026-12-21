package com.nuvio.app.features.details.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CheckCircleOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.nuvio.app.controller.ControllerManager
import com.nuvio.app.core.ui.AppIconResource
import com.nuvio.app.core.ui.ComposePopupFocus
import com.nuvio.app.core.ui.DialogButton
import com.nuvio.app.core.ui.DialogButtonStyle
import com.nuvio.app.core.ui.DialogButtons
import com.nuvio.app.core.ui.DialogSurface
import com.nuvio.app.core.ui.appIconPainter
import com.nuvio.app.core.ui.backdropControlColor
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.core.ui.nuvioFocusBorder
import com.nuvio.app.core.ui.secondaryClick
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_play
import nuvio.composeapp.generated.resources.details_actions_menu_label
import nuvio.composeapp.generated.resources.hero_add_to_favorites
import nuvio.composeapp.generated.resources.hero_add_to_library
import nuvio.composeapp.generated.resources.hero_mark_unwatched
import nuvio.composeapp.generated.resources.hero_mark_watched
import nuvio.composeapp.generated.resources.hero_remove_from_favorites
import nuvio.composeapp.generated.resources.hero_remove_from_library
import nuvio.composeapp.generated.resources.media_file_details_action
import nuvio.composeapp.generated.resources.media_file_details_close
import nuvio.composeapp.generated.resources.playback_unavailable
import nuvio.composeapp.generated.resources.random_episode_title
import nuvio.composeapp.generated.resources.shuffle_stop
import org.jetbrains.compose.resources.stringResource

data class DetailSecondaryAction(
    val label: String,
    val icon: ImageVector,
    val isActive: Boolean = false,
    val onClick: () -> Unit = {},
    val onLongClick: (() -> Unit)? = null,
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DetailActionButtons(
    modifier: Modifier = Modifier,
    playLabel: String = stringResource(Res.string.action_play),
    playEnabled: Boolean = true,
    favoriteAction: DetailSecondaryAction? = null,
    pinnedAction: DetailSecondaryAction? = null,
    secondaryActions: List<DetailSecondaryAction> = emptyList(),
    actionsMenuLabel: String = stringResource(Res.string.details_actions_menu_label),
    isTablet: Boolean = false,
    primaryFocusRequester: FocusRequester? = null,
    onPrimaryFocusAttached: ((Boolean) -> Unit)? = null,
    onPrimaryFocusChanged: ((Boolean) -> Unit)? = null,
    onPlayClick: () -> Unit = {},
    onPlayLongClick: (() -> Unit)? = null,
) {
    if (primaryFocusRequester != null && onPrimaryFocusAttached != null) {
        DisposableEffect(primaryFocusRequester, onPrimaryFocusAttached) {
            onPrimaryFocusAttached(true)
            onDispose { onPrimaryFocusAttached(false) }
        }
    }
    val playPainter = appIconPainter(AppIconResource.PlayerPlay)
    val buttonHeight = if (isTablet) 56.dp else 52.dp
    val iconButtonSize = buttonHeight
    val playShape = RoundedCornerShape(40.dp)
    val hapticFeedback = LocalHapticFeedback.current
    var actionsMenuOpen by remember { mutableStateOf(false) }
    var restoreMoreFocusOnClose by remember { mutableStateOf(false) }
    val moreButtonFocusRequester = remember { FocusRequester() }
    val hasSecondaryActions = secondaryActions.isNotEmpty()

    LaunchedEffect(actionsMenuOpen) {
        if (actionsMenuOpen) {
            restoreMoreFocusOnClose = true
        } else if (restoreMoreFocusOnClose) {
            restoreMoreFocusOnClose = false
            withFrameNanos { }
            if (ControllerManager.isNavigationActive.value && ComposePopupFocus.active == null) {
                runCatching { moreButtonFocusRequester.requestFocus() }
            }
        }
    }

    Box(
        modifier = modifier
            .then(
                if (onPrimaryFocusChanged != null) {
                    Modifier.onFocusChanged { onPrimaryFocusChanged(it.hasFocus) }
                } else {
                    Modifier
                },
            )
            .then(
                if (primaryFocusRequester != null && !playEnabled) {
                    Modifier
                        .focusRequester(primaryFocusRequester)
                        .focusProperties { canFocus = false }
                        .focusTarget()
                } else {
                    Modifier
                },
            )
            .widthIn(max = if (isTablet) 520.dp else 420.dp)
            .fillMaxWidth()
            .height(buttonHeight),
    ) {
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.Start,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .height(buttonHeight)
                    .then(
                        if (primaryFocusRequester != null && playEnabled) {
                            Modifier.focusRequester(primaryFocusRequester)
                        } else {
                            Modifier
                        },
                    )
                    .nuvioFocusBorder(playShape)
                    .combinedClickable(
                        enabled = playEnabled,
                        onClick = {
                            onPlayClick()
                        },
                        onLongClick = onPlayLongClick,
                        role = Role.Button,
                    )
                    .secondaryClick(onPlayLongClick),
                shape = playShape,
                color = if (playEnabled) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.surfaceVariant,
                contentColor = if (playEnabled) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(buttonHeight),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painter = playPainter,
                        contentDescription = null,
                        modifier = Modifier.size(if (isTablet) 20.dp else 18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = playLabel,
                        style = if (isTablet) {
                            MaterialTheme.typography.titleMedium
                        } else {
                            MaterialTheme.typography.titleSmall
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (favoriteAction != null) {
                Spacer(modifier = Modifier.width(12.dp))
                DetailIconAction(
                    label = favoriteAction.label,
                    icon = favoriteAction.icon,
                    active = favoriteAction.isActive,
                    progress = 1f,
                    size = iconButtonSize,
                    activeContentTint = FavoriteHeartTint,
                    onClick = {
                        hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                        favoriteAction.onClick()
                    },
                )
            }

            if (pinnedAction != null) {
                Spacer(modifier = Modifier.width(12.dp))
                DetailIconAction(
                    label = pinnedAction.label,
                    icon = pinnedAction.icon,
                    active = pinnedAction.isActive,
                    progress = 1f,
                    size = iconButtonSize,
                    onClick = {
                        hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                        pinnedAction.onClick()
                    },
                )
            }

            if (hasSecondaryActions) {
                Spacer(modifier = Modifier.width(12.dp))
                Surface(
                    modifier = Modifier
                        .size(iconButtonSize)
                        .focusRequester(moreButtonFocusRequester)
                        .nuvioFocusBorder(CircleShape)
                        .clickable(role = Role.Button) {
                            hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            actionsMenuOpen = true
                        },
                    shape = CircleShape,
                    color = if (actionsMenuOpen) {
                        MaterialTheme.colorScheme.onBackground
                    } else {
                        backdropControlColor(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.82f))
                    },
                    contentColor = if (actionsMenuOpen) {
                        MaterialTheme.colorScheme.background
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                ) {
                    Box(
                        modifier = Modifier.size(iconButtonSize),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Default.MoreHoriz,
                            contentDescription = actionsMenuLabel,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }
        }
    }

    if (actionsMenuOpen && hasSecondaryActions) {
        DetailLabeledActionsMenuDialog(
            title = actionsMenuLabel,
            actions = secondaryActions,
            onDismiss = { actionsMenuOpen = false },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DetailLabeledActionsMenuDialog(
    title: String,
    actions: List<DetailSecondaryAction>,
    onDismiss: () -> Unit,
) {
    val tokens = MaterialTheme.nuvio
    val hapticFeedback = LocalHapticFeedback.current
    DialogSurface(
        onDismissRequest = onDismiss,
        title = title,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            actions.forEach { action ->
                val rowShape = tokens.shapes.compactCard
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(rowShape)
                        .nuvioFocusBorder(rowShape)
                        .background(
                            if (action.isActive) {
                                tokens.colors.accent.copy(alpha = tokens.opacity.selected)
                            } else {
                                tokens.colors.textPrimary.copy(alpha = tokens.opacity.subtle)
                            },
                        )
                        .combinedClickable(
                            role = Role.Button,
                            onClick = {
                                hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                onDismiss()
                                action.onClick()
                            },
                            onLongClick = action.onLongClick?.let { longClick ->
                                {
                                    hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                    onDismiss()
                                    longClick()
                                }
                            },
                        )
                        .secondaryClick(
                            action.onLongClick?.let { longClick ->
                                {
                                    onDismiss()
                                    longClick()
                                }
                            },
                        )
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = action.icon,
                        contentDescription = null,
                        tint = if (action.isActive) tokens.colors.accent else tokens.colors.textPrimary,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = action.label,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = if (action.isActive) FontWeight.SemiBold else FontWeight.Medium,
                        color = tokens.colors.textPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
        DialogButtons {
            DialogButton(
                text = stringResource(Res.string.media_file_details_close),
                style = DialogButtonStyle.Secondary,
                onClick = onDismiss,
            )
        }
    }
}

@Composable
fun DetailActions(
    playLabel: String,
    playEnabled: Boolean,
    isSaved: Boolean,
    isWatched: Boolean,
    isFavorite: Boolean = false,
    isTablet: Boolean,
    shuffleEnabled: Boolean,
    primaryFocusRequester: FocusRequester? = null,
    onPrimaryFocusAttached: ((Boolean) -> Unit)? = null,
    onPrimaryFocusChanged: ((Boolean) -> Unit)? = null,
    onPlayClick: () -> Unit,
    onPlayLongClick: (() -> Unit)?,
    onShuffleClick: (() -> Unit)?,
    onWatchedClick: () -> Unit,
    onSaveClick: () -> Unit,
    onSaveLongClick: (() -> Unit)?,
    onFavoriteClick: (() -> Unit)? = null,
    onFileDetailsClick: (() -> Unit)? = null,
) {
    val favoriteAction = onFavoriteClick?.let { onClick ->
        DetailSecondaryAction(
            label = stringResource(if (isFavorite) Res.string.hero_remove_from_favorites else Res.string.hero_add_to_favorites),
            icon = if (isFavorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
            isActive = isFavorite,
            onClick = onClick,
        )
    }
    val shuffleAction = onShuffleClick?.let { onClick ->
        DetailSecondaryAction(
            label = stringResource(if (shuffleEnabled) Res.string.shuffle_stop else Res.string.random_episode_title),
            icon = Icons.Default.Shuffle,
            isActive = shuffleEnabled,
            onClick = onClick,
        )
    }
    DetailActionButtons(
        playLabel = if (playEnabled) playLabel else stringResource(Res.string.playback_unavailable),
        playEnabled = playEnabled,
        favoriteAction = favoriteAction,
        pinnedAction = shuffleAction?.takeIf { shuffleEnabled },
        secondaryActions = buildList {
            if (!shuffleEnabled) shuffleAction?.let(::add)
            add(
                DetailSecondaryAction(
                    label = stringResource(if (isWatched) Res.string.hero_mark_unwatched else Res.string.hero_mark_watched),
                    icon = if (isWatched) Icons.Default.CheckCircle else Icons.Default.CheckCircleOutline,
                    isActive = isWatched,
                    onClick = onWatchedClick,
                ),
            )
            add(
                DetailSecondaryAction(
                    label = stringResource(if (isSaved) Res.string.hero_remove_from_library else Res.string.hero_add_to_library),
                    icon = if (isSaved) Icons.Default.Check else Icons.Default.Add,
                    isActive = isSaved,
                    onClick = onSaveClick,
                    onLongClick = onSaveLongClick,
                ),
            )
            onFileDetailsClick?.let { onClick ->
                add(
                    DetailSecondaryAction(
                        label = stringResource(Res.string.media_file_details_action),
                        icon = Icons.Default.Info,
                        onClick = onClick,
                    ),
                )
            }
        },
        isTablet = isTablet,
        primaryFocusRequester = primaryFocusRequester,
        onPrimaryFocusAttached = onPrimaryFocusAttached,
        onPrimaryFocusChanged = onPrimaryFocusChanged,
        onPlayClick = onPlayClick,
        onPlayLongClick = onPlayLongClick,
    )
}

private val FavoriteHeartTint = Color(0xFFE53935)

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun DetailIconAction(
    label: String,
    icon: ImageVector,
    active: Boolean,
    progress: Float,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp,
    activeContentTint: Color? = null,
    onLongClick: (() -> Unit)? = null,
) {
    Surface(
        modifier = modifier
            .size(size)
            .graphicsLayer {
                alpha = progress
                scaleX = 0.86f + (0.14f * progress)
                scaleY = 0.86f + (0.14f * progress)
            }
            .nuvioFocusBorder(CircleShape)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
                role = Role.Button,
            )
            .secondaryClick(onLongClick),
        shape = CircleShape,
        color = if (active && activeContentTint == null) {
            MaterialTheme.colorScheme.onBackground
        } else {
            backdropControlColor(MaterialTheme.colorScheme.surfaceVariant)
        },
        contentColor = when {
            active && activeContentTint != null -> activeContentTint
            active -> MaterialTheme.colorScheme.background
            else -> MaterialTheme.colorScheme.onSurface
        },
        tonalElevation = 6.dp,
    ) {
        Box(
            modifier = Modifier.size(size),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                modifier = Modifier.size(21.dp),
            )
        }
    }
}
