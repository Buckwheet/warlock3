package warlockfe.warlock3.compose.ui.game

import androidx.compose.runtime.mutableStateOf
import com.seanproctor.docking.model.AnchorId
import com.seanproctor.docking.model.DockLayout
import com.seanproctor.docking.model.DockNode
import com.seanproctor.docking.model.DockRegion
import com.seanproctor.docking.model.DockableId
import com.seanproctor.docking.model.DockableOptions
import com.seanproctor.docking.persistence.DockingPersistence
import com.seanproctor.docking.persistence.PersistedApplicationLayout
import com.seanproctor.docking.persistence.captureLayout
import com.seanproctor.docking.state.DockState
import com.seanproctor.docking.state.DockTarget
import com.seanproctor.docking.state.DockableSpec
import com.seanproctor.docking.ui.platformDockCapabilities
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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

private class FakeMirrorOrder(
    var names: List<String>,
) : MirrorOrder {
    val spots = mutableMapOf<String, RememberedSpot>()

    override fun recorded(): List<String> = names

    override fun record(names: List<String>) {
        this.names = names
    }

    override fun spotOf(characterName: String): RememberedSpot? = spots[characterName]

    override fun recordSpot(
        characterName: String,
        spot: RememberedSpot,
    ) {
        spots[characterName] = spot
    }
}

class GameDockingMirrorTest {
    private fun newState(): DockState = DockState(initialLayout = gameDockLayout())

    private fun register(state: DockState): (String, AnchorId?) -> Unit =
        { name, anchor ->
            val id = DockableId(name)
            if (state.registry[id]?.options?.anchor != anchor || !state.registry.isRegistered(id)) {
                state.registry.register(
                    DockableSpec(
                        id = id,
                        options =
                            DockableOptions(
                                closable = name != MAIN_WINDOW_NAME,
                                floatable = name != MAIN_WINDOW_NAME && platformDockCapabilities.floatingWindows,
                                anchor = anchor,
                            ),
                        title = { name },
                        content = {},
                    ),
                )
            }
        }

    private fun DockNode.ids(): List<String> =
        when (this) {
            is DockNode.Leaf -> listOf(dockableId.value)
            is DockNode.Split -> first.ids() + second.ids()
            is DockNode.Tabs -> tabs.map { it.dockableId.value }
            is DockNode.Anchor -> emptyList()
        }

    private fun dockedMirrorOrder(state: DockState): List<String> =
        state.layout.windows
            .flatMap { window -> window.allTrees.flatMap { it.ids() } }
            .filter { it.startsWith(GROUP_MIRROR_PREFIX) }

    private fun openWindows(vararg windows: Pair<String, OpenGameWindow>): Map<String, OpenGameWindow> =
        windows.associate { (name, window) -> name to window }

    private fun main(): OpenGameWindow = OpenGameWindow(uiState(MAIN_WINDOW_NAME, WindowLocation.CENTER))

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

