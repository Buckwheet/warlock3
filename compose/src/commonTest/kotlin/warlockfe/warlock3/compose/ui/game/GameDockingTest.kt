package warlockfe.warlock3.compose.ui.game

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import com.seanproctor.docking.model.AnchorId
import com.seanproctor.docking.model.DockNode
import com.seanproctor.docking.model.DockRegion
import com.seanproctor.docking.model.DockableId
import com.seanproctor.docking.model.DockableOptions
import com.seanproctor.docking.model.WindowBounds
import com.seanproctor.docking.persistence.DockingPersistence
import com.seanproctor.docking.persistence.PersistedNode
import com.seanproctor.docking.persistence.captureLayout
import com.seanproctor.docking.persistence.restoreLayout
import com.seanproctor.docking.state.DockState
import com.seanproctor.docking.state.DockTarget
import com.seanproctor.docking.state.DockableSpec
import com.seanproctor.docking.ui.platformDockCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import warlockfe.warlock3.compose.ui.window.ComposePanelState
import warlockfe.warlock3.compose.ui.window.PanelWindowData
import warlockfe.warlock3.compose.ui.window.WindowUiState
import warlockfe.warlock3.core.prefs.repositories.ConditionalWriteResult
import warlockfe.warlock3.core.window.WindowInfo
import warlockfe.warlock3.core.window.WindowLocation
import warlockfe.warlock3.core.window.WindowType
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/** A conditional layout write storage always accepts, for fixtures with no competing tab; two-tab fixtures supply their own. */
private val acceptConditional: suspend (String?, String) -> ConditionalWriteResult = { _, _ -> ConditionalWriteResult.Applied }

/** A session over [state] with the arrangement it shows recorded as restored; without [record], storage holds nothing yet. */
private fun restoredSession(
    state: DockState,
    record: Boolean = true,
): GameDockSession =
    GameDockSession().apply {
        this.state = state
        markProgrammaticLayout()
        if (record) recordStoredLayout(DockingPersistence.encode(state.captureLayout()))
        restoreFinished.complete(Unit)
    }

/** This tab's own move, which always replaces the record. */
private fun replacing(save: suspend (String) -> Unit): suspend (String) -> Boolean =
    { value ->
        save(value)
        true
    }

/** Another tab's save: [attempt] sees every write, and one lands only while storage still holds [stored]. */
private fun ifMatches(
    stored: () -> String?,
    set: (String) -> Unit,
    attempt: (String) -> Unit = {},
): suspend (String?, String) -> ConditionalWriteResult =
    { expected, value ->
        attempt(value)
        val matches = expected == stored()
        if (matches) set(value)
        if (matches) ConditionalWriteResult.Applied else ConditionalWriteResult.Conflicted
    }

class GameDockingTest {
    private fun uiState(
        name: String,
        location: WindowLocation,
    ): WindowUiState =
        WindowUiState(
            name = name,
            // The game-announced location rides on the window info, exactly as in production.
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

    // Main's location is ignored: it is placed by name, not by anything the game announced.
    private fun openWindows(vararg windows: Pair<String, WindowLocation>): Map<String, OpenGameWindow> =
        windows.associate { (name, location) -> name to OpenGameWindow(uiState(name, location)) }

    // The layout the app ships, areas and all - a bare main window would exercise placement
    // rules production never takes.
    private fun newState(): DockState = DockState(initialLayout = gameDockLayout())

    /** A session over a fresh dock holding main and thoughts, reconciled as a restore's first pass would. */
    private fun openSession(): Triple<DockState, GameDockSession, Map<String, OpenGameWindow>> {
        val state = newState()
        val session = GameDockSession().apply { this.state = state }
        val open = openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER, "thoughts" to WindowLocation.LEFT)
        reconcile(state, open, register(state), session.spots)
        return Triple(state, session, open)
    }

    /** Lets a debounced capture reach its write on the test clock. */
    private fun TestScope.advancePastDebounce() {
        Snapshot.sendApplyNotifications()
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
    }

