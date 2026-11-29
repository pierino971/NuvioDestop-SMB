package com.nuvio.app.features.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

/**
 * Commands the player understands from non-pointer input (keyboard arrows, gamepad).
 *
 * The desktop key dispatcher and the spatial focus engine both live outside the player composable,
 * so the active player registers itself here while it is on screen. Keyboard and controller input
 * then drive playback instead of moving focus around the invisible app shell behind the player.
 */
internal enum class PlayerCommand {
    SeekBack,
    SeekForward,
    VolumeUp,
    VolumeDown,
    TogglePlayback,
    ToggleChrome,
    Back,
    Subtitles,
    Audio,
    Episodes,
    Sources,
}

internal object PlayerControllerBridge {
    @Volatile
    private var scope: CoroutineScope? = null

    @Volatile
    private var handler: ((PlayerCommand) -> Boolean)? = null

    @Volatile
    private var controlsOrModalOpenProvider: (() -> Boolean)? = null

    @Volatile
    private var userInteractionHandler: (() -> Unit)? = null

    val isPlayerActive: Boolean
        get() = handler != null

    fun isControlsOrModalOpen(): Boolean =
        runCatching { controlsOrModalOpenProvider?.invoke() == true }.getOrDefault(false)

    fun notifyInteraction() {
        val callback = userInteractionHandler ?: return
        val currentScope = scope
        if (currentScope == null) {
            runCatching { callback() }
        } else {
            currentScope.launch { runCatching { callback() } }
        }
    }

    fun register(
        scope: CoroutineScope?,
        handler: ((PlayerCommand) -> Boolean)?,
        isControlsOrModalOpen: (() -> Boolean)? = null,
        onUserInteraction: (() -> Unit)? = null,
    ) {
        this.scope = scope
        this.handler = handler
        this.controlsOrModalOpenProvider = isControlsOrModalOpen
        this.userInteractionHandler = onUserInteraction
    }

    /**
     * Dispatches a command to the player. Gamepad input arrives on the polling thread, so the
     * command is always executed on the composition's dispatcher; the caller only needs to know
     * that an active player took it.
     */
    fun dispatch(command: PlayerCommand): Boolean {
        val current = handler ?: return false
        val currentScope = scope
        if (currentScope == null) {
            return runCatching { current(command) }.getOrDefault(false)
        }
        currentScope.launch { current(command) }
        return true
    }
}
