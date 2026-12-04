package com.nuvio.app.core.ui

import androidx.compose.runtime.Composable

/**
 * Installs desktop-only keyboard affordances: arrow-key focus movement, the Escape
 * back shortcut registration point, and initial focus so the first arrow press has
 * somewhere to land.
 */
@Composable
expect fun PlatformKeyboardNavigationHost()

/**
 * Prevents Android's soft keyboard from opening automatically whenever D-pad/remote focus traverses
 * over a text field, opening it only after an explicit OK/Enter press or pointer tap.
 */
@Composable
expect fun PlatformTvImeGate(content: @Composable () -> Unit)
