package com.nuvio.app.features.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalInputModeManager
import com.nuvio.app.controller.ControllerManager
import com.nuvio.app.core.ui.PlatformBackHandler
import com.nuvio.app.isDesktop

@Composable
internal fun PlayerOverlayScaffold(
    visible: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    overlayTint: Color = Color.Black.copy(alpha = 0.34f),
    contentPadding: PaddingValues = PaddingValues(),
    content: @Composable BoxScope.() -> Unit,
) {
    PlatformBackHandler(enabled = visible, onBack = onDismiss)
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val contentFocusRequester = remember { FocusRequester() }
    var contentHasFocus by remember { mutableStateOf(false) }
    val inputModeManager = LocalInputModeManager.current
    val controllerNavActive = com.nuvio.app.controller.rememberIsControllerNavigationActive()

    LaunchedEffect(visible, controllerNavActive) {
        if (!visible) {
            contentHasFocus = false
            return@LaunchedEffect
        }
        val remoteNavActive = inputModeManager.inputMode == InputMode.Keyboard ||
            controllerNavActive ||
            ControllerManager.isNavigationActive.value
        if (isDesktop || !remoteNavActive) return@LaunchedEffect
        repeat(6) {
            withFrameNanos { }
            runCatching { contentFocusRequester.requestFocus() }
            if (contentHasFocus) return@LaunchedEffect
        }
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(250)),
        exit = fadeOut(tween(200)),
        modifier = modifier,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures { currentOnDismiss() }
                },
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .onFocusChanged { contentHasFocus = it.hasFocus }
                    .focusRequester(contentFocusRequester)
                    .focusProperties {
                        canFocus = false
                        if (!isDesktop && visible) {
                            onExit = { cancelFocusChange() }
                        }
                    }
                    .focusGroup()
                    .drawWithCache {
                        val horizontalGradient = Brush.horizontalGradient(
                            listOf(Color.Black.copy(alpha = 0.88f), Color.Transparent),
                        )
                        val verticalGradient = Brush.verticalGradient(
                            colorStops = arrayOf(
                                0f to Color.Black.copy(alpha = 0.6f),
                                0.3f to Color.Black.copy(alpha = 0.4f),
                                0.6f to Color.Black.copy(alpha = 0.2f),
                                1f to Color.Transparent,
                            ),
                        )
                        onDrawBehind {
                            drawRect(horizontalGradient)
                            if (overlayTint.alpha > 0f) drawRect(overlayTint)
                            drawRect(verticalGradient)
                        }
                    }
                    .padding(contentPadding),
                content = content,
            )
        }
    }
}