    @Test
    fun `reconcile docks mirrors in the recorded order`() {
        val a = mirrorOf("group-uberbar-1", "A")
        val b = mirrorOf("group-uberbar-2", "B")
        val state = newState()
        val order = FakeMirrorOrder(listOf("B", "A"))
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a, "group-uberbar-2" to b),
            register(state),
            DockSpotMemory(),
            order,
        )
        assertEquals(listOf("group-uberbar-2", "group-uberbar-1"), dockedMirrorOrder(state))
    }

    @Test
    fun `reconcile keeps tab order when nothing is recorded`() {
        val a = mirrorOf("group-uberbar-1", "A")
        val b = mirrorOf("group-uberbar-2", "B")
        val state = newState()
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a, "group-uberbar-2" to b),
            register(state),
            DockSpotMemory(),
            NoMirrorOrder,
        )
        assertEquals(listOf("group-uberbar-1", "group-uberbar-2"), dockedMirrorOrder(state))
    }

    @Test
    fun `reconcile places a sibling with no recorded slot after the recorded ones`() {
        val a = mirrorOf("group-uberbar-1", "A")
        val b = mirrorOf("group-uberbar-2", "B")
        val c = mirrorOf("group-uberbar-3", "C")
        val state = newState()
        val order = FakeMirrorOrder(listOf("B", "A"))
        reconcile(
            state,
            openWindows(
                MAIN_WINDOW_NAME to main(),
                "group-uberbar-1" to a,
                "group-uberbar-2" to b,
                "group-uberbar-3" to c,
            ),
            register(state),
            DockSpotMemory(),
            order,
        )
        assertEquals(listOf("group-uberbar-2", "group-uberbar-1", "group-uberbar-3"), dockedMirrorOrder(state))
    }

    @Test
    fun `reconcile drops a removed sibling's slot`() {
        val a = mirrorOf("group-uberbar-1", "A")
        val b = mirrorOf("group-uberbar-2", "B")
        val state = newState()
        val order = FakeMirrorOrder(listOf("B", "X", "A"))
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a, "group-uberbar-2" to b),
            register(state),
            DockSpotMemory(),
            order,
        )
        assertEquals(listOf("group-uberbar-2", "group-uberbar-1"), dockedMirrorOrder(state))
    }

    @Test
    fun `reconcile keys the recorded order by character name across a tab reorder`() {
        val a = mirrorOf("group-uberbar-2", "A")
        val b = mirrorOf("group-uberbar-1", "B")
        val state = newState()
        val order = FakeMirrorOrder(listOf("B", "A"))
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-2" to a, "group-uberbar-1" to b),
            register(state),
            DockSpotMemory(),
            order,
        )
        assertEquals(listOf("group-uberbar-1", "group-uberbar-2"), dockedMirrorOrder(state))
    }

    @Test
    fun `reconcile skips a remembered spot for a mirror and takes its recorded slot`() {
        val a = mirrorOf("group-uberbar-1", "A")
        val b = mirrorOf("group-uberbar-2", "B")
        val state = newState()
        val spots = DockSpotMemory()
        val order = FakeMirrorOrder(listOf("B", "A"))
        val register = register(state)
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a),
            register,
            spots,
            order,
        )
        println("STEP1_TREE=" + state.layout.windows.flatMap { w -> w.allTrees.map { it.toString() } })
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to main()),
            register,
            spots,
            order,
        )
        println("STEP2_SPOT=" + spots.peek("group-uberbar-1"))
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a, "group-uberbar-2" to b),
            register,
            spots,
            order,
        )
        assertEquals(listOf("group-uberbar-2", "group-uberbar-1"), dockedMirrorOrder(state))
    }

    @Test
    fun `recording the dock keeps the arranged order of the docked mirrors`() {
        val a = mirrorOf("group-uberbar-1", "A")
        val b = mirrorOf("group-uberbar-2", "B")
        val state = newState()
        val preset = FakeMirrorOrder(listOf("B", "A"))
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a, "group-uberbar-2" to b),
            register(state),
            DockSpotMemory(),
            preset,
        )
        val recorder = FakeMirrorOrder(emptyList())
        recordMirrorOrder(state.layout, listOf(a, b), recorder)
        assertEquals(listOf("B", "A"), recorder.recorded())
    }

    @Test
    fun `recording keeps the recorded order when no mirror is docked`() {
        val state = newState()
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to main()),
            register(state),
            DockSpotMemory(),
            NoMirrorOrder,
        )
        val recorder = FakeMirrorOrder(listOf("B", "A"))
        recordMirrorOrder(state.layout, emptyList(), recorder)
        assertEquals(listOf("B", "A"), recorder.recorded())
    }

    @Test
    fun `recording keeps the recorded order when a docked mirror is not live`() {
        val a = mirrorOf("group-uberbar-1", "A")
        val b = mirrorOf("group-uberbar-2", "B")
        val state = newState()
        val preset = FakeMirrorOrder(listOf("B", "A"))
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a, "group-uberbar-2" to b),
            register(state),
            DockSpotMemory(),
            preset,
        )
        val recorder = FakeMirrorOrder(listOf("B", "A"))
        recordMirrorOrder(state.layout, listOf(a), recorder)
        assertEquals(listOf("B", "A"), recorder.recorded())
    }

    @Test
    fun `recording drops a sibling that is no longer docked`() {
        val a = mirrorOf("group-uberbar-1", "A")
        val state = newState()
        val preset = FakeMirrorOrder(listOf("B", "X", "A"))
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a),
            register(state),
            DockSpotMemory(),
            preset,
        )
        val recorder = FakeMirrorOrder(listOf("B", "X", "A"))
        recordMirrorOrder(state.layout, listOf(a), recorder)
        assertEquals(listOf("A"), recorder.recorded())
    }

    @Test
    fun `restore applies the recorded mirror order`() {
        val a = mirrorOf("group-uberbar-1", "A")
        val b = mirrorOf("group-uberbar-2", "B")
        val state = newState()
        val order = FakeMirrorOrder(listOf("B", "A"))
        applyRestoredLayout(
            state,
            null,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a, "group-uberbar-2" to b),
            register(state),
            DockSpotMemory(),
            order,
        )
        assertEquals(listOf("group-uberbar-2", "group-uberbar-1"), dockedMirrorOrder(state))
    }

    @Test
    fun `recording a dock keeps each docked mirror's spot under its character name`() {
        val a = mirrorOf("group-uberbar-1", "A")
        val b = mirrorOf("group-uberbar-2", "B")
        val state = newState()
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a, "group-uberbar-2" to b),
            register(state),
            DockSpotMemory(),
            NoMirrorOrder,
        )
        val order = FakeMirrorOrder(emptyList())
        recordMirrorSpots(state.layout, listOf(a, b), order)
        assertNotNull(order.spotOf("A"))
        assertEquals(rememberedSpotOf(state, "group-uberbar-1"), order.spotOf("A"))
        assertNotNull(order.spotOf("B"))
        assertEquals(rememberedSpotOf(state, "group-uberbar-2"), order.spotOf("B"))
        assertNull(order.spotOf("group-uberbar-1"))
    }

    @Test
    fun `recording skips a mirror with no character name`() {
        val a = mirrorOf("group-uberbar-1", null)
        val state = newState()
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a),
            register(state),
            DockSpotMemory(),
            NoMirrorOrder,
        )
        val order = FakeMirrorOrder(emptyList())
        recordMirrorSpots(state.layout, listOf(a), order)
        assertTrue(order.spots.isEmpty())
    }

    @Test
    fun `recording keeps a remembered spot when a docked mirror is not live`() {
        val a = mirrorOf("group-uberbar-1", "A")
        val b = mirrorOf("group-uberbar-2", "B")
        val state = newState()
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a, "group-uberbar-2" to b),
            register(state),
            DockSpotMemory(),
            NoMirrorOrder,
        )
        val order = FakeMirrorOrder(emptyList())
        val spot = rememberedSpotOf(state, "group-uberbar-1")!!
        order.spots["A"] = spot
        recordMirrorSpots(state.layout, listOf(a), order)
        assertEquals(spot, order.spotOf("A"))
        assertNull(order.spotOf("B"))
    }

    @Test
    fun `recording keeps the spot of a mirror that is no longer docked`() {
        val a = mirrorOf("group-uberbar-1", "A")
        val state = newState()
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a),
            register(state),
            DockSpotMemory(),
            NoMirrorOrder,
        )
        val order = FakeMirrorOrder(emptyList())
        val spot = rememberedSpotOf(state, "group-uberbar-1")!!
        order.spots["B"] = spot
        recordMirrorSpots(state.layout, listOf(a), order)
        assertEquals(spot, order.spotOf("B"))
    }

    @Test
    fun `the layout overload of rememberedSpotOf agrees with the state overload`() {
        val a = mirrorOf("group-uberbar-1", "A")
        val state = newState()
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a),
            register(state),
            DockSpotMemory(),
            NoMirrorOrder,
        )
        assertEquals(
            rememberedSpotOf(state, "group-uberbar-1"),
            rememberedSpotOf(state.layout, "group-uberbar-1"),
        )
    }

    private fun referenceSpot(
        name: String,
        char: String,
    ): Pair<DockState, RememberedSpot> {
        val ref = newState()
        reconcile(
            ref,
            openWindows(MAIN_WINDOW_NAME to main(), name to mirrorOf(name, char)),
            register(ref),
            DockSpotMemory(),
            NoMirrorOrder,
        )
        ref.dock(DockableId(name), DockTarget.OnDockable(DockableId(MAIN_WINDOW_NAME)), DockRegion.West, 0.3f)
        val spot = rememberedSpotOf(ref, name)!!
        return ref to spot
    }

    private fun controlSpot(
        name: String,
        char: String,
    ): Pair<DockState, RememberedSpot> {
        val control = newState()
        reconcile(
            control,
            openWindows(MAIN_WINDOW_NAME to main(), name to mirrorOf(name, char)),
            register(control),
            DockSpotMemory(),
            NoMirrorOrder,
        )
        return control to rememberedSpotOf(control, name)!!
    }

    @Test
    fun `reconcile puts a mirror back where the group remembers it`() {
        val (ref, spot) = referenceSpot("group-uberbar-1", "A")
        val (_, controlSpot) = controlSpot("group-uberbar-1", "A")
        assertNotEquals(controlSpot, spot)
        val order = FakeMirrorOrder(emptyList())
        order.spots["A"] = spot
        val state = newState()
        val spots = DockSpotMemory()
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to mirrorOf("group-uberbar-1", "A")),
            register(state),
            spots,
            order,
        )
        assertEquals(spot, rememberedSpotOf(state, "group-uberbar-1"))
    }

    @Test
    fun `reconcile does not spend the group's copy`() {
        val (ref, spot) = referenceSpot("group-uberbar-1", "A")
        val order = FakeMirrorOrder(emptyList())
        order.spots["A"] = spot
        val state = newState()
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to mirrorOf("group-uberbar-1", "A")),
            register(state),
            DockSpotMemory(),
            order,
        )
        assertEquals(spot, order.spotOf("A"))
    }

    @Test
    fun `reconcile matches the seed by character name, not window name`() {
        val (ref, spot) = referenceSpot("group-uberbar-2", "A")
        val order = FakeMirrorOrder(emptyList())
        order.spots["A"] = spot
        val state = newState()
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-2" to mirrorOf("group-uberbar-2", "A")),
            register(state),
            DockSpotMemory(),
            order,
        )
        assertEquals(spot, rememberedSpotOf(state, "group-uberbar-2"))
    }

    @Test
    fun `a mirror with no remembered spot gets the default placement`() {
        val (_, controlSpot) = controlSpot("group-uberbar-2", "B")
        val state = newState()
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-2" to mirrorOf("group-uberbar-2", "B")),
            register(state),
            DockSpotMemory(),
            FakeMirrorOrder(emptyList()),
        )
        assertEquals(controlSpot, rememberedSpotOf(state, "group-uberbar-2"))
    }

    @Test
    fun `a remembered spot whose neighbours are gone falls back to the default without throwing`() {
        val (_, controlSpot) = controlSpot("group-uberbar-1", "A")
        val order = FakeMirrorOrder(emptyList())
        order.spots["A"] = RememberedSpot(listOf("group-uberbar-9"), DockRegion.West, 0.3f)
        val state = newState()
        val spots = DockSpotMemory()
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to mirrorOf("group-uberbar-1", "A")),
            register(state),
            spots,
            order,
        )
        assertTrue("group-uberbar-1" in dockedMirrorOrder(state))
        assertEquals(controlSpot, rememberedSpotOf(state, "group-uberbar-1"))
        assertNull(spots.peek("group-uberbar-1"))
    }

    @Test
    fun `a seed alone does not mark the spots changed`() {
        val (ref, spot) = referenceSpot("group-uberbar-1", "A")
        assertNotNull(spot)
        val spots = DockSpotMemory()
        spots.seed("group-uberbar-1", spot)
        assertFalse(spots.isDirty())
        assertEquals(spot, spots.peek("group-uberbar-1"))
    }

    @Test
    fun `a seed of an existing name moves it to the end so trim keeps it`() {
        val spots = DockSpotMemory()
        val spot = RememberedSpot(listOf("sib"), DockRegion.West, 0.3f)
        repeat(128) { spots.remember("name-$it", spot) }
        spots.seed("name-0", spot.copy(proportion = 0.9f))
        assertNotNull(spots.peek("name-0"))
    }

    @Test
    fun `a seed trims the oldest spot once over the cap`() {
        val spots = DockSpotMemory()
        val spot = RememberedSpot(listOf("sib"), DockRegion.West, 0.3f)
        repeat(128) { spots.remember("name-$it", spot) }
        spots.seed("name-new", spot)
        val encoded = spots.encode()
        assertTrue(encoded.contains("name-new"))
        assertFalse(encoded.contains("name-0"))
    }

    @Test
    fun `a mirror arranged on one dock comes back in the same place on a rebuilt one`() {
        val a = mirrorOf("group-uberbar-1", "A")
        val b = mirrorOf("group-uberbar-2", "B")
        val windows = openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a, "group-uberbar-2" to b)
        val first = newState()
        reconcile(first, windows, register(first), DockSpotMemory(), NoMirrorOrder)
        first.dock(DockableId("group-uberbar-1"), DockTarget.OnDockable(DockableId(MAIN_WINDOW_NAME)), DockRegion.West, 0.3f)
        val group = FakeMirrorOrder(emptyList())
        recordMirrorSpots(first.layout, listOf(a, b), group)

        val rebuilt = newState()
        reconcile(rebuilt, windows, register(rebuilt), DockSpotMemory(), group)

        assertEquals(rememberedSpotOf(first, "group-uberbar-1"), rememberedSpotOf(rebuilt, "group-uberbar-1"))
        assertEquals(rememberedSpotOf(first, "group-uberbar-2"), rememberedSpotOf(rebuilt, "group-uberbar-2"))

        val control = newState()
        reconcile(control, windows, register(control), DockSpotMemory(), NoMirrorOrder)
        assertNotEquals(rememberedSpotOf(first, "group-uberbar-1"), rememberedSpotOf(control, "group-uberbar-1"))

        assertTrue(group.spots.isNotEmpty())
    }

    @Test
    fun `a window reattached while a mirror is open lands beside it`() {
        val state = newState()
        val mirror = siblingPanelWindow("group-uberbar-1")
        reconcile(state, openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to mirror), register(state), DockSpotMemory())
        val placement =
            defaultPlacement(
                "thoughts",
                WindowLocation.CENTER,
                state.layout,
                openWindows(
                    MAIN_WINDOW_NAME to main(),
                    "group-uberbar-1" to mirror,
                ),
            )
        assertEquals(DockRegion.East, placement.region)
        assertEquals(0.5f, placement.proportion)
    }

    @Test
    fun `a window reattached without the mirror open falls to the band above main`() {
        val state = newState()
        val mirror = siblingPanelWindow("group-uberbar-1")
        reconcile(state, openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to mirror), register(state), DockSpotMemory())
        val placement = defaultPlacement("thoughts", WindowLocation.CENTER, state.layout, openWindows(MAIN_WINDOW_NAME to main()))
        assertEquals(DockRegion.North, placement.region)
        assertEquals(0.25f, placement.proportion)
    }

    @Test
    fun `mirrorOrderIsRecordedOnceWhenTheLayoutSettles`() =
        runTest {
            val a = mirrorOf("group-uberbar-1", "A")
            val b = mirrorOf("group-uberbar-2", "B")
            val state = newState()
            reconcile(
                state,
                openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a, "group-uberbar-2" to b),
                register(state),
                DockSpotMemory(),
                NoMirrorOrder,
            )
            val layout = state.layout
            val flow = MutableStateFlow(LayoutStep(layout, -1))
            val order = CountingMirrorOrder(emptyList())
            var flushes = 0
            val collector =
                launch {
                    flow.map { it.layout }.recordMirrorsAndFlush(
                        current = { flow.value.layout },
                        mirrors = { listOf(a, b) },
                        order = order,
                        flush = { flushes++ },
                    )
                }
            launch {
                flow.value = LayoutStep(layout, 0)
                delay(100)
                flow.value = LayoutStep(layout, 1)
                delay(100)
                flow.value = LayoutStep(layout, 2)
            }
            advanceTimeBy(200)
            advanceTimeBy(999)
            runCurrent()
            assertEquals(0, order.recordCount)
            assertEquals(0, flushes)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(1, order.recordCount)
            assertEquals(1, flushes)
            assertEquals(listOf("A", "B"), order.recorded())
            collector.cancel()
            collector.join()
        }

    @Test
    fun `noMirrorIsRecordedWhileTheLayoutKeepsChanging`() =
        runTest {
            val a = mirrorOf("group-uberbar-1", "A")
            val b = mirrorOf("group-uberbar-2", "B")
            val state = newState()
            reconcile(
                state,
                openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a, "group-uberbar-2" to b),
                register(state),
                DockSpotMemory(),
                NoMirrorOrder,
            )
            val layout = state.layout
            val flow = MutableStateFlow(LayoutStep(layout, -1))
            val order = CountingMirrorOrder(emptyList())
            var flushes = 0
            val collector =
                launch {
                    flow.map { it.layout }.recordMirrorsAndFlush(
                        current = { flow.value.layout },
                        mirrors = { listOf(a, b) },
                        order = order,
                        flush = { flushes++ },
                    )
                }
            launch {
                flow.value = LayoutStep(layout, 0)
                delay(100)
                flow.value = LayoutStep(layout, 1)
                delay(100)
                flow.value = LayoutStep(layout, 2)
            }
            advanceTimeBy(200)
            advanceTimeBy(700)
            assertEquals(0, order.recordCount)
            flow.value = LayoutStep(layout, 3)
            advanceTimeBy(100)
            assertEquals(0, order.recordCount)
            advanceTimeBy(900)
            runCurrent()
            assertEquals(1, order.recordCount)
            collector.cancel()
            collector.join()
        }

    @Test
    fun `spotsAreNotRecordedBeforeTheLayoutSettles`() =
        runTest {
            val a = mirrorOf("group-uberbar-1", "A")
            val b = mirrorOf("group-uberbar-2", "B")
            val state = newState()
            reconcile(
                state,
                openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a, "group-uberbar-2" to b),
                register(state),
                DockSpotMemory(),
                NoMirrorOrder,
            )
            val layout = state.layout
            val flow = MutableStateFlow(LayoutStep(layout, -1))
            val order = CountingMirrorOrder(emptyList())
            var flushes = 0
            val collector =
                launch {
                    flow.map { it.layout }.recordMirrorsAndFlush(
                        current = { flow.value.layout },
                        mirrors = { listOf(a, b) },
                        order = order,
                        flush = { flushes++ },
                    )
                }
            launch {
                flow.value = LayoutStep(layout, 0)
            }
            advanceTimeBy(999)
            assertNull(order.spotOf("A"))
            collector.cancel()
            collector.join()
        }

    @Test
    fun `spotsAreRecordedWhenTheLayoutSettles`() =
        runTest {
            val a = mirrorOf("group-uberbar-1", "A")
            val b = mirrorOf("group-uberbar-2", "B")
            val state = newState()
            reconcile(
                state,
                openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a, "group-uberbar-2" to b),
                register(state),
                DockSpotMemory(),
                NoMirrorOrder,
            )
            val layout = state.layout
            val flow = MutableStateFlow(LayoutStep(layout, -1))
            val order = CountingMirrorOrder(emptyList())
            var flushes = 0
            val collector =
                launch {
                    flow.map { it.layout }.recordMirrorsAndFlush(
                        current = { flow.value.layout },
                        mirrors = { listOf(a, b) },
                        order = order,
                        flush = { flushes++ },
                    )
                }
            launch {
                flow.value = LayoutStep(layout, 0)
            }
            advanceTimeBy(1000)
            runCurrent()
            assertNotNull(order.spotOf("A"))
            collector.cancel()
            collector.join()
        }

    @Test
    fun `disposeRecordsTheLastArrangementWithoutWaitingForTheDebounce`() =
        runTest {
            val a = mirrorOf("group-uberbar-1", "A")
            val b = mirrorOf("group-uberbar-2", "B")
            val state = newState()
            reconcile(
                state,
                openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a, "group-uberbar-2" to b),
                register(state),
                DockSpotMemory(),
                NoMirrorOrder,
            )
            val layout = state.layout
            val flow = MutableStateFlow(LayoutStep(layout, -1))
            val order = CountingMirrorOrder(emptyList())
            var flushes = 0
            val collector =
                launch {
                    flow.map { it.layout }.recordMirrorsAndFlush(
                        current = { flow.value.layout },
                        mirrors = { listOf(a, b) },
                        order = order,
                        flush = { flushes++ },
                    )
                }
            launch {
                flow.value = LayoutStep(layout, 0)
            }
            advanceTimeBy(500)
            collector.cancel()
            collector.join()
            assertEquals(listOf("A", "B"), order.recorded())
            assertNotNull(order.spotOf("A"))
            assertNotNull(order.spotOf("B"))
            assertEquals(1, flushes)
        }

    @Test
    fun `disposeWithNoMirrorDockedRecordsNothing`() =
        runTest {
            val state = newState()
            reconcile(
                state,
                openWindows(MAIN_WINDOW_NAME to main()),
                register(state),
                DockSpotMemory(),
                NoMirrorOrder,
            )
            val layout = state.layout
            val flow = MutableStateFlow(LayoutStep(layout, -1))
            val order = CountingMirrorOrder(listOf("B", "A"))
            var flushes = 0
            val collector =
                launch {
                    flow.map { it.layout }.recordMirrorsAndFlush(
                        current = { flow.value.layout },
                        mirrors = { emptyList() },
                        order = order,
                        flush = { flushes++ },
                    )
                }
            launch {
                flow.value = LayoutStep(layout, 0)
            }
            advanceTimeBy(500)
            collector.cancel()
            collector.join()
            assertEquals(listOf("B", "A"), order.recorded())
            assertEquals(1, flushes)
        }

    @Test
    fun `applyRestoredLayoutPrefersTheCachedLayout`() {
        val a = mirrorOf("group-uberbar-1", "A")
        val source = newState()
        reconcile(
            source,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a),
            register(source),
            DockSpotMemory(),
            NoMirrorOrder,
        )
        source.dock(DockableId("group-uberbar-1"), DockTarget.OnDockable(DockableId(MAIN_WINDOW_NAME)), DockRegion.West, 0.3f)
        val cached = source.layoutToCache()
        val saved = DockingPersistence.encode(newState().captureLayout())
        val state = newState()
        applyRestoredLayout(
            state,
            saved,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a),
            register(state),
            DockSpotMemory(),
            NoMirrorOrder,
            cachedLayout = cached,
        )
        assertEquals(DockingPersistence.encode(cached), DockingPersistence.encode(state.captureLayout()))
        assertTrue("group-uberbar-1" in dockedMirrorOrder(state))
        assertNotEquals(saved, DockingPersistence.encode(state.captureLayout()))
    }

    @Test
    fun `withoutACacheTheSavedLayoutIsRestoredAsBefore`() {
        val thoughts = OpenGameWindow(uiState("thoughts", WindowLocation.LEFT))
        val source = newState()
        reconcile(source, openWindows(MAIN_WINDOW_NAME to main()), register(source), DockSpotMemory(), NoMirrorOrder)
        register(source)("thoughts", null)
        source.dock(DockableId("thoughts"), DockTarget.OnDockable(DockableId(MAIN_WINDOW_NAME)), DockRegion.South, 0.5f)
        val saved = DockingPersistence.encode(source.captureLayout())
        val state = newState()
        applyRestoredLayout(
            state,
            saved,
            openWindows(MAIN_WINDOW_NAME to main(), "thoughts" to thoughts),
            register(state),
            DockSpotMemory(),
            NoMirrorOrder,
            cachedLayout = null,
        )
        assertEquals(saved, DockingPersistence.encode(state.captureLayout()))
        assertFalse(DockingPersistence.encode(state.captureLayout()).contains("group-uberbar-"))
    }

    @Test
    fun `aMirrorWhoseTabClosedIsNotDockedAfterTheRestore`() {
        val a = mirrorOf("group-uberbar-1", "A")
        val b = mirrorOf("group-uberbar-2", "B")
        val source = newState()
        reconcile(
            source,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a, "group-uberbar-2" to b),
            register(source),
            DockSpotMemory(),
            NoMirrorOrder,
        )
        val cached = source.layoutToCache()
        val state = newState()
        applyRestoredLayout(
            state,
            null,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a),
            register(state),
            DockSpotMemory(),
            NoMirrorOrder,
            cachedLayout = cached,
        )
        assertEquals(listOf("group-uberbar-1"), dockedMirrorOrder(state))
    }

    @Test
    fun `aMirrorOpenedInBetweenGetsItsDefaultPlacementAndTheRestStayPut`() {
        val a = mirrorOf("group-uberbar-1", "A")
        val c = mirrorOf("group-uberbar-3", "C")
        val source = newState()
        reconcile(
            source,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a),
            register(source),
            DockSpotMemory(),
            NoMirrorOrder,
        )
        // Put group-uberbar-1 in a custom spot so CENTER_ANCHOR is free for the newcomer's default placement.
        source.dock(DockableId("group-uberbar-1"), DockTarget.OnDockable(DockableId(MAIN_WINDOW_NAME)), DockRegion.West, 0.3f)
        val cached = source.layoutToCache()
        val state = newState()
        applyRestoredLayout(
            state,
            null,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a, "group-uberbar-3" to c),
            register(state),
            DockSpotMemory(),
            NoMirrorOrder,
            cachedLayout = cached,
        )
        assertTrue("group-uberbar-3" in dockedMirrorOrder(state))
        assertEquals(c.location.anchor, currentAnchorOf(state.layout.mainWindow.root!!, "group-uberbar-3"))
        assertEquals(rememberedSpotOf(source, "group-uberbar-1"), rememberedSpotOf(state, "group-uberbar-1"))
    }

    @Test
    fun `layoutToCacheKeepsTheMirrors`() {
        val a = mirrorOf("group-uberbar-1", "A")
        val b = mirrorOf("group-uberbar-2", "B")
        val state = newState()
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a, "group-uberbar-2" to b),
            register(state),
            DockSpotMemory(),
            NoMirrorOrder,
        )
        val enc = DockingPersistence.encode(state.layoutToCache())
        assertEquals(DockingPersistence.encode(state.captureLayout()), enc)
        assertTrue(enc.contains("group-uberbar-2"))
        val onlyMain = newState()
        reconcile(onlyMain, openWindows(MAIN_WINDOW_NAME to main()), register(onlyMain), DockSpotMemory(), NoMirrorOrder)
        assertFalse(DockingPersistence.encode(onlyMain.layoutToCache()).contains("group-uberbar-"))
    }

    @Test
    fun `recordMirrorsAndFlushCapturesTheSettledLayoutOnTheDebounce`() =
        runTest {
            val a = mirrorOf("group-uberbar-1", "A")
            val b = mirrorOf("group-uberbar-2", "B")
            val state = newState()
            reconcile(
                state,
                openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a, "group-uberbar-2" to b),
                register(state),
                DockSpotMemory(),
                NoMirrorOrder,
            )
            val layout = state.layout
            val flow = MutableStateFlow(LayoutStep(layout, -1))
            val order = CountingMirrorOrder(emptyList())
            var captures = 0
            var lastCaptured: PersistedApplicationLayout? = null
            val collector =
                launch {
                    flow.map { it.layout }.recordMirrorsAndFlush(
                        current = { flow.value.layout },
                        mirrors = { listOf(a, b) },
                        order = order,
                        flush = {},
                        capture = {
                            captures++
                            lastCaptured = state.layoutToCache()
                        },
                    )
                }
            flow.value = LayoutStep(layout, 0)
            advanceTimeBy(999)
            runCurrent()
            assertEquals(0, captures)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(1, captures)
            collector.cancel()
            collector.join()
        }

    @Test
    fun `recordMirrorsAndFlushCapturesOnDisposeWithoutWaitingForTheDebounce`() =
        runTest {
            val a = mirrorOf("group-uberbar-1", "A")
            val b = mirrorOf("group-uberbar-2", "B")
            val state = newState()
            reconcile(
                state,
                openWindows(MAIN_WINDOW_NAME to main(), "group-uberbar-1" to a, "group-uberbar-2" to b),
                register(state),
                DockSpotMemory(),
                NoMirrorOrder,
            )
            val layout = state.layout
            val flow = MutableStateFlow(LayoutStep(layout, -1))
            val order = CountingMirrorOrder(emptyList())
            var captures = 0
            var lastCaptured: PersistedApplicationLayout? = null
            val collector =
                launch {
                    flow.map { it.layout }.recordMirrorsAndFlush(
                        current = { flow.value.layout },
                        mirrors = { listOf(a, b) },
                        order = order,
                        flush = {},
                        capture = {
                            captures++
                            lastCaptured = state.layoutToCache()
                        },
                    )
                }
            flow.value = LayoutStep(layout, 0)
            advanceTimeBy(500)
            collector.cancel()
            collector.join()
            assertEquals(1, captures)
            assertTrue(DockingPersistence.encode(lastCaptured!!).contains("group-uberbar-1"))
        }

    @Test
    fun `loadSavedLayoutSkipsTheDiskReadWhenThereIsACachedLayout`() =
        runTest {
            val cached = newState().layoutToCache()
            var diskReads = 0
            var saved =
                loadSavedLayout(
                    loadLayout = {
                        diskReads++
                        "disk copy"
                    },
                    cachedLayout = cached,
                )
            assertNull(saved)
            assertEquals(0, diskReads)

            saved =
                loadSavedLayout(
                    loadLayout = {
                        diskReads++
                        "disk copy"
                    },
                    cachedLayout = null,
                )
            assertEquals("disk copy", saved)
            assertEquals(1, diskReads)
        }

    private fun buildCluster(): Pair<DockState, Map<String, OpenGameWindow>> {
        val windows =
            openWindows(
                MAIN_WINDOW_NAME to main(),
                "thoughts" to OpenGameWindow(uiState("thoughts", WindowLocation.LEFT)),
                "group-uberbar-1" to mirrorOf("group-uberbar-1", "C1"),
                "group-uberbar-2" to mirrorOf("group-uberbar-2", "C2"),
                "group-uberbar-3" to mirrorOf("group-uberbar-3", "C3"),
                "group-uberbar-4" to mirrorOf("group-uberbar-4", "C4"),
                "group-uberbar-5" to mirrorOf("group-uberbar-5", "C5"),
            )
        val state = newState()
        reconcile(state, windows, register(state), DockSpotMemory(), NoMirrorOrder)
        val m3 = DockableId("group-uberbar-3")
        val m1 = DockableId("group-uberbar-1")
        val m5 = DockableId("group-uberbar-5")
        val m2 = DockableId("group-uberbar-2")
        val m4 = DockableId("group-uberbar-4")
        val thoughts = DockableId("thoughts")
        state.dock(m3, DockTarget.OnDockable(thoughts), DockRegion.West, 0.3f)
        state.dock(m1, DockTarget.OnDockable(m3), DockRegion.South, 0.6f)
        state.dock(m5, DockTarget.OnDockable(m1), DockRegion.East, 0.4f)
        state.dock(m2, DockTarget.OnDockable(m5), DockRegion.North, 0.25f)
        state.dock(m4, DockTarget.OnDockable(m3), DockRegion.East, 0.7f)
        listOf("group-uberbar-1", "group-uberbar-2", "group-uberbar-3", "group-uberbar-4", "group-uberbar-5").forEach { m ->
            val spot = rememberedSpotOf(state, m)!!
            assertFalse(spot.siblings.contains(MAIN_WINDOW_NAME), "cluster precondition: $m must not sit beside main")
        }
        return state to windows
    }

    @Test
    fun `aMirrorClusterComesBackAsItWasLeftAfterARebuild`() {
        val (state, windows) = buildCluster()
        val captured = state.layoutToCache()
        val rebuilt = newState()
        applyRestoredLayout(
            rebuilt,
            null,
            windows,
            register(rebuilt),
            DockSpotMemory(),
            NoMirrorOrder,
            cachedLayout = captured,
        )
        assertEquals(DockingPersistence.encode(captured), DockingPersistence.encode(rebuilt.captureLayout()))
    }

    @Test
    fun `withoutTheCacheTheClusterDoesNotComeBack`() {
        val (state, windows) = buildCluster()
        val captured = state.layoutToCache()
        val order = FakeMirrorOrder(emptyList())
        recordMirrorSpots(
            state.layout,
            listOf("group-uberbar-1", "group-uberbar-2", "group-uberbar-3", "group-uberbar-4", "group-uberbar-5").map { name ->
                windows[name]!!
            },
            order,
        )
        val rebuilt = newState()
        applyRestoredLayout(
            rebuilt,
            null,
            windows,
            register(rebuilt),
            DockSpotMemory(),
            order,
        )
        assertNotEquals(DockingPersistence.encode(captured), DockingPersistence.encode(rebuilt.captureLayout()))
    }

    @Test
    fun `aMirrorAbsentFromTheRestoredWindowsIsNotDocked`() {
        val (state, windows) = buildCluster()
        val captured = state.layoutToCache()
        val rebuilt = newState()
        applyRestoredLayout(
            rebuilt,
            null,
            windows - "group-uberbar-4",
            register(rebuilt),
            DockSpotMemory(),
            NoMirrorOrder,
            cachedLayout = captured,
        )
        assertFalse("group-uberbar-4" in dockedMirrorOrder(rebuilt))
        assertEquals(
            listOf("group-uberbar-1", "group-uberbar-2", "group-uberbar-3", "group-uberbar-5"),
            dockedMirrorOrder(rebuilt).sorted(),
        )
    }
}

private data class LayoutStep(
    val layout: DockLayout,
    val seq: Int,
)

private class CountingMirrorOrder(
    initial: List<String>,
) : MirrorOrder {
    private val inner = FakeMirrorOrder(initial)

    var recordCount = 0
        private set

    override fun recorded(): List<String> = inner.recorded()

    override fun record(names: List<String>) {
        recordCount++
        inner.record(names)
    }

    override fun spotOf(characterName: String): RememberedSpot? = inner.spotOf(characterName)

    override fun recordSpot(
        characterName: String,
        spot: RememberedSpot,
    ) = inner.recordSpot(characterName, spot)
}
