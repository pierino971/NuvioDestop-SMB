package com.nuvio.app.features.player

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PlayerStopAndBridgeTest {
    @AfterTest
    fun tearDown() {
        PlayerControllerBridge.register(null, null, null)
    }

    @Test
    fun desktopControlsHtmlIncludesStopButtonBoundToBackCommand() {
        val stream = javaClass.classLoader.getResourceAsStream("player-ui/controls.html")
        assertNotNull(stream, "Expected player-ui/controls.html resource to exist")
        val html = stream.bufferedReader().use { it.readText() }
        assertTrue(html.contains("""id="stopButton""""), "Expected #stopButton in desktop controls.html")
        assertTrue(
            html.contains("""id="stopButton" data-command="back""""),
            "Expected #stopButton to dispatch the back command to stop and exit playback",
        )
        assertTrue(html.contains("""id="icon-stop""""), "Expected #icon-stop SVG symbol in controls.html")
    }

    @Test
    fun playerControllerBridgeTracksActivePlayerControlsStateAndDispatchesCommands() {
        assertFalse(PlayerControllerBridge.isPlayerActive)
        assertFalse(PlayerControllerBridge.isControlsOrModalOpen())

        var controlsOpen = false
        var interactions = 0
        val received = mutableListOf<PlayerCommand>()
        PlayerControllerBridge.register(
            scope = null,
            handler = { command ->
                received += command
                true
            },
            isControlsOrModalOpen = { controlsOpen },
            onUserInteraction = { interactions += 1 },
        )

        assertTrue(PlayerControllerBridge.isPlayerActive)
        assertFalse(PlayerControllerBridge.isControlsOrModalOpen())

        assertTrue(PlayerControllerBridge.dispatch(PlayerCommand.ToggleChrome))
        controlsOpen = true
        assertTrue(PlayerControllerBridge.isControlsOrModalOpen())
        PlayerControllerBridge.notifyInteraction()
        assertEquals(1, interactions)
        assertTrue(PlayerControllerBridge.dispatch(PlayerCommand.Back))

        assertEquals(listOf(PlayerCommand.ToggleChrome, PlayerCommand.Back), received)

        PlayerControllerBridge.register(null, null, null)
        assertFalse(PlayerControllerBridge.isPlayerActive)
        assertFalse(PlayerControllerBridge.isControlsOrModalOpen())
        PlayerControllerBridge.notifyInteraction()
        assertEquals(1, interactions)
    }
}
