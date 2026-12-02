package warlockfe.warlock3.compose.ui.game

import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import warlockfe.warlock3.compose.ui.window.ComposePanelState
import warlockfe.warlock3.compose.ui.window.PanelWindowData
import warlockfe.warlock3.compose.ui.window.WindowUiState
import warlockfe.warlock3.core.client.PanelObject
import warlockfe.warlock3.core.client.WarlockAction
import warlockfe.warlock3.core.client.WarlockMenuData
import warlockfe.warlock3.core.window.WindowInfo
import warlockfe.warlock3.core.window.WindowLocation
import warlockfe.warlock3.core.window.WindowType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

internal class NamedPanelSource(
    name: String?,
) : PanelSource {
    override val characterName = MutableStateFlow<String?>(name)

    override fun panelObjects(id: String): StateFlow<List<PanelObject>> = MutableStateFlow(emptyList())

    override val windowUiStates: StateFlow<List<WindowUiState>> = MutableStateFlow(emptyList())
    override val menuData: StateFlow<WarlockMenuData?> = MutableStateFlow(null)

    override fun onWindowAction(action: WarlockAction): Int? = null
}

fun mirrorOf(
    dockName: String,
    character: String?,
): OpenGameWindow =
    OpenGameWindow(
        WindowUiState(
            name = dockName,
            windowInfo =
                mutableStateOf(
                    WindowInfo(
                        name = dockName,
                        title = dockName,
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
        source = NamedPanelSource(character),
    )

class MirrorOrderTest {
    private fun a() = mirrorOf("group-uberbar-0", "A")

    private fun b() = mirrorOf("group-uberbar-1", "B")

    private fun c() = mirrorOf("group-uberbar-2", "C")

    @Test
    fun `applyMirrorOrder puts recorded siblings in their recorded order`() {
        val a = a()
        val b = b()
        assertEquals(listOf("group-uberbar-1", "group-uberbar-0"), applyMirrorOrder(listOf(a, b), listOf("B", "A")).map { it.name })
    }

    @Test
    fun `applyMirrorOrder keeps tab order when nothing is recorded`() {
        val a = a()
        val b = b()
        val c = c()
        assertEquals(
            listOf("group-uberbar-0", "group-uberbar-1", "group-uberbar-2"),
            applyMirrorOrder(listOf(a, b, c), emptyList()).map {
                it.name
            },
        )
    }

    @Test
    fun `applyMirrorOrder places a sibling with no recorded slot after the recorded ones`() {
        val a = a()
        val b = b()
        val c = c()
        assertEquals(
            listOf(
                "group-uberbar-1",
                "group-uberbar-0",
                "group-uberbar-2",
            ),
            applyMirrorOrder(listOf(c, a, b), listOf("B", "A")).map {
                it.name
            },
        )
    }

    @Test
    fun `applyMirrorOrder drops a removed sibling's slot`() {
        val a = a()
        val b = b()
        assertEquals(listOf("group-uberbar-1", "group-uberbar-0"), applyMirrorOrder(listOf(a, b), listOf("B", "D", "A")).map { it.name })
    }

    @Test
    fun `applyMirrorOrder keys by character name across a tab reorder`() {
        val a = mirrorOf("group-uberbar-2", "A")
        val b = mirrorOf("group-uberbar-0", "B")
        assertEquals(listOf("group-uberbar-0", "group-uberbar-2"), applyMirrorOrder(listOf(a, b), listOf("B", "A")).map { it.name })
    }

    @Test
    fun `applyMirrorOrder treats a blank character name as unrecorded`() {
        val blank = mirrorOf("group-uberbar-0", " ")
        val b = b()
        assertEquals(listOf("group-uberbar-1", "group-uberbar-0"), applyMirrorOrder(listOf(blank, b), listOf("B")).map { it.name })
    }

    @Test
    fun `applyMirrorOrder uses the first occurrence of a repeated name`() {
        val b = mirrorOf("group-uberbar-1", "B")
        val a = mirrorOf("group-uberbar-0", "A")
        assertEquals(listOf("group-uberbar-0", "group-uberbar-1"), applyMirrorOrder(listOf(b, a), listOf("A", "A", "B")).map { it.name })
    }

    @Test
    fun `applyMirrorOrder keeps the first occurrence of a repeated name even when it is not first in the list`() {
        val b = mirrorOf("group-uberbar-1", "B")
        val a = mirrorOf("group-uberbar-0", "A")
        assertEquals(listOf("group-uberbar-0", "group-uberbar-1"), applyMirrorOrder(listOf(b, a), listOf("A", "B", "A")).map { it.name })
    }

    @Test
    fun `liveMirrorOrder reads the docked mirrors in dock order`() {
        val a = mirrorOf("group-uberbar-1", "A")
        val b = mirrorOf("group-uberbar-2", "B")
        assertEquals(listOf("B", "A"), liveMirrorOrder(listOf("group-uberbar-2", "group-uberbar-1"), listOf(a, b)))
    }

    @Test
    fun `liveMirrorOrder is null for a docked name with no live mirror`() {
        val a = mirrorOf("group-uberbar-1", "A")
        assertNull(liveMirrorOrder(listOf("group-uberbar-1", "group-uberbar-9"), listOf(a)))
    }

    @Test
    fun `liveMirrorOrder leaves out a live mirror with no character name`() {
        val a = mirrorOf("group-uberbar-1", "A")
        val b = mirrorOf("group-uberbar-2", " ")
        assertEquals(listOf("A"), liveMirrorOrder(listOf("group-uberbar-1", "group-uberbar-2"), listOf(a, b)))
    }
}
