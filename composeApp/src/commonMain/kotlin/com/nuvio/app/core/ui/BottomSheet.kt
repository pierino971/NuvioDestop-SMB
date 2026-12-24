package com.nuvio.app.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import com.nuvio.app.controller.ControllerFocusEngine
import com.nuvio.app.controller.ControllerFocusZone
import com.nuvio.app.controller.ControllerManager
import com.nuvio.app.controller.RegisterControllerHandler
import com.nuvio.app.controller.controllerFocusable
import com.nuvio.app.isDesktop
import com.nuvio.app.isWindows
import kotlinx.coroutines.delay

private var bottomSheetActionFocusCounter = 0

private val SheetShape = RoundedCornerShape(NuvioTokens.Space.s28)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NuvioModalBottomSheet(
    onDismissRequest: () -> Unit,
    sheetState: SheetState,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.nuvio.colors.surfaceSheet,
    contentColor: Color = MaterialTheme.nuvio.colors.textPrimary,
    showDragHandle: Boolean = true,
    fullHeight: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    // Sheets are Compose overlays with their own scrollable content. Let Compose own focus while a
    // sheet is visible: arrow keys then scroll long option lists natively, instead of the spatial
    // engine moving between registered rows without being able to scroll the sheet.
    DisposableEffect(Unit) {
        val previousDefer = ControllerFocusEngine.deferNavigationToCompose
        // On Desktop, AWT intercepts keys globally so ControllerFocusEngine can drive action sheets.
        // On Android, ModalBottomSheet runs in a separate Dialog window driven by Compose focus.
        ControllerFocusEngine.deferNavigationToCompose = !isDesktop
        ControllerFocusEngine.clearFocus()
        onDispose { ControllerFocusEngine.deferNavigationToCompose = if (isDesktop) previousDefer else true }
    }
    RegisterControllerHandler(
        key = "nuvio_bottom_sheet",
        onBack = {
            onDismissRequest()
            true
        },
    )
    // Escape is captured by the AWT dispatcher before Compose sees it; put the sheet on top of the
    // Escape stack so it closes instead of leaving the page underneath.
    PlatformBackHandler(enabled = true) {
        onDismissRequest()
    }

    if (usesNativeNuvioBottomSheet) {
        NuvioNativeModalBottomSheet(
            onDismissRequest = onDismissRequest,
            modifier = modifier,
            containerColor = containerColor,
            contentColor = contentColor,
            showDragHandle = showDragHandle,
            fullHeight = fullHeight,
            content = {
                var sheetHasFocus by remember { mutableStateOf(false) }
                BindSheetPopupFocus(sheetHasFocus = { sheetHasFocus })
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { sheetHasFocus = it.hasFocus },
                    content = content,
                )
            },
        )
    } else {
        val tokens = MaterialTheme.nuvio
        ModalBottomSheet(
            onDismissRequest = onDismissRequest,
            sheetState = sheetState,
            shape = RectangleShape,
            containerColor = Color.Transparent,
            contentColor = contentColor,
            scrimColor = tokens.colors.overlayScrim,
            dragHandle = null,
        ) {
            var sheetHasFocus by remember { mutableStateOf(false) }
            BindSheetPopupFocus(sheetHasFocus = { sheetHasFocus })
            PlatformTvImeGate {
                CompositionLocalProvider(LocalBottomInsetsConsumed provides true) {
                Column(
                    modifier = modifier
                        .onFocusChanged { sheetHasFocus = it.hasFocus }
                        .padding(NuvioTokens.Space.s10)
                        .clip(SheetShape)
                        .background(containerColor)
                        .border(tokens.borders.thin, SurfaceEdge, SheetShape),
                ) {
                    if (showDragHandle) {
                        NuvioBottomSheetDragHandle(Modifier.align(Alignment.CenterHorizontally))
                    }
                    if (isWindows) {
                        // Inside the sheet's draggable, so content scrolls before
                        // the sheet can claim its drag. Keep the handle outside
                        // this scope so dragging it still moves the sheet.
                        Column(modifier = Modifier.platformTouchScroll(), content = content)
                    } else {
                        content()
                    }
                }
            }
            }
        }
    }
}