    /** Two tabs over the same pane arrangement, each reconciled against the windows the other has. */
    private fun twoTabs(): Pair<DockState, DockState> {
        val open = openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER, "thoughts" to WindowLocation.LEFT)
        val tab = { newState().also { reconcile(it, open, register(it), DockSpotMemory()) } }
        return tab() to tab()
    }

    // The production registrar in miniature: the anchor is what the library reads back through
    // DockableRegistry.anchorOf when it decides whether to restore a placeholder, so a test that
    // does not carry it would never see an area survive close-all.
    private fun register(state: DockState): (String, AnchorId?) -> Unit =
        { name, anchor ->
            val id = DockableId(name)
            if (state.registry[id]?.options?.anchor != anchor || !state.registry.isRegistered(id)) {
                state.registry.register(
                    DockableSpec(
                        id = id,
                        options =
                            DockableOptions(
                                closable = dockableIsClosable(name),
                                // Mirrors production: detaching is gated on this, so a registrar
                                // that left it at the default would let main float and would test
                                // a rule the app does not have.
                                floatable = name != MAIN_WINDOW_NAME && platformDockCapabilities.floatingWindows,
                                anchor = anchor,
                            ),
                        title = { name },
                        content = {},
                    ),
                )
            }
        }

    // A panel window as a sibling's registry would hand it over: its own ComposePanelState, not one the leader made.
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
    fun `an open window carrying another registry's panel is docked, and undocked when it leaves`() {
        val mirror = siblingPanelWindow("group-uberbar-1")
        val state = newState()
        val base = openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER)
        reconcile(state, base + ("group-uberbar-1" to mirror), register(state), DockSpotMemory())
        assertTrue(state.isOpen(DockableId("group-uberbar-1")), "the sibling's window should be docked")
        reconcile(state, base, register(state), DockSpotMemory())
        assertFalse(state.isOpen(DockableId("group-uberbar-1")), "the window left the open map and should be undocked")
    }

    @Test
    fun `openGameWindows adds mirrors after the open windows`() {
        val main = uiState(MAIN_WINDOW_NAME, WindowLocation.CENTER)
        val windows = listOf(uiState("thoughts", WindowLocation.LEFT))
        val mirror = siblingPanelWindow("group-uberbar-1")
        val withMirror = openGameWindows(main, windows, listOf(mirror))
        assertTrue("group-uberbar-1" in withMirror.keys, "the mirror should be docked")
        val without = openGameWindows(main, windows)
        val explicitEmpty = openGameWindows(main, windows, emptyList())
        assertEquals(without.keys, explicitEmpty.keys)
        assertFalse("group-uberbar-1" in without.keys)
        assertFalse("group-uberbar-1" in explicitEmpty.keys)
    }

    @Test
    fun `a mirror is docked by reconcile and is not closable`() {
        val mirror = siblingPanelWindow("group-uberbar-1")
        val state = newState()
        val base = openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER)
        reconcile(state, base + ("group-uberbar-1" to mirror), register(state), DockSpotMemory())
        assertTrue(state.isOpen(DockableId("group-uberbar-1")), "the mirror should be docked")
        assertEquals(false, state.registry[DockableId("group-uberbar-1")]?.options?.closable)
    }

    @Test
    fun `a main or real window is still closable`() {
        val state = newState()
        val logons = OpenGameWindow(uiState("logons", WindowLocation.LEFT))
        val base = openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER)
        reconcile(state, base + ("logons" to logons), register(state), DockSpotMemory())
        assertEquals(true, state.registry[DockableId("logons")]?.options?.closable)
    }

    @Test
    fun `a window that is not in the open map is never docked`() {
        val state = newState()
        val base = openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER)
        reconcile(state, base, register(state), DockSpotMemory())
        assertFalse(state.isOpen(DockableId("group-uberbar-1")))
    }

    @Test
    fun reconcileDocksEveryOpenWindowAndKeepsMain() {
        val state = newState()
        val windows =
            openWindows(
                MAIN_WINDOW_NAME to WindowLocation.CENTER,
                "thoughts" to WindowLocation.LEFT,
                "logons" to WindowLocation.LEFT,
                "room" to WindowLocation.CENTER,
            )
        reconcile(state, windows, register(state), DockSpotMemory())
        windows.keys.forEach { name ->
            assertTrue(state.isOpen(DockableId(name)), "$name should be docked")
        }
    }

    @Test
    fun reconcileUndocksWindowsThatClosed() {
        val state = newState()
        val before =
            openWindows(
                MAIN_WINDOW_NAME to WindowLocation.CENTER,
                "thoughts" to WindowLocation.LEFT,
            )
        reconcile(state, before, register(state), DockSpotMemory())
        val after = openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER)
        reconcile(state, after, register(state), DockSpotMemory())
        assertFalse(state.isOpen(DockableId("thoughts")))
        assertTrue(state.isOpen(DockableId(MAIN_WINDOW_NAME)))
    }

    @Test
    fun reconcileLeavesAnExistingArrangementAlone() {
        val state = newState()
        val windows =
            openWindows(
                MAIN_WINDOW_NAME to WindowLocation.CENTER,
                "thoughts" to WindowLocation.LEFT,
            )
        reconcile(state, windows, register(state), DockSpotMemory())
        val arranged = state.layout
        reconcile(state, windows, register(state), DockSpotMemory())
        assertEquals(arranged, state.layout)
    }

    @Test
    fun firstWindowOfAnAreaFillsItsAnchorAndLaterOnesStackOntoIt() {
        val state = newState()
        val windows =
            openWindows(
                MAIN_WINDOW_NAME to WindowLocation.CENTER,
                "thoughts" to WindowLocation.LEFT,
                "logons" to WindowLocation.LEFT,
            )
        val first =
            defaultPlacement(
                name = "thoughts",
                location = WindowLocation.LEFT,
                layout = state.layout,
                openWindows = windows,
            )
        // The left area is declared up front, so the first window into it replaces that
        // placeholder rather than splitting a new column off the root.
        assertEquals(DockTarget.Anchor(WindowLocation.LEFT.anchor), first.target)
        register(state)("thoughts", WindowLocation.LEFT.anchor)
        state.dock(DockableId("thoughts"), first.target, first.region)
        val second =
            defaultPlacement(
                name = "logons",
                location = WindowLocation.LEFT,
                layout = state.layout,
                openWindows = windows,
            )
        assertEquals(DockRegion.South, second.region)
        register(state)("logons", WindowLocation.LEFT.anchor)
        state.dock(DockableId("logons"), second.target, second.region, second.proportion)
        assertEquals(
            DockRegion.South,
            relativeRegion(state.layout.mainWindow.root!!, DockableId("logons"), DockableId("thoughts")),
            "the second window of an area stacks below the first",
        )
    }

    // Each window's share of the layout, multiplied down the split proportions.
    private fun shares(
        node: DockNode,
        weight: Float = 1f,
    ): Map<DockableId, Float> =
        when (node) {
            is DockNode.Leaf -> {
                mapOf(node.dockableId to weight)
            }

            is DockNode.Tabs -> {
                node.tabs.associate { it.dockableId to weight }
            }

            is DockNode.Anchor -> {
                emptyMap()
            }

            is DockNode.Split -> {
                shares(node.first, weight * node.proportion) +
                    shares(node.second, weight * (1f - node.proportion))
            }
        }

    // The game opens a character's windows one after another on connect. Each one takes a share of
    // the area rather than half of whichever window opened last, so what the user ends up looking at
    // is an evenly divided column - not one window at half the height, the next at a quarter, the
    // next at an eighth.
    @Test
    fun windowsOpeningIntoAnAreaEndUpTheSameSize() {
        val state = newState()
        val registerWindow = register(state)
        val column = listOf("thoughts", "logons", "deaths", "arrivals")
        val opened = mutableListOf(MAIN_WINDOW_NAME to WindowLocation.CENTER)
        column.forEach { name ->
            opened += name to WindowLocation.LEFT
            reconcile(state, openWindows(*opened.toTypedArray()), registerWindow, DockSpotMemory())
        }

        val shares = shares(state.layout.mainWindow.root!!)
        val sizes = column.map { shares.getValue(DockableId(it)) }
        sizes.forEach { size ->
            assertTrue(
                abs(size - sizes.first()) < 0.001f,
                "every window in the column should be the same size, got ${column.zip(sizes)}",
            )
        }
    }

    // The rule the sizes come from: a window joining an area takes one Nth of it, N counting the
    // area's windows once it has joined.
    @Test
    fun aWindowJoiningAnAreaTakesOneNthOfIt() {
        val state = newState()
        val registerWindow = register(state)
        val opened = mutableListOf(MAIN_WINDOW_NAME to WindowLocation.CENTER)
        listOf("thoughts", "logons", "deaths").forEachIndexed { index, name ->
            val joining = openWindows(*(opened + (name to WindowLocation.LEFT)).toTypedArray())
            val placement =
                defaultPlacement(
                    name = name,
                    location = WindowLocation.LEFT,
                    layout = state.layout,
                    openWindows = joining,
                )
            // The first fills the area's empty slot outright; the rest take a share of it.
            if (index > 0) {
                assertEquals(1f / (index + 1), placement.proportion, "window ${index + 1} of the column")
            }
            opened += name to WindowLocation.LEFT
            reconcile(state, openWindows(*opened.toTypedArray()), registerWindow, DockSpotMemory())
        }
    }

    @Test
    fun anAreaSurvivesClosingItsLastWindow() {
        val state = newState()
        val registerWindow = register(state)
        val mainId = DockableId(MAIN_WINDOW_NAME)
        val left = WindowLocation.LEFT.anchor
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER, "thoughts" to WindowLocation.LEFT),
            registerWindow,
            DockSpotMemory(),
        )
        assertEquals(DockRegion.West, relativeRegion(state.layout.mainWindow.root!!, DockableId("thoughts"), mainId))

        // The user closes the only window in the left column. The column is what the anchor buys us:
        // without it the split would collapse and the area would be gone.
        reconcile(state, openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER), registerWindow, DockSpotMemory())
        assertTrue(
            state.layout.mainWindow.root!!
                .holdsAnchor(left),
            "the left area should hold its slot",
        )

        // The next left window drops into that slot rather than opening a second column.
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER, "logons" to WindowLocation.LEFT),
            registerWindow,
            DockSpotMemory(),
        )
        assertEquals(DockRegion.West, relativeRegion(state.layout.mainWindow.root!!, DockableId("logons"), mainId))
        assertFalse(
            state.layout.mainWindow.root!!
                .holdsAnchor(left),
            "the placeholder should have been replaced",
        )
    }

    @Test
    fun aDraggedWindowTakesTheAreaItLandedIn() {
        val state = newState()
        val registerWindow = register(state)
        val thoughtsId = DockableId("thoughts")
        // The announcement says left, and stays saying left for the whole test.
        val announced = openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER, "thoughts" to WindowLocation.LEFT)
        reconcile(state, announced, registerWindow, DockSpotMemory())
        assertEquals(WindowLocation.LEFT.anchor, state.registry[thoughtsId]?.options?.anchor)

        // The user drags it into the right column; the drop, not the announcement, decides the area.
        state.dock(thoughtsId, DockTarget.Root(), DockRegion.East)
        reconcile(state, announced, registerWindow, DockSpotMemory())
        assertEquals(WindowLocation.RIGHT.anchor, state.registry[thoughtsId]?.options?.anchor)

        // The left column it came from stays open. A move undocks before it re-docks, so vacating
        // the area restores its placeholder exactly as closing the window would.
        assertTrue(
            state.layout.mainWindow.root!!
                .holdsAnchor(WindowLocation.LEFT.anchor),
            "the left area should hold its slot after its last window was dragged out",
        )

        // Which is what makes the slot useful: the next left window lands back in it, rather than
        // splitting a second column off the root.
        reconcile(
            state,
            openWindows(
                MAIN_WINDOW_NAME to WindowLocation.CENTER,
                "thoughts" to WindowLocation.LEFT,
                "logons" to WindowLocation.LEFT,
            ),
            registerWindow,
            DockSpotMemory(),
        )
        val root = state.layout.mainWindow.root!!
        assertFalse(root.holdsAnchor(WindowLocation.LEFT.anchor), "the placeholder should have been replaced")
        assertEquals(DockRegion.West, relativeRegion(root, DockableId("logons"), DockableId(MAIN_WINDOW_NAME)))
        // ...and the dragged window is still where the user put it.
        assertEquals(DockRegion.East, relativeRegion(root, thoughtsId, DockableId(MAIN_WINDOW_NAME)))
    }

    @Test
    fun aWindowOpenAheadOfItsAnnouncementCenters() {
        // A window can be docked before its info arrives (a restored one, or a stream the game has
        // not described yet). It gets the same fallback an unplaced window does, so it never lands
        // somewhere the announcement then has to correct.
        val pending =
            OpenGameWindow(
                WindowUiState(
                    name = "uberbar",
                    windowInfo = mutableStateOf(null),
                    style = warlockfe.warlock3.compose.util.SAFE_DEFAULT_STYLE,
                    data = null,
                ),
            )
        assertEquals(WindowLocation.CENTER, pending.location)
    }

    @Test
    fun theCenterBandFillsItsAnchorAboveMain() {
        val state = newState()
        val windows =
            openWindows(
                MAIN_WINDOW_NAME to WindowLocation.CENTER,
                "room" to WindowLocation.CENTER,
            )
        val placement =
            defaultPlacement(
                name = "room",
                location = WindowLocation.CENTER,
                layout = state.layout,
                openWindows = windows,
            )
        assertEquals(DockTarget.Anchor(WindowLocation.CENTER.anchor), placement.target)
        // Which is where the band was declared: above the main text window.
        reconcile(state, windows, register(state), DockSpotMemory())
        assertEquals(
            DockRegion.North,
            relativeRegion(state.layout.mainWindow.root!!, DockableId("room"), DockableId(MAIN_WINDOW_NAME)),
        )
    }

    @Test
    fun movedWindowStopsAttractingItsOldDockMates() {
        val state = newState()
        val registerWindow = register(state)
        val mainId = DockableId(MAIN_WINDOW_NAME)
        reconcile(
            state,
            openWindows(
                MAIN_WINDOW_NAME to WindowLocation.CENTER,
                "room" to WindowLocation.CENTER,
            ),
            registerWindow,
            DockSpotMemory(),
        )
        val roomId = DockableId("room")
        assertEquals(DockRegion.North, relativeRegion(state.layout.mainWindow.root!!, roomId, mainId))

        // The user drags the top-seeded window below main.
        state.dock(roomId, DockTarget.OnDockable(mainId), DockRegion.South)
        assertEquals(DockRegion.South, relativeRegion(state.layout.mainWindow.root!!, roomId, mainId))

        // The next center window must open a fresh band north of main, not chase the moved
        // window to the bottom.
        reconcile(
            state,
            openWindows(
                MAIN_WINDOW_NAME to WindowLocation.CENTER,
                "room" to WindowLocation.CENTER,
                "atmospherics" to WindowLocation.CENTER,
            ),
            registerWindow,
            DockSpotMemory(),
        )
        assertEquals(
            DockRegion.North,
            relativeRegion(state.layout.mainWindow.root!!, DockableId("atmospherics"), mainId),
        )
    }

    @Test
    fun rightColumnOpensAtTheRootRightOfEverything() {
        val state = newState()
        val registerWindow = register(state)
        val mainId = DockableId(MAIN_WINDOW_NAME)
        // A center band exists; the right column must still open outside it, not inside the
        // center column.
        reconcile(
            state,
            openWindows(
                MAIN_WINDOW_NAME to WindowLocation.CENTER,
                "room" to WindowLocation.CENTER,
            ),
            registerWindow,
            DockSpotMemory(),
        )
        val windows =
            openWindows(
                MAIN_WINDOW_NAME to WindowLocation.CENTER,
                "room" to WindowLocation.CENTER,
                "inv" to WindowLocation.RIGHT,
            )
        val placement =
            defaultPlacement(
                name = "inv",
                location = WindowLocation.RIGHT,
                layout = state.layout,
                openWindows = windows,
            )
        assertEquals(DockTarget.Anchor(WindowLocation.RIGHT.anchor), placement.target)
        reconcile(state, windows, registerWindow, DockSpotMemory())
        val tree = state.layout.mainWindow.root!!
        // Right of the main window and of the center band alike.
        assertEquals(DockRegion.East, relativeRegion(tree, DockableId("inv"), mainId))
        assertEquals(DockRegion.East, relativeRegion(tree, DockableId("inv"), DockableId("room")))
        // The next right window stacks below it rather than opening a second column.
        val second =
            defaultPlacement(
                name = "combat",
                location = WindowLocation.RIGHT,
                layout = state.layout,
                openWindows =
                    openWindows(
                        MAIN_WINDOW_NAME to WindowLocation.CENTER,
                        "room" to WindowLocation.CENTER,
                        "inv" to WindowLocation.RIGHT,
                        "combat" to WindowLocation.RIGHT,
                    ),
            )
        assertEquals(DockRegion.South, second.region)
        registerWindow("combat", WindowLocation.RIGHT.anchor)
        state.dock(DockableId("combat"), second.target, second.region, second.proportion)
        assertEquals(
            DockRegion.South,
            relativeRegion(state.layout.mainWindow.root!!, DockableId("combat"), DockableId("inv")),
            "the second right-column window stacks below the first",
        )
    }

    @Test
    fun aDeclaredEmptyAreaWinsOverADraggedInNeighbour() {
        val state = newState()
        val registerWindow = register(state)
        val mainId = DockableId(MAIN_WINDOW_NAME)
        reconcile(
            state,
            openWindows(
                MAIN_WINDOW_NAME to WindowLocation.CENTER,
                "inv" to WindowLocation.RIGHT,
            ),
            registerWindow,
            DockSpotMemory(),
        )
        // The user drags the right-seeded window above main. The centre area is declared and
        // still empty, so the next centre window fills it rather than joining the dragged-in
        // window - the area the user has is the one the layout named, not wherever a window
        // happens to have been dropped.
        state.dock(DockableId("inv"), DockTarget.OnDockable(mainId), DockRegion.North)
        val windows =
            openWindows(
                MAIN_WINDOW_NAME to WindowLocation.CENTER,
                "inv" to WindowLocation.RIGHT,
                "room" to WindowLocation.CENTER,
            )
        val placement =
            defaultPlacement(
                name = "room",
                location = WindowLocation.CENTER,
                layout = state.layout,
                openWindows = windows,
            )
        assertEquals(DockTarget.Anchor(WindowLocation.CENTER.anchor), placement.target)

        // Once the area has something in it, the next one stacks onto that, wherever the user
        // has since moved it.
        reconcile(state, windows, registerWindow, DockSpotMemory())
        val next =
            defaultPlacement(
                name = "atmospherics",
                location = WindowLocation.CENTER,
                layout = state.layout,
                openWindows =
                    openWindows(
                        MAIN_WINDOW_NAME to WindowLocation.CENTER,
                        "inv" to WindowLocation.RIGHT,
                        "room" to WindowLocation.CENTER,
                        "atmospherics" to WindowLocation.CENTER,
                    ),
            )
        assertEquals(DockRegion.East, next.region)
    }

    // The arrangement a session saves: the game's defaults, then the user drags room out of the
    // band above main and down into the left column. Returns the layout JSON.
    private fun savedArrangement(announced: Map<String, OpenGameWindow>): String {
        val state = newState()
        val registerWindow = register(state)
        reconcile(state, announced, registerWindow, DockSpotMemory())
        state.dock(DockableId("room"), DockTarget.OnDockable(DockableId("thoughts")), DockRegion.South)
        reconcile(state, announced, registerWindow, DockSpotMemory())
        assertEquals(
            WindowLocation.LEFT.anchor,
            currentAnchorOf(state.layout.mainWindow.root!!, "room"),
            "precondition: the user's arrangement puts room in the left column",
        )
        return DockingPersistence.encode(state.captureLayout())
    }

    private val announced =
        openWindows(
            MAIN_WINDOW_NAME to WindowLocation.CENTER,
            "thoughts" to WindowLocation.LEFT,
            "room" to WindowLocation.CENTER,
        )

    private fun anchorOfRoom(state: DockState): AnchorId? = currentAnchorOf(state.layout.mainWindow.root!!, "room")

    @Test
    fun aRestoreAppliedAgainstTheRestoredWindowsKeepsTheArrangement() {
        val state = newState()
        applyRestoredLayout(state, savedArrangement(announced), announced, register(state), DockSpotMemory())
        assertEquals(
            WindowLocation.LEFT.anchor,
            anchorOfRoom(state),
            "room should come back in the left column the user dragged it to",
        )
    }

    // Why rememberGameDockState waits on GameViewModel.awaitWindowsRestored() before it applies a
    // restore: reconcile cannot tell a window the user closed from one the view model has not
    // restored yet, so applying the arrangement against a list that is still empty undocks the
    // whole thing - and the debounced save writes the result over it a second later, which is what
    // users saw as the layout never being saved. Pinned so the gate is not removed as redundant.
    @Test
    fun aRestoreAppliedBeforeTheWindowsAreRestoredLosesTheArrangement() {
        val state = newState()
        val onlyMain = openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER)
        applyRestoredLayout(state, savedArrangement(announced), onlyMain, register(state), DockSpotMemory())
        // The windows arrive a moment later and fall back to their game-announced spots.
        reconcile(state, announced, register(state), DockSpotMemory())
        assertEquals(
            WindowLocation.CENTER.anchor,
            anchorOfRoom(state),
            "without the gate, room falls back to the location the game announced",
        )
    }

    @Test
    fun anUnreadableSavedLayoutFallsBackToTheDefaults() {
        val state = newState()
        applyRestoredLayout(state, "{not json", announced, register(state), DockSpotMemory())
        // The areas are still there and every window is docked, rather than the connect failing.
        announced.keys.forEach { name ->
            assertTrue(state.isOpen(DockableId(name)), "$name should be docked")
        }
        assertEquals(WindowLocation.CENTER.anchor, anchorOfRoom(state))
    }

    @Test
    fun aCharacterWithNoSavedLayoutGetsTheAnnouncedSpots() {
        val state = newState()
        applyRestoredLayout(state, null, announced, register(state), DockSpotMemory())
        assertEquals(WindowLocation.LEFT.anchor, currentAnchorOf(state.layout.mainWindow.root!!, "thoughts"))
        assertEquals(WindowLocation.CENTER.anchor, anchorOfRoom(state))
    }

    // ----- Detached windows -----

    // Every detaching test below is desktop-only behaviour. On a platform with no OS windows to
    // detach into the capability is off, the menu item is never offered, and these would be
    // asserting that nothing happens - which the merge test at the bottom covers instead.
    private fun assumeFloatingWindows(): Boolean = platformDockCapabilities.floatingWindows

    // The game asks for a window of its own with location='detach', and the real client gives it
    // one. Before windows could be detached at all this was docked into the band with everything
    // else; now the announcement is honoured.
    @Test
    fun aWindowAnnouncedDetachedOpensInItsOwnWindow() {
        if (!assumeFloatingWindows()) return
        val state = newState()
        reconcile(
            state,
            openWindows(
                MAIN_WINDOW_NAME to WindowLocation.CENTER,
                "thoughts" to WindowLocation.LEFT,
                "charsheet" to WindowLocation.DETACHED,
            ),
            register(state),
            DockSpotMemory(),
        )

        assertTrue(isDetached(state, "charsheet"), "a detached announcement should open detached")
        assertFalse(
            state.layout.mainWindow.root!!
                .containsDockable(DockableId("charsheet")),
            "and should not also be sitting in the main window",
        )
        assertFalse(isDetached(state, "thoughts"), "the windows announced for an area still dock")
    }

    // Only the default. Once the character has an arrangement, reconcile places nothing that is
    // already in the layout, so a detached window they docked stays docked across a reconnect.
    @Test
    fun aDetachedWindowTheUserHasDockedStaysDocked() {
        if (!assumeFloatingWindows()) return
        val state = newState()
        val registerWindow = register(state)
        val windows =
            openWindows(
                MAIN_WINDOW_NAME to WindowLocation.CENTER,
                "charsheet" to WindowLocation.DETACHED,
            )
        reconcile(state, windows, registerWindow, DockSpotMemory())
        // The user reattaches it, then the layout is saved and restored on the next connect.
        redockIntoMainWindow(state, windows.getValue("charsheet"), windows)
        val saved = DockingPersistence.encode(state.captureLayout())

        val next = newState()
        applyRestoredLayout(next, saved, windows, register(next), DockSpotMemory())
        assertFalse(isDetached(next, "charsheet"), "the arrangement wins over the announcement")
        assertTrue(next.isOpen(DockableId("charsheet")))
    }

    @Test
    fun theMainWindowCannotBeDetached() {
        val state = newState()
        reconcile(state, announced, register(state), DockSpotMemory())
        assertFalse(
            state.canFloat(DockableId(MAIN_WINDOW_NAME)),
            "main is the fixed point the areas are measured against, so it must stay put",
        )
    }

    @Test
    fun detachingMovesAWindowOutOfTheMainWindow() {
        if (!assumeFloatingWindows()) return
        val state = newState()
        reconcile(state, announced, register(state), DockSpotMemory())
        detachWindow(state, "room")

        assertTrue(isDetached(state, "room"), "room should be in a window of its own")
        assertTrue(state.isOpen(DockableId("room")), "detaching must not close the window")
        assertEquals(1, state.layout.floatingWindows.size)
        assertFalse(
            state.layout.mainWindow.root!!
                .containsDockable(DockableId("room")),
            "a detached window is no longer in the main window's tree",
        )
        assertFalse(isDetached(state, "thoughts"), "the windows left behind stay docked")
    }

    // The area a detached window came from is held open by a placeholder, exactly as when the user
    // closes the last window in it - so the column does not collapse and the window has somewhere
    // to land when it comes back.
    @Test
    fun detachingTheLastWindowOfAnAreaLeavesItsSlotOpen() {
        if (!assumeFloatingWindows()) return
        val state = newState()
        reconcile(state, announced, register(state), DockSpotMemory())
        detachWindow(state, "thoughts")
        assertTrue(
            state.layout.mainWindow.root!!
                .holdsAnchor(WindowLocation.LEFT.anchor),
            "the left column should still be there for the window to come back to",
        )
    }

    @Test
    fun reattachingPutsTheWindowBackInItsArea() {
        if (!assumeFloatingWindows()) return
        val state = newState()
        reconcile(state, announced, register(state), DockSpotMemory())
        detachWindow(state, "thoughts")
        redockIntoMainWindow(state, announced.getValue("thoughts"), announced)

        assertFalse(isDetached(state, "thoughts"))
        assertTrue(state.layout.floatingWindows.isEmpty(), "the emptied window should be gone")
        assertEquals(
            WindowLocation.LEFT.anchor,
            currentAnchorOf(state.layout.mainWindow.root!!, "thoughts"),
            "thoughts should come back to the left column it was announced for",
        )
    }

    // reconcile docks anything the view model has open that the layout does not, and a detached
    // window is docked - just not in the main window. Getting this wrong would drag every detached
    // window home on the next open, close, or drop.
    @Test
    fun reconcileLeavesADetachedWindowWhereItIs() {
        if (!assumeFloatingWindows()) return
        val state = newState()
        val registerWindow = register(state)
        reconcile(state, announced, registerWindow, DockSpotMemory())
        detachWindow(state, "room")
        val detached = state.layout

        reconcile(state, announced, registerWindow, DockSpotMemory())
        assertEquals(detached, state.layout, "a reconcile pass should not reel a detached window back in")
    }

    // A window the game closes while it is detached is undocked like any other, and takes its empty
    // window with it rather than leaving an empty frame on screen.
    @Test
    fun closingADetachedWindowInTheGameTakesTheWindowWithIt() {
        if (!assumeFloatingWindows()) return
        val state = newState()
        val registerWindow = register(state)
        reconcile(state, announced, registerWindow, DockSpotMemory())
        detachWindow(state, "room")

        reconcile(
            state,
            openWindows(
                MAIN_WINDOW_NAME to WindowLocation.CENTER,
                "thoughts" to WindowLocation.LEFT,
            ),
            registerWindow,
            DockSpotMemory(),
        )
        assertFalse(state.isOpen(DockableId("room")))
        assertTrue(state.layout.floatingWindows.isEmpty())
    }

    @Test
    fun aDetachedArrangementSurvivesASaveAndRestore() {
        if (!assumeFloatingWindows()) return
        val saving = newState()
        reconcile(saving, announced, register(saving), DockSpotMemory())
        detachWindow(saving, "room")
        val saved = DockingPersistence.encode(saving.captureLayout())

        val state = newState()
        applyRestoredLayout(state, saved, announced, register(state), DockSpotMemory())
        assertTrue(isDetached(state, "room"), "room should come back detached")
        assertTrue(state.isOpen(DockableId("thoughts")), "the docked windows come back too")
    }

    // The restore's own reconcile opens an unnamed detached window, so its placement must not look like a user edit that replaces.
    @Test
    fun aPlacementOfADetachedPaneTheRestoreOpenedIsNotAUserEdit() {
        if (!assumeFloatingWindows()) return
        val state = newState()
        val windows =
            openWindows(
                MAIN_WINDOW_NAME to WindowLocation.CENTER,
                "thoughts" to WindowLocation.LEFT,
                "room" to WindowLocation.CENTER,
                "equipment" to WindowLocation.DETACHED,
            )
        // A stored arrangement that does not name equipment, so the restore opens it detached.
        val saved =
            DockingPersistence.encode(newState().also { reconcile(it, announced, register(it), DockSpotMemory()) }.captureLayout())
        val session = GameDockSession().apply { this.state = state }
        // Production's restore pass, without the fallback reconcile: the placement cannot pass on a registration a later pass made.
        assertTrue(session.restoreArrangement(state, saved, windows, register(state)))
        val detached = assertNotNull(state.layout.floatingWindows.singleOrNull())
        assertNull(detached.bounds, "the restore must leave the platform to place the new pane")

        // The platform places the OS window; nothing else ran in between.
        state.setWindowBounds(detached.id, WindowBounds(40f, 50f, 520f, 400f))
        assertFalse(
            session.hasUserEditSinceBaseline(state.captureLayout()),
            "the first placement of a pane the restore opened must not look like a user edit",
        )

        // A real move still is one, so the assertion above is not passing merely because the restore recorded no baseline at all.
        state.dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.North)
        assertTrue(
            session.hasUserEditSinceBaseline(state.captureLayout()),
            "the restore must have recorded the baseline the placement was measured against",
        )
    }

    /** A platform placement made while a replacing write is suspended must stay in the baseline that write confirms. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aPlacementDuringAReplacingWriteStaysInTheBaseline() =
        runTest {
            if (!assumeFloatingWindows()) return@runTest
            val state = newState()
            val session = GameDockSession().apply { this.state = state }
            val windows = announced + openWindows("equipment" to WindowLocation.DETACHED)
            // The restore opens a pane storage does not name, so the platform, not the user, places it.
            assertTrue(session.restoreArrangement(state, savedArrangement(announced), windows, register(state)))
            val detached = assertNotNull(state.layout.floatingWindows.singleOrNull())
            state.dock(DockableId("room"), DockTarget.Root(), DockRegion.North)
            session.noteLiveLayout(state.captureLayout())
            val writing = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val replacing: suspend (String) -> Boolean = {
                writing.complete(Unit)
                release.await()
                true
            }
            backgroundScope.launch { session.flushPendingArrangement(replacing, { true }, acceptConditional) }
            testScheduler.runCurrent()
            assertTrue(writing.isCompleted, "the flush must be suspended in its replacing write")
            // The platform places the pane while the write is in flight: the dock's observer absorbs those bounds into the baseline.
            state.setWindowBounds(detached.id, WindowBounds(40f, 50f, 520f, 400f))
            session.noteLiveLayout(state.captureLayout())
            release.complete(Unit)
            testScheduler.runCurrent()
            assertFalse(session.hasUserEdit, "the write must retire the move it stored")
            // The game's next pass compares against the arrangement storage now holds, placement included.
            session.programmaticLayout {
                state.setSplitProportion((state.layout.mainWindow.root as DockNode.Split).id, 0.6f)
            }
            assertFalse(session.hasUserEdit, "the placement must not become an edit the next game change replaces with")
        }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun anUndoneResizeDoesNotAuthoriseALaterAutomaticChange() =
        runTest {
            val (state, session, _) = openSession()
            session.markProgrammaticLayout()
            var stored: String? = null
            var writes = 0
            val release = CompletableDeferred<Unit>()
            val gated =
                replacing { value ->
                    writes++
                    release.await().also { stored = value }
                }
            backgroundScope.launch { session.saveArrangement(gated, { true }, ifMatches({ stored }, { stored = it })) }
            testScheduler.runCurrent()
            state.setSplitProportion((state.layout.mainWindow.root as DockNode.Split).id, 0.4f)
            advancePastDebounce()
            assertEquals(1, writes, "the resize must have started its replacing write")
            // While it is suspended, resize B and undo back to A through the live dock.
            state.setSplitProportion((state.layout.mainWindow.root as DockNode.Split).id, 0.6f)
            Snapshot.sendApplyNotifications()
            testScheduler.runCurrent()
            state.setSplitProportion((state.layout.mainWindow.root as DockNode.Split).id, 0.4f)
            Snapshot.sendApplyNotifications()
            testScheduler.runCurrent()
            release.complete(Unit)
            advancePastDebounce()
            assertEquals(1, writes, "the undo's capture must not write again")
            assertFalse(session.hasUserEdit, "the capture storage holds must retire that edit")
            val other = savedArrangement(announced).also { stored = it }
            session.programmaticLayout { state.dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.North) }
            advancePastDebounce()
            assertEquals(other, stored, "the game change must leave the other tab's arrangement in place")
        }

    /** A header close latches a move already made before it records the new baseline, so its own flush saves the move. */
    @Test
    fun aHeaderCloseLatchesAMoveAlreadyMade() {
        val state = newState()
        val session = GameDockSession().apply { this.state = state }
        reconcile(
            state,
            openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER, "thoughts" to WindowLocation.RIGHT, "logons" to WindowLocation.LEFT),
            register(state),
            session.spots,
        )
        session.markProgrammaticLayout()
        state.dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.North)
        assertFalse(session.hasUserEdit, "the fixture must reach the close without anything else latching the move")
        session.recordUserClose(state, "logons")
        assertTrue(session.hasUserEdit, "the header close must latch the move already made")
    }

    // The same saved layout opened where there are no OS windows to put a detached window in: its
    // contents are grafted into the main window rather than dropped, so a character who detaches on
    // the desktop does not lose the window on their phone.
    @Test
    fun aDetachedArrangementMergesWhereThereAreNoFloatingWindows() {
        if (!assumeFloatingWindows()) return
        val saving = newState()
        reconcile(saving, announced, register(saving), DockSpotMemory())
        detachWindow(saving, "room")
        val persisted = DockingPersistence.decode(DockingPersistence.encode(saving.captureLayout()))

        val state = newState()
        state.restoreLayout(persisted, mergeFloatingWindows = true)
        assertTrue(state.layout.floatingWindows.isEmpty())
        assertTrue(
            state.layout.mainWindow.root!!
                .containsDockable(DockableId("room")),
            "room should be folded back into the main window rather than lost",
        )
    }

    // --- Remembering where a closed window was ---

    // Top to bottom down the column, which is what "where it was" means for a stacked area.
    private fun orderedDockables(node: DockNode): List<String> =
        when (node) {
            is DockNode.Leaf -> listOf(node.dockableId.value)
            is DockNode.Tabs -> node.tabs.map { it.dockableId.value }
            is DockNode.Anchor -> emptyList()
            is DockNode.Split -> orderedDockables(node.first) + orderedDockables(node.second)
        }

    private fun order(state: DockState): List<String> = orderedDockables(state.layout.mainWindow.root!!)

    private fun column() =
        openWindows(
            MAIN_WINDOW_NAME to WindowLocation.CENTER,
            "thoughts" to WindowLocation.LEFT,
            "logons" to WindowLocation.LEFT,
            "deaths" to WindowLocation.LEFT,
        )

    // The point of the whole thing: close a window out of the middle of an arranged column, reopen
    // it, and it is back between the same two windows at the same size.
    @Test
    fun aReopenedWindowGoesBackWhereItWas() {
        val state = newState()
        val registerWindow = register(state)
        val spots = DockSpotMemory()
        reconcile(state, column(), registerWindow, spots)
        val orderBefore = order(state)
        val sizesBefore = shares(state.layout.mainWindow.root!!)

        reconcile(state, column().filterKeys { it != "logons" }, registerWindow, spots)
        reconcile(state, column(), registerWindow, spots)

        assertEquals(orderBefore, order(state))
        val after = shares(state.layout.mainWindow.root!!)
        listOf("thoughts", "logons", "deaths").forEach { name ->
            val id = DockableId(name)
            assertEquals(sizesBefore[id]!!, after[id]!!, absoluteTolerance = 0.02f, message = "$name resized")
        }
    }

    // Pins that the test above is testing something: with no memory carried across the calls, the
    // reopened window is placed by its announced area and comes back at the end of the column.
    @Test
    fun withoutTheMemoryAReopenedWindowIsPlacedByItsAnnouncedArea() {
        val state = newState()
        val registerWindow = register(state)
        reconcile(state, column(), registerWindow, DockSpotMemory())
        val orderBefore = order(state)

        reconcile(state, column().filterKeys { it != "thoughts" }, registerWindow, DockSpotMemory())
        reconcile(state, column(), registerWindow, DockSpotMemory())

        assertNotEquals(orderBefore, order(state))
    }

    // Everything it sat beside has closed too, so there is nothing left to be next to. It should
    // fall back to its announced area rather than throwing or landing somewhere arbitrary.
    @Test
    fun aWindowWhoseNeighboursAllClosedFallsBackToItsAnnouncedArea() {
        val state = newState()
        val registerWindow = register(state)
        val spots = DockSpotMemory()
        val announced =
            openWindows(
                MAIN_WINDOW_NAME to WindowLocation.CENTER,
                "thoughts" to WindowLocation.LEFT,
                "logons" to WindowLocation.LEFT,
            )
        reconcile(state, announced, registerWindow, spots)

        reconcile(state, openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER), registerWindow, spots)
        reconcile(state, announced, registerWindow, spots)

        // The announced-area arrangement, not merely the same three names in some order.
        val fresh = newState()
        reconcile(fresh, announced, register(fresh), DockSpotMemory())
        assertEquals(order(fresh), order(state))
    }

    // A spot is spent by the reopen that uses it, so a window moved afterwards is not yanked back to
    // a stale one the next time it is closed and opened.
    @Test
    fun aSpotIsNotReusedAfterItHasBeenSpent() {
        val spots = DockSpotMemory()
        spots.remember("thoughts", RememberedSpot(listOf("logons"), DockRegion.South, 0.5f))

        assertNotNull(spots.spend("thoughts"))
        assertNull(spots.spend("thoughts"))
    }

    @Test
    fun aWindowThatIsNotDockedHasNoSpotToRemember() {
        assertNull(rememberedSpotOf(newState(), "never-docked"))
    }

    // --- Spots surviving a restart ---

    // The point of persisting: close a window, quit, come back, reopen it, and it is still where it
    // was. The second session is a fresh DockState and a fresh memory, restored from what was saved.
    @Test
    fun aSpotSurvivesIntoTheNextSession() {
        val first = newState()
        val firstSpots = DockSpotMemory()
        reconcile(first, column(), register(first), firstSpots)
        val orderBefore = order(first)
        reconcile(first, column().filterKeys { it != "logons" }, register(first), firstSpots)
        val savedLayout = DockingPersistence.encode(first.captureLayout())
        val savedSpots = firstSpots.encode()

        val next = newState()
        val nextSpots = DockSpotMemory()
        nextSpots.restore(savedSpots)
        applyRestoredLayout(next, savedLayout, column().filterKeys { it != "logons" }, register(next), nextSpots)
        reconcile(next, column(), register(next), nextSpots)

        assertEquals(orderBefore, order(next))
    }

    @Test
    fun spotsSurviveTheirOwnRoundTrip() {
        val spots = DockSpotMemory()
        spots.remember("thoughts", RememberedSpot(listOf("logons", "deaths"), DockRegion.South, 0.25f))
        spots.remember(
            "room",
            RememberedSpot(emptyList(), DockRegion.Center, 0.5f, detached = true, bounds = WindowBounds(1f, 2f, 3f, 4f)),
        )

        val restored = DockSpotMemory().apply { restore(spots.encode()) }

        assertEquals(RememberedSpot(listOf("logons", "deaths"), DockRegion.South, 0.25f), restored.spend("thoughts"))
        assertEquals(
            RememberedSpot(emptyList(), DockRegion.Center, 0.5f, detached = true, bounds = WindowBounds(1f, 2f, 3f, 4f)),
            restored.spend("room"),
        )
    }

    // A character whose saved spots are unreadable loses the saved ones, and nothing else: whatever
    // this session has already recorded stays.
    @Test
    fun unreadableSpotsAreDiscardedWithoutDisturbingThisSession() {
        val spots = DockSpotMemory()
        spots.remember("thoughts", RememberedSpot(listOf("logons"), DockRegion.South, 0.5f))

        spots.restore("{not json")

        assertEquals(RememberedSpot(listOf("logons"), DockRegion.South, 0.5f), spots.spend("thoughts"))
    }

    // A window closed while the character was still being identified: the restore that follows must
    // not wipe the spot just recorded for it.
    @Test
    fun aSpotRecordedBeforeTheRestoreSurvivesIt() {
        val spots = DockSpotMemory()
        spots.remember("thoughts", RememberedSpot(listOf("deaths"), DockRegion.North, 0.4f))

        spots.restore("""{"thoughts":{"siblings":["logons"],"region":"South","proportion":0.9}}""")

        assertEquals(RememberedSpot(listOf("deaths"), DockRegion.North, 0.4f), spots.spend("thoughts"))
    }

    // A field written by a later build must cost at most its own spot, and preferably nothing.
    @Test
    fun anUnknownFieldDoesNotDiscardTheSpot() {
        val spots = DockSpotMemory()

        spots.restore("""{"logons":{"siblings":["deaths"],"region":"South","proportion":0.25,"futureField":7}}""")

        assertEquals(RememberedSpot(listOf("deaths"), DockRegion.South, 0.25f), spots.spend("logons"))
    }

    // One unreadable entry must not take the readable ones with it.
    @Test
    fun oneUnreadableEntryDoesNotTakeTheOthers() {
        val spots = DockSpotMemory()

        spots.restore(
            """{"thoughts":{"region":12345,"proportion":"nonsense"},""" +
                """"logons":{"siblings":["deaths"],"region":"South","proportion":0.25}}""",
        )

        assertNull(spots.spend("thoughts"))
        assertEquals(RememberedSpot(listOf("deaths"), DockRegion.South, 0.25f), spots.spend("logons"))
    }

    // "Nothing worth recording now" is not "forget what we knew".
    @Test
    fun rememberingNothingKeepsWhatWasAlreadyKnown() {
        val spots = DockSpotMemory()
        spots.remember("thoughts", RememberedSpot(listOf("logons"), DockRegion.South, 0.5f))

        spots.remember("thoughts", null)

        assertEquals(RememberedSpot(listOf("logons"), DockRegion.South, 0.5f), spots.spend("thoughts"))
    }

    // The debounced save runs a second after a close, when the window it was for is neither open
    // (the view model dropped it) nor docked (reconcile undocked it). Bounding the map by liveness
    // therefore deleted the spot of the very window just closed - every close a user might undo.
    @Test
    fun aJustClosedWindowKeepsItsSpotThroughASave() {
        val state = newState()
        val registerWindow = register(state)
        val spots = DockSpotMemory()
        reconcile(state, column(), registerWindow, spots)

        reconcile(state, column().filterKeys { it != "logons" }, registerWindow, spots)
        // The debounced collector's own save step, on a layout that no longer mentions the window.
        val encoded = dockSpotsToSave(spots)
        assertFalse(state.isOpen(DockableId("logons")), "the window under test has to actually be gone")

        assertNotNull(spots.peek("logons"), "the spot was dropped before it could be used")
        assertTrue(encoded?.contains("logons") == true, "the spot was not saved")
    }

    // The whole cycle a user actually performs: close, let the save run, then reopen.
    @Test
    fun aWindowReopenedAfterASaveStillGoesBackWhereItWas() {
        val state = newState()
        val registerWindow = register(state)
        val spots = DockSpotMemory()
        reconcile(state, column(), registerWindow, spots)
        val orderBefore = order(state)

        reconcile(state, column().filterKeys { it != "logons" }, registerWindow, spots)
        dockSpotsToSave(spots)
        reconcile(state, column(), registerWindow, spots)

        assertEquals(orderBefore, order(state))
    }

    // Bounded by count, so a client running for years cannot grow the blob forever.
    @Test
    fun theOldestSpotsAreForgottenOnceThereAreTooMany() {
        val spots = DockSpotMemory()
        repeat(200) { spots.remember("window$it", RememberedSpot(listOf("other"), DockRegion.South, 0.5f)) }

        assertNull(spots.peek("window0"), "the oldest should have been dropped")
        assertNotNull(spots.peek("window199"), "the newest must survive")
    }

    // Only a real change is worth a database write; drags and resizes move the layout but no spot.
    @Test
    fun encodingIsOnlyAskedForWhenSomethingMoved() {
        val spots = DockSpotMemory()
        spots.remember("thoughts", RememberedSpot(listOf("logons"), DockRegion.South, 0.5f))
        assertTrue(spots.isDirty())

        spots.encode()

        assertFalse(spots.isDirty())
        spots.remember("thoughts", RememberedSpot(listOf("logons"), DockRegion.South, 0.5f))
        assertFalse(spots.isDirty(), "re-recording an identical spot is not a change")
    }

    @Test
    fun noSavedSpotsIsNotAnError() {
        val spots = DockSpotMemory()
        spots.restore(null)
        spots.restore("")
        assertNull(spots.spend("thoughts"))
    }

    // A region name this build does not know (an older client reading a newer save) drops that one
    // spot rather than the whole set.
    @Test
    fun anUnknownRegionDropsOnlyItsOwnSpot() {
        val spots = DockSpotMemory()

        spots.restore(
            """{"thoughts":{"region":"Sideways","proportion":0.5},""" +
                """"logons":{"siblings":["deaths"],"region":"South","proportion":0.25}}""",
        )

        assertNull(spots.spend("thoughts"))
        assertEquals(RememberedSpot(listOf("deaths"), DockRegion.South, 0.25f), spots.spend("logons"))
    }

    // Closing two windows at once and reopening them both. Reported by review: the capture loop ran
    // against a tree earlier iterations had already changed, and a spot was spent even when it could
    // not be used, so both windows lost their places for good.
    @Test
    fun twoWindowsClosedTogetherBothComeBack() {
        val state = newState()
        val registerWindow = register(state)
        val spots = DockSpotMemory()
        reconcile(state, column(), registerWindow, spots)
        val orderBefore = order(state)

        reconcile(state, column().filterKeys { it != "logons" && it != "deaths" }, registerWindow, spots)
        reconcile(state, column(), registerWindow, spots)

        assertEquals(orderBefore, order(state))
    }

    // --- The three the first review round left open ---

    // A window that was the first of a strip came back last, because docking Center appends.
    @Test
    fun aTabbedWindowRejoinsTheStripAtItsOwnIndex() {
        val state = newState()
        val registerWindow = register(state)
        val spots = DockSpotMemory()
        val windows =
            openWindows(
                MAIN_WINDOW_NAME to WindowLocation.CENTER,
                "thoughts" to WindowLocation.LEFT,
                "logons" to WindowLocation.LEFT,
                "deaths" to WindowLocation.LEFT,
            )
        reconcile(state, windows, registerWindow, spots)
        // Gather the three into one strip, so "thoughts" is the first of three tabs.
        state.dock(DockableId("logons"), DockTarget.OnDockable(DockableId("thoughts")), DockRegion.Center)
        state.dock(DockableId("deaths"), DockTarget.OnDockable(DockableId("thoughts")), DockRegion.Center)
        val stripBefore = tabOrder(state)
        assertEquals("thoughts", stripBefore.first())

        reconcile(state, windows.filterKeys { it != "thoughts" }, registerWindow, spots)
        reconcile(state, windows, registerWindow, spots)

        assertEquals(stripBefore, tabOrder(state))
    }

    private fun tabOrder(state: DockState): List<String> {
        fun find(node: DockNode): DockNode.Tabs? =
            when (node) {
                is DockNode.Tabs -> node
                is DockNode.Split -> find(node.first) ?: find(node.second)
                else -> null
            }
        return find(state.layout.mainWindow.root!!)?.tabs?.map { it.dockableId.value } ?: emptyList()
    }

    // A window whose sibling was a subtree of two, one of which has since closed. Review round one
    // read this as a bug - the old proportion applied to a smaller thing - but the space the closed
    // window had was already handed to the ones remaining, so the survivors fill the same extent the
    // group did and the old share of them is the size it had. Scaling to the survivors was tried, and
    // made the window grow instead. This pins the behaviour so it is not "fixed" again.
    @Test
    fun aWindowComesBackTheRightSizeWhenOnlySomeNeighboursSurvive() {
        val state = newState()
        val registerWindow = register(state)
        val spots = DockSpotMemory()
        reconcile(state, column(), registerWindow, spots)
        // deaths sits opposite the subtree holding thoughts and logons.
        val spot = rememberedSpotOf(state, "deaths")!!
        assertEquals(setOf("thoughts", "logons"), spot.siblings.toSet())

        reconcile(state, column().filterKeys { it != "deaths" }, registerWindow, spots)
        reconcile(state, column().filterKeys { it != "deaths" && it != "logons" }, registerWindow, spots)
        reconcile(state, column().filterKeys { it != "logons" }, registerWindow, spots)

        // Against the one surviving sibling, its share of that pair should still be the share it had
        // of the pair it left - a half of what it is now beside, not a quarter.
        val after = shares(state.layout.mainWindow.root!!)
        val deaths = after[DockableId("deaths")]!!
        val thoughts = after[DockableId("thoughts")]!!
        assertEquals(
            spot.proportion,
            deaths / (deaths + thoughts),
            absoluteTolerance = 0.02f,
            message = "deaths came back at ${deaths / (deaths + thoughts)} of its pair, having had ${spot.proportion}",
        )
    }

    @Test
    fun tabIndexAndSharesSurviveTheRoundTrip() {
        val spots = DockSpotMemory()
        val spot =
            RememberedSpot(
                siblings = listOf("logons", "deaths"),
                region = DockRegion.South,
                proportion = 0.25f,
                tabIndex = 2,
            )
        spots.remember("thoughts", spot)

        val restored = DockSpotMemory().apply { restore(spots.encode()) }

        assertEquals(spot, restored.spend("thoughts"))
    }

    @Test
    fun anUnchangedSetOfSpotsIsNotWorthASave() {
        val spots = DockSpotMemory()
        spots.remember("thoughts", RememberedSpot(listOf("logons"), DockRegion.South, 0.5f))

        assertNotNull(dockSpotsToSave(spots))
        assertNull(dockSpotsToSave(spots), "nothing moved, so there is nothing to write")
    }

    /** Two tabs both restore the same spots: only the one that moved something may write them on close, or the older copy undoes it. */
    @Test
    fun restoredSpotsAreNotWorthASave() {
        val saved =
            DockSpotMemory().apply {
                remember("thoughts", RememberedSpot(listOf("logons"), DockRegion.South, 0.5f))
            }

        val restored = DockSpotMemory().apply { restore(saved.encode()) }

        assertNotNull(restored.peek("thoughts"), "the restore must still have put the spot back")
        assertNull(dockSpotsToSave(restored), "restoring what storage holds is not a change to write")
    }

    /** A window closed before the character was identified keeps its spot and is still written. */
    @Test
    fun aSpotRecordedBeforeTheRestoreIsStillWorthASave() {
        val saved =
            DockSpotMemory().apply {
                remember("thoughts", RememberedSpot(listOf("logons"), DockRegion.South, 0.5f))
            }

        val spots =
            DockSpotMemory().apply {
                remember("room", RememberedSpot(listOf("logons"), DockRegion.East, 0.5f))
                restore(saved.encode())
            }

        val encoded = assertNotNull(dockSpotsToSave(spots), "the pre-restore spot must still be written")
        assertTrue(encoded.contains("room"))
        assertTrue(encoded.contains("thoughts"))
    }

    /** A full saved record goes behind this session's entries: it must not evict a just-recorded spot nor put back one already spent. */
    @Test
    fun aRestoreKeepsLiveSpotsAheadOfTheSavedCopy() {
        val saved =
            DockSpotMemory().apply {
                remember("gone", RememberedSpot(listOf("logons"), DockRegion.East, 0.5f))
                repeat(127) { remember("saved$it", RememberedSpot(listOf("logons"), DockRegion.South, 0.5f)) }
            }
        val spots =
            DockSpotMemory().apply {
                remember("gone", RememberedSpot(listOf("logons"), DockRegion.West, 0.5f))
                spend("gone")
                restore(saved.encode())
            }
        assertNull(spots.peek("gone"), "a spot spent before the restore must not come back from the saved copy")

        val full =
            DockSpotMemory().apply {
                repeat(128) { remember("full$it", RememberedSpot(listOf("logons"), DockRegion.South, 0.5f)) }
            }
        spots.remember("live", RememberedSpot(listOf("logons"), DockRegion.North, 0.5f))
        spots.restore(full.encode())

        assertNotNull(spots.peek("live"), "a full saved record must not evict a spot this session recorded")
    }

    /** An open that lands by default spends no spot, but its intent must be retired: a later game close and reopen would spend one
     * under it. */
    @Test
    fun aDefaultPlacedUserOpenLeavesNoIntentForTheGamesLaterReopen() {
        val state = newState()
        val spots = DockSpotMemory()
        var edits = 0
        val intent = DockUserIntent { edits++ }
        val base = openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER, "thoughts" to WindowLocation.LEFT)
        reconcile(state, base, register(state), spots)
        // The user opens a pane this session has no spot for: reconcile places it by default.
        intent.noteOpened("logons")
        reconcile(state, base + openWindows("logons" to WindowLocation.LEFT), register(state), spots, intent)
        // The game then closes it and reopens it at the spot that close remembered.
        reconcile(state, base, register(state), spots, intent)
        assertNotNull(spots.peek("logons"), "the game's close must record the pane's spot")
        reconcile(state, base + openWindows("logons" to WindowLocation.LEFT), register(state), spots, intent)
        assertNull(spots.peek("logons"), "the game's reopen must spend the remembered spot")
        assertEquals(0, edits, "only the user's own close and open may mark a spot change")
    }

    /** A close and reopen between passes leave the pane in place, so no pass docks it: the intent must still be retired, or the game's
     * later close and reopen spends that spot under the user's replacing write. */
    @Test
    fun aCoalescedCloseAndReopenLeavesNoIntentForTheGamesLaterCycle() {
        val state = newState()
        val spots = DockSpotMemory()
        var edits = 0
        val intent = DockUserIntent { edits++ }
        val base = openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER, "thoughts" to WindowLocation.LEFT)
        val withPane = base + openWindows("logons" to WindowLocation.LEFT)
        reconcile(state, withPane, register(state), spots)
        // The user closes and reopens the pane before the next pass: it never leaves the tree.
        intent.noteClosed("logons")
        intent.noteOpened("logons")
        reconcile(state, withPane, register(state), spots, intent)
        // The game then closes it and reopens it at the spot that close remembered.
        reconcile(state, base, register(state), spots, intent)
        assertNotNull(spots.peek("logons"), "the game's close must record the pane's spot")
        reconcile(state, withPane, register(state), spots, intent)
        assertNull(spots.peek("logons"), "the game's reopen must spend the remembered spot")
        assertEquals(0, edits, "the coalesced cycle must not leave intent for the game's reopen")
    }

    /** A save that did not land hands the change back, so the close flush writes it again. */
    @Test
    fun aFailedSaveMakesTheSpotsWorthWritingAgain() {
        val spots = DockSpotMemory()
        spots.remember("thoughts", RememberedSpot(listOf("logons"), DockRegion.South, 0.5f))

        assertNotNull(dockSpotsToSave(spots))
        spots.markDirty()

        assertNotNull(dockSpotsToSave(spots), "a failed save must leave the spots pending")
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aLateSaveKeepsTheNewerArrangementAndItsSpot() =
        runTest {
            val (state, session, open) = openSession()
            // What a real session has once its restore applied: later changes are the ones it owes.
            session.recordStoredLayout(DockingPersistence.encode(state.captureLayout()))
            var savedSpots: String? = null
            val release = CompletableDeferred<Unit>()
            backgroundScope.launch {
                session.saveArrangement({
                    release.await()
                    true
                }, {
                    savedSpots = it
                    true
                }, acceptConditional)
            }
            testScheduler.runCurrent()
            reconcile(state, open - "thoughts", register(state), session.spots)
            Snapshot.sendApplyNotifications()
            testScheduler.advanceTimeBy(1_001)
            // The tab records another spot while the older write is in flight, so this capture carries a newer set than it confirms.
            session.spots.remember("room", RememberedSpot(listOf("logons"), DockRegion.South, 0.5f))
            state.setSplitProportion((state.layout.mainWindow.root as DockNode.Split).id, 0.4f)
            Snapshot.sendApplyNotifications()
            testScheduler.runCurrent()
            release.complete(Unit)
            testScheduler.runCurrent()
            savedSpots = null
            assertTrue(session.hasPendingSave, "the older write must not clear the newer capture")
            session.flushPendingArrangement({ true }, {
                savedSpots = it
                true
            }, acceptConditional)
            val restored = DockSpotMemory().apply { restore(savedSpots) }
            assertNotNull(restored.peek("thoughts"))
            assertNotNull(restored.peek("room"), "a spot recorded during the older write must survive it")
        }

    /** A spot the tab's close records while its write is suspended must survive for the tab's own close. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aSpotCapturedWhileACloseWriteSuspendsIsNotClearedByIt() =
        runTest {
            val state = newState()
            val session = GameDockSession().apply { this.state = state }
            session.restoreFinished.complete(Unit)
            val open = openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER, "thoughts" to WindowLocation.LEFT)
            reconcile(state, open, register(state), session.spots)
            backgroundScope.launch { session.saveArrangement({ true }, { true }, acceptConditional) }
            testScheduler.runCurrent()
            val writing = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val suspendingWrite: suspend (String?, String) -> ConditionalWriteResult = { _, _ ->
                writing.complete(Unit)
                release.await()
                ConditionalWriteResult.Applied
            }
            backgroundScope.launch {
                // Either layout path - replacing or conditional - is the one that has to suspend here.
                session.flushPendingArrangement({ true }, { true }, suspendingWrite)
            }
            testScheduler.runCurrent()
            assertTrue(writing.isCompleted, "the close must be suspended in its write")
            reconcile(state, open - "thoughts", register(state), session.spots)
            Snapshot.sendApplyNotifications()
            testScheduler.runCurrent()
            release.complete(Unit)
            testScheduler.runCurrent()
            var savedSpots: String? = null
            assertTrue(session.hasPendingSave, "the capture the close did not write must survive it")
            session.flushPendingArrangement({ true }, {
                savedSpots = it
                true
            }, acceptConditional)
            assertNotNull(DockSpotMemory().apply { restore(savedSpots) }.peek("thoughts"))
        }

    /** A flush that began during the restore stays on its spots-only path even if restoration finishes while its spot read suspends. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aRestoreFinishingDuringTheSpotReadLeavesTheFallbackLayoutAlone() =
        runTest {
            val (state, session, open) = openSession()
            session.markProgrammaticLayout()
            // The user's close is recorded as their own replacing spot change, as a close flush does.
            session.noteUserWindowClosed("thoughts")
            session.programmaticLayout { session.applyPendingPaneCloses(state) }
            val reading = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var layoutWrites = 0
            var savedSpots: String? = null
            backgroundScope.launch {
                session.flushPendingArrangement(
                    {
                        layoutWrites += 1
                        true
                    },
                    {
                        savedSpots = it
                        true
                    },
                    acceptConditional,
                    loadSpots = {
                        reading.complete(Unit)
                        release.await()
                        DockSpotMemory().apply { remember("room", RememberedSpot(listOf("logons"), DockRegion.South, 0.5f)) }.encode()
                    },
                )
            }
            testScheduler.runCurrent()
            assertTrue(reading.isCompleted, "the flush must be suspended in its spot read")
            // Restoration finishes while the read is in flight; the flush captured its fallback layout before it.
            session.restoreFinished.complete(Unit)
            release.complete(Unit)
            testScheduler.runCurrent()
            assertEquals(0, layoutWrites, "the restore must keep the fallback arrangement out of storage")
            val restored = DockSpotMemory().apply { restore(savedSpots) }
            assertNotNull(restored.peek("thoughts"), "the closed pane's spot must be written")
            assertNotNull(restored.peek("room"), "the saved spot read during the flush must survive")
        }

    /** A failed spot read must not replace the saved record with the tab's partial map: the read is retried and cancellation propagates. */
    @Test
    fun aFailedSpotReadLeavesTheSavedSpotsAndThePendingClose() =
        runTest {
            val (state, session, open) = openSession()
            session.noteUserWindowClosed("thoughts")
            session.programmaticLayout { session.applyPendingPaneCloses(state) }
            var saved: String? =
                DockSpotMemory().apply { remember("room", RememberedSpot(listOf("logons"), DockRegion.South, 0.5f)) }.encode()
            val before = saved
            var spotWrites = 0
            val save =
                replacing {
                    spotWrites += 1
                    saved = it
                }
            session.flushPendingArrangement({ true }, save, acceptConditional, loadSpots = { throw IllegalStateException("unreachable") })
            assertFailsWith<CancellationException> {
                session.flushPendingArrangement({ true }, save, acceptConditional, loadSpots = { throw CancellationException("stop") })
            }
            assertEquals(before, saved, "a failed read must not replace the saved spots")
            assertEquals(0, spotWrites, "a failed read must not write the partial map")
            session.flushPendingArrangement({ true }, save, acceptConditional, loadSpots = { before })
            assertEquals(1, spotWrites, "the retry must write the close")
            val spots = DockSpotMemory().apply { restore(saved) }
            assertNotNull(spots.peek("thoughts"), "the pending close must survive the failed read")
            assertNotNull(spots.peek("room"), "the saved spot must survive the retry")
        }

    /** A restore whose spot read failed must not let a close replace the record it never returned: the read is retried first. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aFailedRestoreTimeSpotReadIsRetriedBeforeACloseReplacesIt() =
        runTest {
            val state = newState()
            val session = GameDockSession().apply { this.state = state }
            val open = openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER, "thoughts" to WindowLocation.LEFT)
            val reading = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var live = open
            // The restore's own spot read fails: the layout still restores, the record stays unknown.
            val restored =
                backgroundScope.async {
                    session.restoreFromStorage(
                        state,
                        { savedArrangement(announced) },
                        {
                            reading.complete(Unit)
                            release.await()
                            throw IllegalStateException("read failed")
                        },
                        { live },
                        register(state),
                    )
                }
            testScheduler.runCurrent()
            assertTrue(reading.isCompleted, "the restore must be suspended in its spot read")
            // A pane the view model restores opens while the read is in flight.
            live = open + openWindows("room" to WindowLocation.CENTER)
            release.complete(Unit)
            testScheduler.runCurrent()
            assertTrue(restored.await(), "the saved layout must have restored")
            assertEquals(
                WindowLocation.LEFT.anchor,
                anchorOfRoom(state),
                "a pane that opens during the read must keep the placement storage restored",
            )
            // A cancelled read propagates out of the restore instead of completing it.
            assertFailsWith<CancellationException> {
                session.restoreFromStorage(state, { null }, { throw CancellationException("stop") }, { live }, register(state))
            }
            session.restoreFinished.complete(Unit)
            val saved = DockSpotMemory().apply { remember("room", RememberedSpot(listOf("logons"), DockRegion.South, 0.5f)) }.encode()
            var stored = saved
            val save = replacing { stored = it }
            session.noteUserWindowClosed("thoughts")
            session.programmaticLayout { session.applyPendingPaneCloses(state) }
            // The close's read fails too: the record it never returned must not be replaced by the partial set.
            session.flushPendingArrangement({ true }, save, acceptConditional, loadSpots = { throw IllegalStateException("read failed") })
            assertEquals(saved, stored, "a failed read must not replace the saved spots")
            // The retry reads the record and writes the queued close encoded over the merged spots.
            session.flushPendingArrangement({ true }, save, acceptConditional, loadSpots = { saved })
            val spots = DockSpotMemory().apply { restore(stored) }
            assertNotNull(spots.peek("room"), "the saved spot must survive the retry")
            assertNotNull(spots.peek("thoughts"), "the queued close must reach storage with it")
        }

    /** A move queued while a disconnect's flush suspends in its spot read must still replace another tab's newer save. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aMoveQueuedDuringADisconnectSpotReadIsStillSaved() =
        runTest {
            val (state, session, open) = openSession()
            // The restore is still pending, its spot read failed, so the disconnect's flush must read before it writes.
            session.restoreArrangement(state, null, open, register(state), spotsLoaded = false)
            // A spot the restore never read keeps the flush's spot read due, so the flush suspends in it.
            session.spots.remember("room", RememberedSpot(listOf("logons"), DockRegion.South, 0.5f))
            var stored: String? = null
            val layout: suspend (String) -> Boolean = {
                stored = it
                true
            }
            // A conditional write lands only while storage still holds what its writer read.
            val conditional: suspend (String?, String) -> ConditionalWriteResult = { expected, value ->
                if (expected == stored) {
                    stored = value
                    ConditionalWriteResult.Applied
                } else {
                    ConditionalWriteResult.Conflicted
                }
            }
            backgroundScope.launch { session.saveArrangement(layout, { true }, conditional) }
            testScheduler.runCurrent()
            // A user move before the flush, so it takes the layout-writing branch rather than the spots-only one.
            val split = (state.layout.mainWindow.root as DockNode.Split).id
            state.setSplitProportion(split, 0.35f)
            Snapshot.sendApplyNotifications()
            testScheduler.runCurrent()
            assertTrue(session.hasPendingSave, "the move must have been captured before the flush")
            val reading = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            backgroundScope.launch {
                session.flushPendingArrangement(layout, { true }, conditional, loadSpots = {
                    reading.complete(Unit)
                    release.await()
                    null
                })
            }
            testScheduler.runCurrent()
            assertTrue(reading.isCompleted, "the flush must be suspended in its spot read")
            assertFalse(session.restoreFinished.isCompleted, "the flush must start while the restore is pending")
            // A distinct move lands while the read is in flight: its capture numbers newer than the flush's.
            state.setSplitProportion(split, 0.45f)
            Snapshot.sendApplyNotifications()
            testScheduler.runCurrent()
            assertTrue(session.hasPendingSave, "the move must have been captured during the read")
            release.complete(Unit)
            testScheduler.runCurrent()
            assertTrue(session.hasPendingSave, "the older layout must not confirm the move queued during the read")
            // Another tab stores its newer arrangement before this tab's queued move is written.
            stored = savedArrangement(announced)
            testScheduler.advanceTimeBy(1_001)
            testScheduler.runCurrent()
            assertEquals(
                DockingPersistence.encode(state.captureLayout()),
                stored,
                "the move queued during the read must still replace another tab's save",
            )
        }

    /** A failed spots-only write keeps its replacing policy, so the final close still replaces rather than comparing. */
    @Test
    fun aFailedSpotsOnlyWriteKeepsReplacingForTheFinalClose() =
        runTest {
            val (state, session, open) = openSession()
            session.noteUserWindowClosed("thoughts")
            session.programmaticLayout { session.applyPendingPaneCloses(state) }
            val saved =
                DockSpotMemory().apply { remember("room", RememberedSpot(listOf("logons"), DockRegion.South, 0.5f)) }.encode()
            // The Disconnect's spots-only write fails after the read merged the saved record.
            var spotAttempts = 0
            session.flushPendingArrangement({ true }, {
                spotAttempts += 1
                false
            }, acceptConditional, loadSpots = { saved })
            assertEquals(1, spotAttempts, "the first flush must attempt its failing spot write")
            // Another tab saves its own spots before this tab's final close.
            var stored =
                DockSpotMemory().apply { remember("thoughts", RememberedSpot(listOf("logons"), DockRegion.East, 0.5f)) }.encode()
            var replaces = 0
            var conditionals = 0
            session.flushPendingArrangement(
                { true },
                {
                    stored = it
                    replaces += 1
                    true
                },
                acceptConditional,
                { _, _ ->
                    conditionals += 1
                    ConditionalWriteResult.Conflicted
                },
            )
            assertEquals(0, conditionals, "the retry must replace, not compare against the other tab's record")
            assertEquals(1, replaces, "the final close must still write the close")
            val spots = DockSpotMemory().apply { restore(stored) }
            assertNotNull(spots.peek("thoughts"), "the user's close must reach storage")
            assertNotNull(spots.peek("room"), "the retry must keep the spots it merged")
        }

    /** A capture taken during a spots write must retire the set that write confirms, not replay it over newer spots. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aCaptureDuringASpotsWriteDoesNotReplayTheSpotsItConfirms() =
        runTest {
            val state = newState()
            val session =
                GameDockSession().apply {
                    this.state = state
                    // Short enough that the capture queued during the write gets its own save below.
                    saveDebounce = 20.milliseconds
                }
            session.restoreFinished.complete(Unit)
            val open = openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER, "thoughts" to WindowLocation.LEFT)
            reconcile(state, open, register(state), session.spots)
            session.markProgrammaticLayout()
            session.recordStoredLayout(DockingPersistence.encode(state.captureLayout()))
            val layoutWrites = mutableListOf<String>()
            val spotWrites = mutableListOf<String>()
            backgroundScope.launch {
                session.saveArrangement(
                    {
                        layoutWrites += it
                        true
                    },
                    {
                        spotWrites += it
                        true
                    },
                    acceptConditional,
                )
            }
            testScheduler.runCurrent()
            // Closing a window changes the arrangement and records the spot to save.
            reconcile(state, open - "thoughts", register(state), session.spots)
            Snapshot.sendApplyNotifications()
            testScheduler.runCurrent()
            val writingSpots = CompletableDeferred<Unit>()
            val releaseSpots = CompletableDeferred<Unit>()
            var confirmedSpots: String? = null
            backgroundScope.launch {
                session.flushPendingArrangement({ true }, {
                    confirmedSpots = it
                    writingSpots.complete(Unit)
                    releaseSpots.await()
                    true
                }, acceptConditional)
            }
            testScheduler.runCurrent()
            assertTrue(writingSpots.isCompleted, "the close must be suspended in its spots write")
            assertNotNull(confirmedSpots, "the close must be writing a recorded spot")
            // A layout change lands while the spots write is in flight: this capture inherits the set, and only confirmation retires it.
            state.setSplitProportion((state.layout.mainWindow.root as DockNode.Split).id, 0.4f)
            Snapshot.sendApplyNotifications()
            testScheduler.runCurrent()
            releaseSpots.complete(Unit)
            testScheduler.runCurrent()
            // The queued capture runs its own save: the set it still carries was just stored, so it must not be written again.
            testScheduler.advanceTimeBy(2_000)
            testScheduler.runCurrent()
            assertTrue(layoutWrites.isNotEmpty(), "the queued capture must get its save after the write")
            assertEquals(
                emptyList<String>(),
                spotWrites,
                "spots a write already confirmed must not be replayed by a capture queued before it landed",
            )
        }

    /** A close writes the arrangement it flushed but its spots fail, so the capture queued before it still carries that arrangement when
     * its debounce expires. Another tab may have saved a newer arrangement: the retry writes only the spots it owes. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aSpotsRetryAfterAFlushLeavesANewerLayoutAnotherTabSaved() =
        runTest {
            val state = newState()
            val session =
                GameDockSession().apply {
                    this.state = state
                    // Short enough that the capture below gets its own save while the test drives.
                    saveDebounce = 20.milliseconds
                }
            session.restoreFinished.complete(Unit)
            val open = openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER, "thoughts" to WindowLocation.LEFT)
            reconcile(state, open, register(state), session.spots)
            session.markProgrammaticLayout()
            session.recordStoredLayout(DockingPersistence.encode(state.captureLayout()))
            var stored: String? = DockingPersistence.encode(state.captureLayout())
            val layoutWrites = mutableListOf<String>()
            val spotWrites = mutableListOf<String>()
            backgroundScope.launch {
                session.saveArrangement(
                    {
                        layoutWrites += it
                        stored = it
                        true
                    },
                    {
                        spotWrites += it
                        true
                    },
                    acceptConditional,
                )
            }
            testScheduler.runCurrent()
            // The user closes a pane: one capture, queued behind its debounce.
            reconcile(state, open - "thoughts", register(state), session.spots)
            Snapshot.sendApplyNotifications()
            testScheduler.runCurrent()
            val moved = DockingPersistence.encode(state.captureLayout())
            // The close writes that arrangement, but the spots beside it fail.
            session.flushPendingArrangement(
                {
                    layoutWrites += it
                    stored = it
                    true
                },
                { false },
                acceptConditional,
            )
            assertEquals(listOf(moved), layoutWrites, "the flush must write the move")
            assertTrue(session.hasPendingSave, "the failed spots must stay pending for the retry")
            // Another tab saves a newer arrangement for the same character.
            val newer =
                DockingPersistence.encode(
                    newState()
                        .also {
                            reconcile(it, open, register(it), DockSpotMemory())
                            it.dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.East)
                        }.captureLayout(),
                )
            assertNotEquals(moved, newer, "the newer arrangement must differ from the flushed one")
            stored = newer
            // The queued capture finally runs: only the spots it still owes may be written.
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()
            assertEquals(newer, stored, "the retry must not put the flushed layout back over the newer one")
            assertEquals(listOf(moved), layoutWrites, "the capture already flushed must not write its layout again")
            assertEquals(1, spotWrites.size, "the retry must still write the spots the flush dropped")
            assertNotNull(DockSpotMemory().apply { restore(spotWrites.single()) }.peek("thoughts"))
        }

    /** Two tabs restore the same arrangement. Closing both must leave the first one's: the untouched tab has nothing of its own to
     * save, and replaying what it restored would undo the move. */
    @Test
    fun closingAnUntouchedTabDoesNotOverwriteTheArrangementAnotherTabSaved() =
        runTest {
            val (first, second) = twoTabs()
            val firstSession = restoredSession(first)
            val secondSession = restoredSession(second)
            // The user moves a pane in the first tab; the second has not changed anything.
            first.dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.East)
            val writes = mutableListOf<String>()
            val save = replacing { writes += it }
            firstSession.flushPendingArrangement(save, { true }, acceptConditional)
            assertEquals(1, writes.size, "the moved tab writes its arrangement")
            val moved = writes.single()
            assertNotEquals(DockingPersistence.encode(second.captureLayout()), moved)
            secondSession.flushPendingArrangement(save, { true }, acceptConditional)
            assertEquals(listOf(moved), writes, "the untouched tab must not replay the arrangement it restored")
        }

    /** Two tabs start without a saved arrangement. The first close stores one; the second then moves and closes before any observer
     * latches the edit, so its live move must replace the first tab's record rather than be dropped as an if-absent default. */
    @Test
    fun aMoveTheObserverHasNotSeenStillReplacesAnotherTabsRecord() =
        runTest {
            val (first, second) = twoTabs()
            val firstSession = restoredSession(first, record = false)
            val secondSession = restoredSession(second, record = false)
            var stored: String? = null
            val save = replacing { stored = it }
            val saveIfMatches = ifMatches({ stored }, { stored = it })
            first.dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.East)
            firstSession.flushPendingArrangement(save, { true }, saveIfMatches)
            assertEquals(DockingPersistence.encode(first.captureLayout()), stored, "the first tab creates the record")
            second.dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.North)
            secondSession.flushPendingArrangement(save, { true }, saveIfMatches)
            assertEquals(
                DockingPersistence.encode(second.captureLayout()),
                stored,
                "the move must replace the record the first tab created",
            )
        }

    /** An if-absent write storage declined for another tab's record did not store this tab's copy, so a later programmatic change
     * must stay conditional. */
    @Test
    fun aKeptAbsentDefaultDoesNotBecomeAReplacingWrite() =
        runTest {
            val (first, second) = twoTabs()
            val firstSession = restoredSession(first, record = false)
            val secondSession = restoredSession(second, record = false)
            var stored: String? = null
            val save = replacing { stored = it }
            val saveIfMatches = ifMatches({ stored }, { stored = it })
            first.dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.East)
            firstSession.flushPendingArrangement(save, { true }, saveIfMatches)
            val firstSave = assertNotNull(stored)
            // The second tab shows the default it restored from nothing; storage keeps the record.
            secondSession.flushPendingArrangement(save, { true }, saveIfMatches)
            assertEquals(firstSave, stored)
            secondSession.programmaticLayout { second.dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.North) }
            secondSession.flushPendingArrangement(save, { true }, saveIfMatches)
            assertEquals(firstSave, stored, "a change this tab never stored must not replace another tab's record")
        }

    /** Two tabs restore the same arrangement. After the first tab's move stores a newer one, the second has no edit of its own: a pane
     * the game opens is reconciled programmatically, so its capture differs from the restored copy. Its save and close stay conditional. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun anAutomaticPaneChangeDoesNotReplaceAnotherTabsSavedArrangement() =
        runTest {
            val (first, second) = twoTabs()
            var stored: String? = DockingPersistence.encode(first.captureLayout())
            val replaceWrites = mutableListOf<String>()
            val conditionalWrites = mutableListOf<String>()
            val replace =
                replacing {
                    replaceWrites += it
                    stored = it
                }
            val conditional = ifMatches({ stored }, { stored = it }) { conditionalWrites += it }
            val firstSession = restoredSession(first)
            val secondSession = restoredSession(second).apply { saveDebounce = 20.milliseconds }
            // The first tab's user move replaces the record both tabs restored.
            first.dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.East)
            firstSession.flushPendingArrangement(replace, { true }, conditional)
            val moved = assertNotNull(stored)
            assertEquals(1, replaceWrites.size, "the user's move replaces the record")
            assertNotEquals(DockingPersistence.encode(second.captureLayout()), moved)
            backgroundScope.launch { secondSession.saveArrangement(replace, { true }, conditional) }
            testScheduler.runCurrent()
            // The game opens a pane in the second tab: a programmatic reconcile, not a user edit.
            val split = (second.layout.mainWindow.root as DockNode.Split).id
            secondSession.programmaticLayout { second.setSplitProportion(split, 0.4f) }
            advancePastDebounce()
            assertEquals(1, conditionalWrites.size, "the automatic change must be written conditionally")
            assertEquals(moved, stored, "the debounced write must not replace the saved arrangement")
            // A second automatic change on the way out exercises the close's flush too.
            secondSession.programmaticLayout { second.setSplitProportion(split, 0.3f) }
            secondSession.flushPendingArrangement(replace, { true }, conditional)
            assertEquals(2, conditionalWrites.size, "the close must write conditionally too")
            assertEquals(1, replaceWrites.size, "neither automatic change may replace the record")
            assertEquals(moved, stored, "the close must leave the first tab's arrangement in place")
        }

    /** A move a tab stored stops being a pending edit: a game change afterwards must not replace another tab's newer arrangement. */
    @Test
    fun aStoredMoveDoesNotAuthoriseALaterAutomaticChange() =
        runTest {
            val (first, second) = twoTabs()
            var stored: String? = DockingPersistence.encode(first.captureLayout())
            val save = replacing { stored = it }
            val saveIfMatches = ifMatches({ stored }, { stored = it })
            val firstSession = restoredSession(first)
            val secondSession = restoredSession(second)
            first.dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.East)
            firstSession.flushPendingArrangement(save, { true }, saveIfMatches)
            assertFalse(firstSession.hasUserEdit, "the stored move must stop being a pending edit")
            second.dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.North)
            secondSession.flushPendingArrangement(save, { true }, saveIfMatches)
            val newer = assertNotNull(stored)
            assertNotEquals(DockingPersistence.encode(first.captureLayout()), newer)
            // The game opens a pane in the first tab: a reconciling pass, not a user move.
            val open =
                openWindows(
                    MAIN_WINDOW_NAME to WindowLocation.CENTER,
                    "thoughts" to WindowLocation.LEFT,
                    "logons" to WindowLocation.LEFT,
                )
            firstSession.programmaticLayout { reconcile(first, open, register(first), DockSpotMemory()) }
            firstSession.flushPendingArrangement(save, { true }, saveIfMatches)
            assertEquals(newer, stored, "the close must leave the second tab's arrangement in place")
        }

    /** The restore can put areas back and drop panes, so the live dock no longer encodes to the value storage returned. An automatic
     * save must compare against that exact value rather than the live layout, or it conflicts with itself and the pane is never saved. */
    @Test
    fun anAutomaticSaveMatchesTheStoredCopyWhenTheRestoreChangedTheLiveLayout() =
        runTest {
            val allOpen =
                openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER, "thoughts" to WindowLocation.LEFT, "logons" to WindowLocation.LEFT)
            // Storage holds an arrangement that still names a window this character has closed.
            val saved =
                DockingPersistence.encode(newState().also { reconcile(it, allOpen, register(it), DockSpotMemory()) }.captureLayout())
            val state = newState()
            val open = openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER, "thoughts" to WindowLocation.LEFT)
            assertTrue(applyRestoredLayout(state, saved, open, register(state), DockSpotMemory()))
            assertNotEquals(
                saved,
                DockingPersistence.encode(state.captureLayout()),
                "the fixture must restore into a differently encoded layout",
            )
            val session =
                GameDockSession().apply {
                    this.state = state
                    markProgrammaticLayout()
                    recordStoredLayout(saved)
                    restoreFinished.complete(Unit)
                }
            var stored: String? = saved
            val conditionalWrites = mutableListOf<String>()
            val saveIfMatches = ifMatches({ stored }, { stored = it }) { conditionalWrites += it }
            // The game opens a pane: an automatic change, conditional on the exact stored copy.
            session.programmaticLayout {
                reconcile(state, open + ("room" to OpenGameWindow(uiState("room", WindowLocation.CENTER))), register(state), session.spots)
            }
            session.flushPendingArrangement({ false }, { true }, saveIfMatches)
            assertEquals(1, conditionalWrites.size, "the automatic change must be written conditionally")
            assertEquals(
                DockingPersistence.encode(state.captureLayout()),
                stored,
                "the automatic change must save over the copy storage returned",
            )
        }

    /** A second automatic change captured while the first save is suspended must compare against the row that save stored, not one
     * captured up front. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun anAutomaticChangeQueuedBehindASaveComparesAgainstTheRowThatSaveStored() =
        runTest {
            val open = openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER, "thoughts" to WindowLocation.LEFT)
            val state = newState().also { reconcile(it, open, register(it), DockSpotMemory()) }
            val session =
                GameDockSession().apply {
                    this.state = state
                    saveDebounce = 20.milliseconds
                }
            session.markProgrammaticLayout()
            val initial = DockingPersistence.encode(state.captureLayout())
            session.recordStoredLayout(initial)
            session.restoreFinished.complete(Unit)
            var stored: String? = initial
            val writes = mutableListOf<String>()
            val firstWriteStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val saveIfMatches: suspend (String?, String) -> ConditionalWriteResult = { expected, value ->
                writes += value
                if (writes.size == 1) {
                    firstWriteStarted.complete(Unit)
                    releaseFirst.await()
                }
                if (expected == stored) {
                    stored = value
                    ConditionalWriteResult.Applied
                } else {
                    ConditionalWriteResult.Conflicted
                }
            }
            backgroundScope.launch { session.saveArrangement({ false }, { true }, saveIfMatches) }
            testScheduler.runCurrent()

            // The first automatic change, held open inside its write.
            session.programmaticLayout {
                reconcile(state, open + ("room" to OpenGameWindow(uiState("room", WindowLocation.CENTER))), register(state), session.spots)
            }
            advancePastDebounce()
            assertTrue(firstWriteStarted.isCompleted, "the first automatic change must be in its write")
            val first = writes.single()

            // A second automatic change is captured while the first write is still suspended.
            session.programmaticLayout {
                reconcile(
                    state,
                    open +
                        ("room" to OpenGameWindow(uiState("room", WindowLocation.CENTER))) +
                        ("logons" to OpenGameWindow(uiState("logons", WindowLocation.LEFT))),
                    register(state),
                    session.spots,
                )
            }
            advancePastDebounce()
            assertEquals(1, writes.size, "the second write must wait for the first")

            releaseFirst.complete(Unit)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()

            assertEquals(2, writes.size, "the queued change must be written after the first")
            assertNotEquals(first, writes.last(), "the second change must carry its own arrangement")
            assertEquals(
                DockingPersistence.encode(state.captureLayout()),
                stored,
                "the queued change must apply over the row its own tab saved",
            )
        }

    /** A close that encodes the spots and then fails its layout write must keep them for the retry: encoding spends the change. */
    @Test
    fun aCloseRetriesTheSpotsItEncodedBeforeTheLayoutWriteFailed() =
        runTest {
            val (state, session, open) = openSession()
            session.markProgrammaticLayout()
            session.restoreFinished.complete(Unit)
            reconcile(state, open - "thoughts", register(state), session.spots)

            var layoutWrites = 0
            var savedSpots: String? = null
            session.flushPendingArrangement({
                layoutWrites++
                false
            }, { true }, acceptConditional)
            session.flushPendingArrangement({
                layoutWrites++
                true
            }, {
                savedSpots = it
                true
            }, acceptConditional)

            assertEquals(2, layoutWrites, "the close must retry the layout it failed to store")
            assertNotNull(savedSpots, "the retry must still have the spots the failed attempt encoded")
            assertNotNull(DockSpotMemory().apply { restore(savedSpots) }.peek("thoughts"))
        }

    /**
     * An untouched default is written if-absent, and storage may keep another tab's record instead, so `storedLayout` cannot record that
     * write. A spots failure after it must not make the retry - a close, or the collector queued behind it - repeat the layout write: the
     * retry recognises the payload storage already accepted and saves only the spots.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aSpotsRetryAfterAnIfAbsentLayoutWriteDoesNotRepeatIt() =
        runTest {
            val state = newState()
            val session =
                GameDockSession().apply {
                    this.state = state
                    saveDebounce = 20.milliseconds
                }
            val open = openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER, "thoughts" to WindowLocation.LEFT)
            reconcile(state, open, register(state), session.spots)
            session.restoreFinished.complete(Unit)

            val replacingWrites = mutableListOf<String>()
            val conditionalWrites = mutableListOf<String>()
            val spotWrites = mutableListOf<String>()
            val save = replacing { replacingWrites += it }
            // The close's conditional write lands; a repeated one from the collector must not.
            val saveIfMatches: suspend (String?, String) -> ConditionalWriteResult = { expected, value ->
                conditionalWrites += value
                if (expected == null && conditionalWrites.size == 1) {
                    ConditionalWriteResult.Applied
                } else {
                    ConditionalWriteResult.Conflicted
                }
            }
            backgroundScope.launch {
                session.saveArrangement(save, {
                    spotWrites += it
                    true
                }, saveIfMatches)
            }
            testScheduler.runCurrent()

            // The close removes a window and encodes its default, unseen by the observer so far.
            reconcile(state, open - "thoughts", register(state), session.spots)
            val close = DockingPersistence.encode(state.captureLayout())

            // The close stores its default conditionally, then its spots write hangs.
            val writingSpots = CompletableDeferred<Unit>()
            val releaseSpots = CompletableDeferred<Unit>()
            backgroundScope.launch {
                session.flushPendingArrangement(save, {
                    spotWrites += it
                    writingSpots.complete(Unit)
                    releaseSpots.await()
                    false
                }, saveIfMatches)
            }
            testScheduler.runCurrent()
            assertTrue(writingSpots.isCompleted, "the close must be suspended in its spots write")
            assertEquals(listOf(close), conditionalWrites, "the close must store the default conditionally")

            // The capture reaches the observer while the close holds the save lock, so it waits out its debounce behind it.
            advancePastDebounce()
            assertTrue(session.hasPendingSave, "the capture must be waiting behind the close's lock")

            // The close's spots write fails, freeing the collector: it must save the spots without repeating the confirmed layout.
            releaseSpots.complete(Unit)
            testScheduler.runCurrent()

            assertTrue(replacingWrites.isEmpty(), "an untouched tab must not replace the character's record")
            assertEquals(listOf(close), conditionalWrites, "the collector must not write the confirmed layout again")
            assertEquals(2, spotWrites.size, "the collector must save the spots the close dropped")
            assertNotNull(DockSpotMemory().apply { restore(spotWrites.last()) }.peek("thoughts"))
            assertFalse(session.hasPendingSave, "the collector must clear the spots it stored")
        }

    /** The direct close retry must recognise the conditional write too: with `storedLayout` null after an if-absent write, a repeat would
     * write the layout twice and a failure could take the owed spots with it. */
    @Test
    fun aDirectCloseRetryAfterAnIfAbsentLayoutWriteDoesNotRepeatIt() =
        runTest {
            val (state, session, open) = openSession()
            session.restoreFinished.complete(Unit)
            reconcile(state, open - "thoughts", register(state), session.spots)
            val close = DockingPersistence.encode(state.captureLayout())

            val replacingWrites = mutableListOf<String>()
            val conditionalWrites = mutableListOf<String>()
            val spotWrites = mutableListOf<String>()
            val save = replacing { replacingWrites += it }
            // The close stores its default conditionally, then its spots write fails.
            session.flushPendingArrangement(save, { false }, { _, value ->
                conditionalWrites += value
                ConditionalWriteResult.Applied
            })
            assertTrue(session.hasPendingSave, "a failed spots write must leave the arrangement owed")
            assertEquals(1, conditionalWrites.size, "the close must make exactly one conditional layout attempt")

            // The next close reaches the same live layout: the write the first one landed must not be repeated, so only spots are written.
            session.flushPendingArrangement(save, {
                spotWrites += it
                true
            }, { _, value ->
                conditionalWrites += value
                ConditionalWriteResult.Applied
            })

            assertTrue(replacingWrites.isEmpty(), "an untouched tab must not replace the character's record")
            assertEquals(listOf(close), conditionalWrites, "the retry must not write the confirmed layout again")
            assertEquals(1, spotWrites.size, "the retry must save the spots the close dropped")
            assertNotNull(DockSpotMemory().apply { restore(spotWrites.single()) }.peek("thoughts"))
            assertFalse(session.hasPendingSave, "the retry must clear the spots it stored")
        }

    /** A close persists the live dock's arrangement while the capture queued before it carries the superseded one, and its spots write
     * fails. Releasing that capture must retry the spots without writing its pre-undo layout back over the stored one. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aQueuedCaptureRetriesTheSpotsWithoutOverwritingTheLayoutACloseStored() =
        runTest {
            val state = newState()
            val session =
                GameDockSession().apply {
                    this.state = state
                    saveDebounce = 20.milliseconds
                }
            session.restoreFinished.complete(Unit)
            val open =
                openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER, "thoughts" to WindowLocation.LEFT, "room" to WindowLocation.CENTER)
            reconcile(state, open, register(state), session.spots)
            session.markProgrammaticLayout()
            session.recordStoredLayout(DockingPersistence.encode(state.captureLayout()))

            var stored: String? = DockingPersistence.encode(state.captureLayout())
            val layoutWrites = mutableListOf<String>()
            val spotWrites = mutableListOf<String>()
            backgroundScope.launch {
                session.saveArrangement(
                    {
                        layoutWrites += it
                        stored = it
                        true
                    },
                    {
                        spotWrites += it
                        true
                    },
                    acceptConditional,
                )
            }
            testScheduler.runCurrent()

            // A close is captured, then undone before its debounce expires: this capture carries the pre-undo layout.
            reconcile(state, open - "thoughts", register(state), session.spots)
            Snapshot.sendApplyNotifications()
            testScheduler.runCurrent()
            assertTrue(session.hasPendingSave, "the close must be captured and waiting out its debounce")
            val preUndo = DockingPersistence.encode(state.captureLayout())
            reconcile(state, open - "room", register(state), session.spots)
            val undo = DockingPersistence.encode(state.captureLayout())
            assertNotEquals(preUndo, undo, "the undo must differ from the capture queued before it")

            // The close writes the undo before the observer sees it, and its spots write hangs while the capture's debounce expires.
            val writingSpots = CompletableDeferred<Unit>()
            val releaseSpots = CompletableDeferred<Unit>()
            backgroundScope.launch {
                session.flushPendingArrangement(
                    {
                        layoutWrites += it
                        stored = it
                        true
                    },
                    {
                        spotWrites += it
                        writingSpots.complete(Unit)
                        releaseSpots.await()
                        false
                    },
                    acceptConditional,
                )
            }
            testScheduler.runCurrent()
            assertTrue(writingSpots.isCompleted, "the close must be suspended in its spots write")
            assertEquals(listOf(undo), layoutWrites, "the close must store the undo")
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()

            // The close's spots write fails, which frees the capture queued before it.
            releaseSpots.complete(Unit)
            testScheduler.runCurrent()

            assertEquals(undo, stored, "the retry must leave the undo the close stored in place")
            assertEquals(listOf(undo), layoutWrites, "the queued capture must not write its older layout")
            assertEquals(2, spotWrites.size, "the retry must write the spots the close dropped")
            assertNotNull(DockSpotMemory().apply { restore(spotWrites.last()) }.peek("room"))
            assertFalse(session.hasPendingSave, "the retry must clear the spots it stored")
        }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aSavedLayoutNeverCarriesAMirrorName() =
        runTest {
            val state = newState()
            val session = GameDockSession().apply { this.state = state }
            session.restoreFinished.complete(Unit)
            val open = openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER, "logons" to WindowLocation.LEFT)
            reconcile(state, open, register(state), session.spots)
            session.markProgrammaticLayout()
            session.recordStoredLayout(DockingPersistence.encode(state.captureLayout()))
            var stored: String? = null
            backgroundScope.launch {
                session.saveArrangement(
                    {
                        stored = it
                        true
                    },
                    { true },
                    acceptConditional,
                )
            }
            testScheduler.runCurrent()
            reconcile(
                state,
                open + ("group-uberbar-1" to siblingPanelWindow("group-uberbar-1")),
                register(state),
                session.spots,
            )
            Snapshot.sendApplyNotifications()
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()
            val layout = DockingPersistence.decode(stored!!)
            assertTrue(
                layout.windows.none { it.id.startsWith(GROUP_MIRROR_PREFIX) },
                "a mirror window must never reach the saved layout",
            )
            assertTrue(
                layout.windows.flatMap { it.root?.let { root -> dockableIds(root) }.orEmpty() }.any { it == "logons" },
                "the other docked window must reach the saved layout",
            )
            assertTrue(
                layout.windows.flatMap { it.root?.let { root -> dockableIds(root) }.orEmpty() }.none { it.startsWith(GROUP_MIRROR_PREFIX) },
                "no mirror leaf must reach the saved layout",
            )
        }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aFlushedLayoutNeverCarriesAMirrorName() =
        runTest {
            val state = newState()
            val session = GameDockSession().apply { this.state = state }
            session.restoreFinished.complete(Unit)
            val open = openWindows(MAIN_WINDOW_NAME to WindowLocation.CENTER, "logons" to WindowLocation.LEFT)
            reconcile(state, open, register(state), session.spots)
            reconcile(
                state,
                open + ("group-uberbar-1" to siblingPanelWindow("group-uberbar-1")),
                register(state),
                session.spots,
            )
            var stored: String? = null
            session.flushPendingArrangement(
                { true },
                { true },
                { _, value ->
                    stored = value
                    ConditionalWriteResult.Applied
                },
            )
            val layout = DockingPersistence.decode(stored!!)
            assertTrue(
                layout.windows.none { it.id.startsWith(GROUP_MIRROR_PREFIX) },
                "a mirror window must never reach the flushed layout",
            )
            assertTrue(
                layout.windows.flatMap { it.root?.let { root -> dockableIds(root) }.orEmpty() }.any { it == "logons" },
                "the other docked window must reach the flushed layout",
            )
            assertTrue(
                layout.windows.flatMap { it.root?.let { root -> dockableIds(root) }.orEmpty() }.none { it.startsWith(GROUP_MIRROR_PREFIX) },
                "no mirror leaf must reach the flushed layout",
            )
        }

    private fun dockableIds(node: PersistedNode): List<String> =
        when (node) {
            is PersistedNode.Leaf -> listOf(node.dockableId)
            is PersistedNode.Anchor -> emptyList()
            is PersistedNode.Tabs -> node.tabs.flatMap { dockableIds(it) }
            is PersistedNode.Split -> dockableIds(node.first) + dockableIds(node.second)
        }
}
