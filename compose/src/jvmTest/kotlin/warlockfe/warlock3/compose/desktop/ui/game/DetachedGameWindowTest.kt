package warlockfe.warlock3.compose.desktop.ui.game

import androidx.compose.runtime.mutableStateOf
import warlockfe.warlock3.compose.ui.game.OpenGameWindow
import warlockfe.warlock3.compose.ui.window.ComposePanelState
import warlockfe.warlock3.compose.ui.window.PanelWindowData
import warlockfe.warlock3.compose.ui.window.WindowUiState
import warlockfe.warlock3.core.window.WindowInfo
import warlockfe.warlock3.core.window.WindowLocation
import warlockfe.warlock3.core.window.WindowType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DetachedGameWindowTest {
    private fun windowInfo(name: String): WindowInfo =
        WindowInfo(
            name = name,
            title = name,
            subtitle = null,
            windowType = WindowType.STREAM,
            showTimestamps = false,
            backgroundImage = null,
            location = WindowLocation.CENTER,
        )

    private fun uiState(
        name: String,
        location: WindowLocation,
    ): WindowUiState =
        WindowUiState(
            name = name,
            windowInfo =
                mutableStateOf(
                    windowInfo(name).copy(location = location),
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
                        windowInfo(name).copy(
                            windowType = WindowType.PANEL,
                        ),
                    ),
                style = warlockfe.warlock3.compose.util.SAFE_DEFAULT_STYLE,
                data = PanelWindowData(ComposePanelState("UberBar")),
            ),
        )

    @Test
    fun `a detached mirror window resolves its mirror when the mirror is passed`() {
        val main = uiState("main", WindowLocation.CENTER)
        val mirror = siblingPanelWindow("group-uberbar-1")
        val resolved = detachedGameWindow("group-uberbar-1", main, emptyList(), listOf(mirror))
        assertNotNull(resolved)
        assertEquals(mirror, resolved)
    }

    @Test
    fun `a detached mirror window resolves to nothing without the mirrors`() {
        val main = uiState("main", WindowLocation.CENTER)
        val mirror = siblingPanelWindow("group-uberbar-1")
        assertNull(detachedGameWindow("group-uberbar-1", main, emptyList(), emptyList()))
    }

    @Test
    fun `an unknown name resolves to nothing even with mirrors open`() {
        val main = uiState("main", WindowLocation.CENTER)
        val mirror = siblingPanelWindow("group-uberbar-1")
        assertNull(detachedGameWindow("group-uberbar-9", main, emptyList(), listOf(mirror)))
    }

    @Test
    fun `main and an ordinary window still resolve without mirrors`() {
        val main = uiState("main", WindowLocation.CENTER)
        val ordinary = uiState("thoughts", WindowLocation.CENTER)
        assertEquals(main, detachedGameWindow("main", main, emptyList(), emptyList())?.uiState)
        assertEquals(
            ordinary,
            detachedGameWindow("thoughts", main, listOf(ordinary), emptyList())?.uiState,
        )
    }
}