@Composable
private fun BindSheetPopupFocus(
    sheetHasFocus: () -> Boolean,
) {
    // Capture LocalFocusManager *inside* the ModalBottomSheet / Dialog composition so Android TV
    // routes D-pad focus and seeds initial focus inside the sheet window instead of behind it.
    val sheetFocusManager = LocalFocusManager.current
    val isNavigationActive by ControllerManager.isNavigationActive.collectAsState()
    DisposableEffect(sheetFocusManager) {
        ComposePopupFocus.push(sheetFocusManager)
        onDispose { ComposePopupFocus.pop(sheetFocusManager) }
    }
    LaunchedEffect(sheetFocusManager, isNavigationActive) {
        if (!isNavigationActive) return@LaunchedEffect
        delay(160)
        // On Desktop, sheets made of action rows are driven by the spatial engine; on Android
        // (and form sheets like SmbSignInSheet / AppBrandingSheet), seed Compose focus directly.
        if (isDesktop && ControllerFocusEngine.focusFirstInGroup("bottom_sheet_actions")) {
            return@LaunchedEffect
        }
        repeat(6) {
            if (sheetHasFocus()) return@LaunchedEffect
            sheetFocusManager.clearFocus(force = true)
            sheetFocusManager.moveFocus(FocusDirection.Next)
            withFrameNanos { }
        }
    }
}

@Composable
fun NuvioBottomSheetDivider(
    modifier: Modifier = Modifier,
) {
    val tokens = MaterialTheme.nuvio
    HorizontalDivider(
        modifier = modifier.padding(horizontal = tokens.spacing.screenHorizontal),
        thickness = tokens.borders.hairline,
        color = tokens.colors.borderDefault,
    )
}

@Composable
fun NuvioBottomSheetActionRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    selected: Boolean = false,
    focusId: String? = null,
    trailingContent: (@Composable RowScope.() -> Unit)? = null,
) {
    val tokens = MaterialTheme.nuvio
    val actionFocusId = remember(focusId) {
        focusId ?: "bottom_sheet_action_${++bottomSheetActionFocusCounter}"
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            // Compose owns focus inside sheets; the border must be outside the clickable target.
            .nuvioFocusBorder(tokens.shapes.compactCard)
            .controllerFocusable(
                id = actionFocusId,
                zone = ControllerFocusZone.Overlay,
                groupKey = "bottom_sheet_actions",
                selectLabel = title,
                onSelect = onClick,
            )
            .padding(horizontal = NuvioTokens.Space.s8)
            .heightIn(min = NuvioTokens.Space.s56)
            .clip(tokens.shapes.compactCard)
            .background(if (selected) tokens.colors.accent.copy(alpha = tokens.opacity.hover) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(NuvioTokens.Space.s8),
        horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s14),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Box(
                modifier = Modifier
                    .size(NuvioTokens.Space.s36)
                    .clip(tokens.shapes.compactCard)
                    .background(tokens.colors.accent.copy(alpha = tokens.opacity.selected)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = tokens.colors.accent,
                    modifier = Modifier.size(NuvioTokens.Icon.md),
                )
            }
        }
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = if (selected) FontWeight.SemiBold else null,
            color = tokens.colors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        trailingContent?.invoke(this)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
suspend fun dismissNuvioBottomSheet(
    sheetState: SheetState,
    onDismiss: () -> Unit,
) {
    if (usesNativeNuvioBottomSheet) {
        dismissNativeNuvioBottomSheet()
    } else if (sheetState.isVisible) {
        sheetState.hide()
    }
    onDismiss()
}

@Composable
private fun NuvioBottomSheetDragHandle(modifier: Modifier = Modifier) {
    val tokens = MaterialTheme.nuvio
    Box(
        modifier = modifier
            .padding(top = NuvioTokens.Space.s10, bottom = NuvioTokens.Space.s4)
            .size(width = NuvioTokens.Space.s36, height = NuvioTokens.Space.s4)
            .clip(tokens.shapes.chip)
            .background(tokens.colors.borderStrong),
    )
}
