package warlockfe.warlock3.compose.ui.game

import androidx.compose.runtime.mutableStateOf
import warlockfe.warlock3.compose.ui.window.ComposePanelState
import warlockfe.warlock3.compose.ui.window.PanelWindowData
import warlockfe.warlock3.compose.ui.window.WindowUiState
import warlockfe.warlock3.core.window.WindowInfo
import warlockfe.warlock3.core.window.WindowLocation
import warlockfe.warlock3.core.window.WindowType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GameDockingMirrorTest {
    private fun uiState(
        name: String,
        location: WindowLocation,
    ): WindowUiState =
        WindowUiState(
            name = name,
            windowInfo =
                mutableStateOf(
                    WindowInfo(
                        name = name,
                        title = name,
                        subtitle = null,
                        windowType = WindowType.STREAM,
                        showTimestamps = false,
                        backgroundImage = null,
                        location = location,
                    ),
                ),
            style = warlockfe.warlock3.compose.util.SAFE_DEFAULT_STYLE,
            data = null,
        )

    private fun siblingPanelWindow(name: String): OpenGameWindow =
        OpenGameWindow(
            WindowUiState(
                name = name,
                windowInfo =
                    mutableStateOf(
                        WindowInfo(
                            name = name,
                            title = name,
                            subtitle = null,
                            windowType = WindowType.PANEL,
                            showTimestamps = false,
                            backgroundImage = null,
                            location = WindowLocation.CENTER,
                        ),
                    ),
                style = warlockfe.warlock3.compose.util.SAFE_DEFAULT_STYLE,
                data = PanelWindowData(ComposePanelState("UberBar")),
            ),
        )

    @Test
    fun `openGameWindows adds mirrors after the open windows`() {
        val main = uiState(MAIN_WINDOW_NAME, WindowLocation.CENTER)
        val windows = listOf(uiState("thoughts", WindowLocation.LEFT))
        val mirror = siblingPanelWindow("group-uberbar-1")
        val withMirror = openGameWindows(main, windows, listOf(mirror))
        assertTrue("group-uberbar-1" in withMirror.keys, "the mirror should be docked")
        assertEquals(listOf(MAIN_WINDOW_NAME, "thoughts", "group-uberbar-1"), withMirror.keys.toList(), "mirrors come last")
        val without = openGameWindows(main, windows)
        assertFalse("group-uberbar-1" in without.keys)
        assertEquals(without.keys, openGameWindows(main, windows, emptyList()).keys)
    }

    @Test
    fun `a mirror is never closable and a real window is`() {
        assertFalse(dockableIsClosable(MAIN_WINDOW_NAME), "main is fixed")
        assertFalse(dockableIsClosable(GROUP_MIRROR_PREFIX + 1), "a mirror belongs to its sibling's UberBar")
        assertTrue(dockableIsClosable("logons"), "an ordinary window can be closed")
    }
}
