package warlockfe.warlock3.compose.desktop.ui.game

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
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

    private fun windowInfoNamed(
        name: String,
        requestedWidth: Int?,
        requestedHeight: Int?,
    ): WindowInfo = windowInfo(name).copy(requestedWidth = requestedWidth, requestedHeight = requestedHeight)

    private fun mirrorWith(
        name: String,
        requestedWidth: Int?,
        requestedHeight: Int?,
    ): OpenGameWindow =
        OpenGameWindow(
            WindowUiState(
                name = name,
                windowInfo =
                    mutableStateOf(
                        windowInfo(name).copy(
                            windowType = WindowType.PANEL,
                            requestedWidth = requestedWidth,
                            requestedHeight = requestedHeight,
                        ),
                    ),
                style = warlockfe.warlock3.compose.util.SAFE_DEFAULT_STYLE,
                data = PanelWindowData(ComposePanelState("UberBar")),
            ),
        )

    @Test
    fun `a mirror's requested size comes from its own UberBar info`() {
        val mirror = mirrorWith("group-uberbar-1", 190, 232)
        assertEquals(
            DpSize(190.dp, 262.dp),
            detachedRequestedSize("group-uberbar-1", emptyList(), listOf(mirror), 30.dp),
        )
    }

    @Test
    fun `a mirror that asked for no size has none`() {
        val mirror = mirrorWith("group-uberbar-1", null, null)
        assertNull(detachedRequestedSize("group-uberbar-1", emptyList(), listOf(mirror), 30.dp))
    }

    @Test
    fun `a mirror's size is not used for another name`() {
        val mirror = mirrorWith("group-uberbar-1", 190, 232)
        assertNull(detachedRequestedSize("group-uberbar-2", emptyList(), listOf(mirror), 30.dp))
    }

    @Test
    fun `a game window's own request wins over a mirror of the same name`() {
        val mirror = mirrorWith("group-uberbar-1", 190, 232)
        val windows = listOf(windowInfoNamed("group-uberbar-1", 100, 100))
        assertEquals(
            DpSize(100.dp, 130.dp),
            detachedRequestedSize("group-uberbar-1", windows, listOf(mirror), 30.dp),
        )
    }

    @Test
    fun `a missing height falls back to the default height`() {
        val mirror = mirrorWith("group-uberbar-1", 190, null)
        assertEquals(
            DpSize(190.dp, 300.dp),
            detachedRequestedSize("group-uberbar-1", emptyList(), listOf(mirror), 30.dp),
        )
    }

    @Test
    fun `a missing width falls back to the default width`() {
        val mirror = mirrorWith("group-uberbar-1", null, 232)
        assertEquals(
            DpSize(400.dp, 262.dp),
            detachedRequestedSize("group-uberbar-1", emptyList(), listOf(mirror), 30.dp),
        )
    }
}
