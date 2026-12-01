package com.nuvio.app.controller

import androidx.compose.ui.geometry.Rect
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ControllerFocusEngineTvTest {

    @AfterTest
    fun tearDown() {
        ControllerFocusEngine.clearFocus()
        ControllerFocusEngine.deferNavigationToCompose = false
        listOf(
            "top_nav_home",
            "top_nav_search",
            "top_nav_library",
            "row0_a",
            "row0_b",
            "row1_a",
            "view_all_pill_0",
            "settings_sidebar_0",
            "sidebar_home",
            "library_tab_saved",
            "library_toolbar_sort",
            "library_filter_type",
            "library_filter_genre",
            "folder_tab_0",
        ).forEach { ControllerFocusEngine.removeNode(it) }
    }

    @Test
    fun verticalUpDownNavigatesRowsAndReachesTopBarWithoutLeftEdgeHijack() {
        ControllerManager.notifyNavigationInput()

        ControllerFocusEngine.upsertNode(
            node(id = "top_nav_home", zone = ControllerFocusZone.Navigation, groupKey = "top_nav", rect = Rect(100f, 20f, 220f, 64f), defaultFocus = true),
        )
        ControllerFocusEngine.upsertNode(
            node(id = "top_nav_library", zone = ControllerFocusZone.Navigation, groupKey = "top_nav", rect = Rect(340f, 20f, 460f, 64f)),
        )
        ControllerFocusEngine.upsertNode(
            node(id = "row0_a", zone = ControllerFocusZone.Content, groupKey = "shelf_1", rect = Rect(80f, 160f, 240f, 380f), defaultFocus = true),
        )
        ControllerFocusEngine.upsertNode(
            node(id = "row0_b", zone = ControllerFocusZone.Content, groupKey = "shelf_1", rect = Rect(260f, 160f, 420f, 380f)),
        )
        ControllerFocusEngine.upsertNode(
            node(id = "row1_a", zone = ControllerFocusZone.Content, groupKey = "shelf_2", rect = Rect(80f, 440f, 240f, 660f)),
        )

        assertTrue(ControllerFocusEngine.requestFocus("row0_a", triggerScroll = false))
        assertEquals("row0_a", ControllerFocusEngine.focusedNodeId.value)

        // Left at left edge of content does NOT jump into the top bar.
        assertTrue(ControllerFocusEngine.handleEvent(ControllerEvent.Navigate(ControllerDirection.Left)))
        assertEquals("row0_a", ControllerFocusEngine.focusedNodeId.value)

        // Down moves to second row.
        assertTrue(ControllerFocusEngine.handleEvent(ControllerEvent.Navigate(ControllerDirection.Down)))
        assertEquals("row1_a", ControllerFocusEngine.focusedNodeId.value)

        // Up returns to first row, and Up again moves into the Top Navigation Bar.
        assertTrue(ControllerFocusEngine.handleEvent(ControllerEvent.Navigate(ControllerDirection.Up)))
        assertEquals("row0_a", ControllerFocusEngine.focusedNodeId.value)

        assertTrue(ControllerFocusEngine.handleEvent(ControllerEvent.Navigate(ControllerDirection.Up)))
        assertEquals("top_nav_home", ControllerFocusEngine.focusedNodeId.value)

        // Right moves across Top Bar pills; Down returns cleanly to Content.
        assertTrue(ControllerFocusEngine.handleEvent(ControllerEvent.Navigate(ControllerDirection.Right)))
        assertEquals("top_nav_library", ControllerFocusEngine.focusedNodeId.value)

        assertTrue(ControllerFocusEngine.handleEvent(ControllerEvent.Navigate(ControllerDirection.Down)))
        assertEquals("row0_a", ControllerFocusEngine.focusedNodeId.value)
    }

    @Test
    fun emptyComposedRowsGuardsAgainstCrashAndAllowsTopBarReturn() {
        ControllerManager.notifyNavigationInput()

        ControllerFocusEngine.upsertNode(
            node(id = "top_nav_search", zone = ControllerFocusZone.Navigation, groupKey = "top_nav", rect = Rect(200f, 20f, 320f, 64f), defaultFocus = true),
        )
        // Only a view_all_pill_ node exists (excluded from composedRows) -> composedRows is empty!
        ControllerFocusEngine.upsertNode(
            node(id = "view_all_pill_0", zone = ControllerFocusZone.Content, groupKey = "toolbar", rect = Rect(120f, 160f, 360f, 210f), defaultFocus = true),
        )
        assertTrue(ControllerFocusEngine.requestFocus("view_all_pill_0", triggerScroll = false))

        // Down with empty composedRows returns false cleanly without crashing (allowing Compose focus).
        assertFalse(ControllerFocusEngine.handleEvent(ControllerEvent.Navigate(ControllerDirection.Down)))

        // Up with empty composedRows returns focus cleanly to the top navigation bar.
        assertTrue(ControllerFocusEngine.handleEvent(ControllerEvent.Navigate(ControllerDirection.Up)))
        assertEquals("top_nav_search", ControllerFocusEngine.focusedNodeId.value)

        // Up from the top of Settings sidebar also returns to the top navigation bar on TV.
        ControllerFocusEngine.upsertNode(
            node(id = "settings_sidebar_0", zone = ControllerFocusZone.Content, groupKey = "settings_sidebar", rect = Rect(80f, 160f, 260f, 220f)),
        )
        assertTrue(ControllerFocusEngine.requestFocus("settings_sidebar_0", triggerScroll = false))
        assertTrue(ControllerFocusEngine.handleEvent(ControllerEvent.Navigate(ControllerDirection.Up)))
        assertEquals("top_nav_search", ControllerFocusEngine.focusedNodeId.value)
    }

    @Test
    fun libraryToolbarWithSortMovesCleanlyUpToTopBarAndDownToFilterRows() {
        ControllerManager.notifyNavigationInput()

        ControllerFocusEngine.upsertNode(
            node(id = "top_nav_library", zone = ControllerFocusZone.Navigation, groupKey = "top_nav", rect = Rect(340f, 20f, 460f, 64f), defaultFocus = true),
        )
        ControllerFocusEngine.upsertNode(
            node(id = "library_tab_saved", zone = ControllerFocusZone.Content, groupKey = "library_toolbar", rect = Rect(24f, 120f, 120f, 160f)),
        )
        ControllerFocusEngine.upsertNode(
            node(id = "library_toolbar_sort", zone = ControllerFocusZone.Content, groupKey = "library_toolbar", rect = Rect(700f, 120f, 820f, 160f)),
        )
        ControllerFocusEngine.upsertNode(
            node(id = "library_filter_type", zone = ControllerFocusZone.Content, groupKey = "library_filters_primary", rect = Rect(24f, 180f, 160f, 220f)),
        )
        ControllerFocusEngine.upsertNode(
            node(id = "library_filter_genre", zone = ControllerFocusZone.Content, groupKey = "library_filters_secondary", rect = Rect(24f, 240f, 160f, 280f)),
        )
        ControllerFocusEngine.upsertNode(
            node(id = "row0_a", zone = ControllerFocusZone.Content, groupKey = "shelf_1", rect = Rect(24f, 320f, 184f, 540f)),
        )

        assertTrue(ControllerFocusEngine.requestFocus("library_tab_saved", triggerScroll = false))
        // Right moves to Sort in the same toolbar row; Down moves straight to primary filter row (not Sort!).
        assertTrue(ControllerFocusEngine.handleEvent(ControllerEvent.Navigate(ControllerDirection.Down)))
        assertEquals("library_filter_type", ControllerFocusEngine.focusedNodeId.value)

        assertTrue(ControllerFocusEngine.handleEvent(ControllerEvent.Navigate(ControllerDirection.Down)))
        assertEquals("library_filter_genre", ControllerFocusEngine.focusedNodeId.value)

        assertTrue(ControllerFocusEngine.handleEvent(ControllerEvent.Navigate(ControllerDirection.Down)))
        assertEquals("row0_a", ControllerFocusEngine.focusedNodeId.value)

        // From Sort chip, Up goes directly to Top Navigation Bar (not sideways to Saved).
        assertTrue(ControllerFocusEngine.requestFocus("library_toolbar_sort", triggerScroll = false))
        assertTrue(ControllerFocusEngine.handleEvent(ControllerEvent.Navigate(ControllerDirection.Up)))
        assertEquals("top_nav_library", ControllerFocusEngine.focusedNodeId.value)
    }

    @Test
    fun folderTabsCanMoveUpToTopBarWhenPresent() {
        ControllerManager.notifyNavigationInput()

        ControllerFocusEngine.upsertNode(
            node(id = "top_nav_library", zone = ControllerFocusZone.Navigation, groupKey = "top_nav", rect = Rect(340f, 20f, 460f, 64f), defaultFocus = true),
        )
        ControllerFocusEngine.upsertNode(
            node(id = "folder_tab_0", zone = ControllerFocusZone.Content, groupKey = "folder_tabs", rect = Rect(40f, 120f, 160f, 160f)),
        )
        assertTrue(ControllerFocusEngine.requestFocus("folder_tab_0", triggerScroll = false))
        assertTrue(ControllerFocusEngine.handleEvent(ControllerEvent.Navigate(ControllerDirection.Up)))
        assertEquals("top_nav_library", ControllerFocusEngine.focusedNodeId.value)
    }

    private fun node(
        id: String,
        zone: ControllerFocusZone,
        groupKey: String,
        rect: Rect,
        defaultFocus: Boolean = false,
    ): ControllerFocusNode = ControllerFocusNode(
        id = id,
        zone = zone,
        groupKey = groupKey,
        boundsInRoot = rect,
        unclippedBoundsInRoot = rect,
        enabled = true,
        isDefaultFocus = defaultFocus,
    )
}
