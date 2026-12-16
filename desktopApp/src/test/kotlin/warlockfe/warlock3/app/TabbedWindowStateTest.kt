package warlockfe.warlock3.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.model.WindowBounds
import warlockfe.warlock3.compose.storeKey
import warlockfe.warlock3.core.client.GameCharacter
import warlockfe.warlock3.core.prefs.repositories.MainWindowBounds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TabbedWindowStateTest {
    class TrackingViewModel : ViewModel() {
        var cleared = false

        override fun onCleared() {
            cleared = true
        }
    }

    private fun GameWindowGroup.trackingViewModel(game: GameState): TrackingViewModel =
        ViewModelProvider
            .create(viewModelStoreOwner(game), ViewModelProvider.NewInstanceFactory())
            .get(TrackingViewModel::class)

    @Test
    fun `adds and selects tabs`() {
        val (first, second, third) = List(3) { GameState() }
        val group = GameWindowGroup(id = 1, initialTab = first)
        assertEquals(listOf(first), group.tabs.toList())
        assertSame(first, group.activeTab)

        group.addTab(second)
        assertEquals(listOf(first, second), group.tabs.toList())
        assertSame(second, group.activeTab)

        group.selectTab(first)
        assertSame(first, group.activeTab)

        group.addTab(third, select = false)
        assertEquals(listOf(first, second, third), group.tabs.toList())
        assertSame(first, group.activeTab)
    }

    @Test
    fun `moveTab reorders tabs`() {
        val (first, second) = List(2) { GameState() }
        val group = GameWindowGroup(id = 1, initialTab = first)
        group.addTab(second, select = false)

        assertTrue(group.moveTab(first, 1))
        assertEquals(listOf(second, first), group.tabs.toList())
    }

    @Test
    fun `moveTab refuses no-ops, out of bounds, absent tabs, and a closing group`() {
        val (first, second, outsider) = List(3) { GameState() }
        val group = GameWindowGroup(id = 1, initialTab = first)
        group.addTab(second, select = false)

        assertFalse(group.moveTab(first, 0))
        assertFalse(group.moveTab(first, -1))
        assertFalse(group.moveTab(first, 2))
        assertFalse(group.moveTab(outsider, 1))
        assertEquals(listOf(first, second), group.tabs.toList())

        runBlocking {
            val gate = CompletableDeferred<Unit>()
            val job =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    group.closeTabs { gate.await() }
                }
            assertTrue(group.closing)
            assertFalse(group.moveTab(first, 1))
            assertEquals(listOf(first, second), group.tabs.toList())
            gate.complete(Unit)
            job.join()
        }
    }

    @Test
    fun `moveTab keeps tab identities and stored state`() =
        runBlocking {
            val (first, second) = List(2) { GameState() }
            val sources = mapOf(first to FakePanelSource("A"), second to FakePanelSource("B"))
            val group =
                GameWindowGroup(id = 1, initialTab = first, panelSourceOf = { sources[it] }).apply {
                    addTab(second, select = false)
                    selectTab(second)
                }
            try {
                group.setLeader(first)
                val activeBefore = group.activeTab
                val leaderBefore = group.leaderTab
                val firstOwner = group.viewModelStoreOwner(first)
                val secondOwner = group.viewModelStoreOwner(second)
                assertSame(second, activeBefore)
                assertSame(first, leaderBefore)

                assertTrue(group.moveTab(first, 1))

                assertSame(activeBefore, group.activeTab)
                assertSame(leaderBefore, group.leaderTab)
                assertSame(firstOwner, group.viewModelStoreOwner(first))
                assertSame(secondOwner, group.viewModelStoreOwner(second))
            } finally {
                group.closeTabs { }
                group.mirrorScope.coroutineContext[Job]?.join()
            }
        }

    @Test
    fun `closing an inactive tab keeps the active tab`() {
        val (first, second, third) = List(3) { GameState() }
        val group = GameWindowGroup(id = 1, initialTab = first)
        listOf(second, third).forEach { group.addTab(it, select = false) }

        assertFalse(group.closeTab(third))
        assertEquals(listOf(first, second), group.tabs.toList())
        assertSame(first, group.activeTab)
    }

    @Test
    fun `closing the active tab selects its immediate neighbour, and the last one empties the group`() {
        val (first, second, third, fourth) = List(4) { GameState() }
        val group = GameWindowGroup(id = 1, initialTab = first)
        listOf(second, third, fourth).forEach { group.addTab(it) }
        group.selectTab(second)

        // The successor, not the group's last tab, which is not adjacent to the closed one.
        assertFalse(group.closeTab(second))
        assertEquals(listOf(first, third, fourth), group.tabs.toList())
        assertSame(third, group.activeTab)

        group.selectTab(fourth)
        assertFalse(group.closeTab(fourth))
        assertSame(third, group.activeTab)

        assertFalse(group.closeTab(third))
        assertSame(first, group.activeTab)
        assertTrue(group.closeTab(first))
        assertTrue(group.tabs.isEmpty())
    }

    @Test
    fun `a selected but still mounted tab keeps its destination stores until it is released`() =
        runBlocking {
            Dispatchers.setMain(Dispatchers.Unconfined) // GameState.setScreen hops to Main
            try {
                val tab = GameState()
                val other = GameState()
                val group = GameWindowGroup(1, tab).apply { addTab(other, select = false) }
                tab.setScreen(GameScreen.NewGameState)
                val provider = group.navigationProvider(tab) // the wizard's destination is mounted
                val wizardStore = provider.getOrCreate(GameScreen.NewGameState.storeKey())
                val wizard = ViewModelProvider.create(wizardStore, ViewModelProvider.NewInstanceFactory()).get(TrackingViewModel::class)
                group.tabMount(tab)
                tab.setScreen(GameScreen.Dashboard) // the exit transition starts
                group.selectTab(other) // selected away before composition applies the switch
                group.reconcileDestinations(tab, GameScreen.NewGameState)
                assertFalse(wizard.cleared) // the still-mounted tab's own navigation retires the wizard
                group.tabUnmount(tab) // composition releases it: only now may the left destination clear
                assertTrue(wizard.cleared)
            } finally {
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `a view model lives until its own tab closes`() {
        val (first, second) = List(2) { GameState() }
        val group = GameWindowGroup(id = 1, initialTab = first)
        group.addTab(second, select = false)
        assertSame(first, group.activeTab)
        val firstOwner = group.viewModelStoreOwner(first)
        val secondOwner = group.viewModelStoreOwner(second)
        assertNotSame(firstOwner, secondOwner)
        assertSame(firstOwner, group.viewModelStoreOwner(first))

        val firstModel = group.trackingViewModel(first)
        val secondModel = group.trackingViewModel(second)

        group.selectTab(second)
        assertFalse(firstModel.cleared)
        assertFalse(secondModel.cleared)
        group.selectTab(first)
        assertFalse(firstModel.cleared)
        assertFalse(secondModel.cleared)

        assertFalse(group.closeTab(second))
        assertTrue(secondModel.cleared)
        assertFalse(firstModel.cleared)
        assertSame(firstOwner, group.viewModelStoreOwner(first))

        group.addTab(second)
        assertNotSame(secondOwner, group.viewModelStoreOwner(second))
        val reopenedModel = group.trackingViewModel(second)
        assertFalse(reopenedModel.cleared)

        assertFalse(group.closeTab(second))
        assertTrue(reopenedModel.cleared)
        assertTrue(group.closeTab(first))
        assertTrue(firstModel.cleared)
    }

    @Test
    fun `a suspended restore never saves the outgoing geometry under the incoming tab`() =
        runBlocking {
            withTimeout(5_000) {
                val (first, second) = List(2) { GameState() }
                val saved = mutableMapOf<String, MainWindowBounds>()
                val saveStarted = CompletableDeferred<Unit>()
                val releaseSave = CompletableDeferred<Unit>()
                val bounds =
                    TabWindowBounds { id, value ->
                        saved[id] = value
                        saveStarted.complete(Unit)
                        releaseSave.await()
                    }
                val a = MainWindowBounds(10, 10, 900, 700)
                val b = MainWindowBounds(20, 20, 500, 400)
                var geometry by mutableStateOf(a)

                fun apply() = Snapshot.sendApplyNotifications()
                val emitted = mutableListOf<Pair<BoundsOwner, MainWindowBounds>?>()
                val observer = launch(Dispatchers.Unconfined) { bounds.observe { geometry }.collect { emitted += it.also(bounds::sample) } }
                bounds.restore(first, "A") { null }
                bounds.resume(first, "A")
                apply()
                assertEquals(listOf(null, (first to "A") to a), emitted) // a change of owner alone emits
                val reading =
                    launch {
                        bounds.restore(second, "A") { b }
                        bounds.resume(second, "A")
                    }
                saveStarted.await()
                apply()
                assertEquals(a, saved["A"]) // the outgoing geometry was written under its own id
                releaseSave.complete(Unit)
                reading.join()
                bounds.sample((second to "A") to a) // the observer would never attribute this to the second tab
                bounds.flush((second to "A") to a)
                assertEquals(a, saved["A"]) // the incoming tab cannot claim the outgoing tab's window
                assertEquals(a, bounds.restore(first, "A") { null }.bounds)
                bounds.resume(first, "A")
                apply()
                assertEquals(a, saved["A"])
                geometry = b
                assertEquals(
                    a,
                    bounds.restore(second, "A") { b }.bounds,
                ) // the group's last shown geometry, not the second tab's own record
                bounds.resume(second, "A")
                apply()
                bounds.sample((second to "A") to b)
                bounds.flush((second to "A") to b)
                assertEquals(b, saved["A"])
                assertEquals(b, bounds.restore(first, "A") { null }.bounds) // the group's last geometry, not the first tab's own record
                assertEquals(1000, restoredWindowSize(WindowBounds(width = 1000), b, DpSize(640.dp, 480.dp)).width.value.toInt())
                assertNull(bounds.launchBoundsFor(first)) // but a tab with live geometry keeps it when reselected
                observer.cancelAndJoin()
            }
        }

    @Test
    fun `a tab takes the geometry its group last showed, not its own saved record`() =
        runBlocking {
            val (first, second) = List(2) { GameState() }
            val bounds = TabWindowBounds { _, _ -> }
            val a = MainWindowBounds(10, 10, 900, 700)
            val b = MainWindowBounds(20, 20, 500, 400)
            var loadCalled = false
            bounds.resume(first, "A")
            bounds.sample((first to "A") to a) // the drag on A
            val restored =
                bounds.restore(second, "B") {
                    loadCalled = true
                    b
                } // B's own record is saved as b
            assertEquals(a, restored.bounds)
            assertFalse(loadCalled)
        }

    @Test
    fun `a tab takes the most recent geometry any tab of the group showed`() =
        runBlocking {
            val (first, second, third) = List(3) { GameState() }
            val bounds = TabWindowBounds { _, _ -> }
            val older = MainWindowBounds(10, 10, 900, 700)
            val newer = MainWindowBounds(20, 20, 500, 400)
            bounds.resume(first, "A")
            bounds.sample((first to "A") to older)
            bounds.restore(second, "B") { null }
            bounds.resume(second, "B")
            bounds.sample((second to "B") to newer)
            assertEquals(newer, bounds.restore(third, "C") { null }.bounds)
        }

    @Test
    fun `two records with different sizes seed the group from the first tab only`() =
        runBlocking {
            val (first, second) = List(2) { GameState() }
            val loaded = mutableListOf<String>()
            val bounds = TabWindowBounds { _, _ -> }
            val a = MainWindowBounds(10, 10, 900, 700)
            val b = MainWindowBounds(20, 20, 500, 400)
            assertEquals(
                a,
                bounds
                    .restore(first, "A") { id ->
                        loaded += id
                        a
                    }.bounds,
            ) // the first record seeds the window
            bounds.resume(first, "A")
            bounds.sample((first to "A") to a)
            val restored =
                bounds.restore(second, "B") { id ->
                    loaded += id
                    b
                }
            assertEquals(a, restored.bounds) // the group's geometry, not B's record
            assertEquals(900, restoredWindowSize(null, restored.bounds, DpSize(640.dp, 480.dp)).width.value.toInt())
            assertEquals(listOf("A"), loaded) // B's record was never read
            assertEquals(
                a,
                bounds
                    .restore(first, "A") { id ->
                        loaded += id
                        a
                    }.bounds,
            ) // the first tab's record does not replace a sample of the group
            assertEquals(listOf("A"), loaded)
        }

    @Test
    fun `a resize while the outgoing tab's save is held stays with the incoming tab`() =
        runBlocking {
            val (first, second) = List(2) { GameState() }
            val started = CompletableDeferred<Unit>()
            val held = CompletableDeferred<Unit>()
            val writes = mutableListOf<Pair<String, MainWindowBounds>>()
            val bounds =
                TabWindowBounds { id, value ->
                    writes += id to value
                    started.complete(Unit)
                    held.await()
                }
            val old = MainWindowBounds(10, 10, 900, 700)
            val resized = MainWindowBounds(20, 20, 1000, 800)
            bounds.resume(first, "A")
            bounds.sample((first to "A") to old)
            val switching = launch(Dispatchers.Default) { bounds.restore(second, "B") { null } }
            started.await()
            bounds.sample((first to "A") to resized) // a resize while the outgoing tab's write is held
            held.complete(Unit)
            switching.join()
            assertEquals(listOf("A" to old, "B" to old), writes)
            assertEquals(old, bounds.restore(first, "A") { null }.bounds) // its retained geometry is still its own
        }

    @Test
    fun `a resize the observer has not sampled returns with its tab`() =
        runBlocking {
            val (first, second) = List(2) { GameState() }
            val saved = mutableMapOf<String, MainWindowBounds>()
            val bounds = TabWindowBounds { id, value -> saved[id] = value }
            val old = MainWindowBounds(10, 10, 900, 700)
            val resized = MainWindowBounds(20, 20, 1100, 800)
            val geometry = WindowBounds(width = 900, height = 700, positionX = 10, positionY = 10)
            val placed = bounds.restore(first, "A", { geometry }, { old })
            assertTrue(bounds.commit(first, placed, { true }, "A") {})
            bounds.resume(first, "A", placed)
            bounds.sample((first to "A") to old) // the last geometry the observer saw
            // The user resizes and switches before the observer's sample of the resize lands.
            val resizedGeometry = WindowBounds(width = 1100, height = 800, positionX = 20, positionY = 20)
            val restoringSecond = bounds.restore(second, "B", { resizedGeometry }, { null })
            // The switch's synchronous capture refreshes the outgoing character's record.
            assertEquals(resized, saved["A"])
            bounds.resume(second, "B", restoringSecond)
            // Returning to the first tab shows the geometry it actually had, not the older sample.
            val returning = bounds.restore(first, "A", { null }, { old })
            assertEquals(resized, returning.bounds)
            assertEquals(
                1100,
                restoredWindowSize(null, returning.bounds, DpSize(640.dp, 480.dp), null, returning.liveBounds)
                    .width.value
                    .toInt(),
            )
        }

    @Test
    fun `a save held across a second switch lands and its cancelled restore never takes the window`() =
        runBlocking {
            val (first, second, third) = List(3) { GameState() }
            val writing = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val saved = mutableMapOf<String, MainWindowBounds>()
            val bounds =
                TabWindowBounds { id, value ->
                    writing.complete(Unit)
                    release.await() // A's outgoing save, held while the user switches again
                    saved[id] = value
                }
            val a = MainWindowBounds(10, 10, 900, 700)
            bounds.resume(first, "A")
            bounds.sample((first to "A") to a)
            // B saves A's geometry; the user switches on to C before that write finishes.
            val restoringSecond = launch(Dispatchers.Default) { bounds.restore(second, "B") { null } }
            writing.await()
            restoringSecond.cancel()
            val restoringThird = bounds.restore(third, "C") { MainWindowBounds(30, 30, 600, 500) }
            release.complete(Unit)
            restoringSecond.join()
            assertEquals(a, saved["A"]) // the outgoing write landed even though its restore was cancelled
            assertTrue(bounds.isCurrent(restoringThird))
            bounds.resume(third, "C", restoringThird)
            assertEquals(third to "C", bounds.owner)
        }

    @Test
    fun `a tab with the group's geometry does not read its own record`() =
        runBlocking {
            withTimeout(5_000) {
                val (first, second, third) = List(3) { GameState() }
                val writing = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val saved = mutableMapOf<String, MainWindowBounds>()
                val bounds =
                    TabWindowBounds { id, value ->
                        writing.complete(Unit)
                        release.await() // A's outgoing write is still in flight when C restores
                        saved[id] = value
                    }
                val a = MainWindowBounds(10, 10, 900, 700)
                bounds.resume(first, "A")
                bounds.sample((first to "A") to a)
                // B takes the window and writes A's geometry under A's character, held open.
                val restoringSecond = launch(Dispatchers.Default) { bounds.restore(second, "B") { null } }
                writing.await()
                // C shares A's character and starts cold while that write is held: it must wait, not load.
                var loaded = false
                val restoredThird =
                    async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                        bounds.restore(third, "A") {
                            loaded = true
                            saved["A"] ?: MainWindowBounds(0, 0, 100, 100) // stale pre-write geometry
                        }
                    }
                try {
                    assertFalse(loaded) // it is queued behind the write rather than reading stale data
                } finally {
                    release.complete(Unit) // the save outlives cancellation; let it finish either way
                }
                restoringSecond.join()
                assertEquals(a, restoredThird.await().bounds)
                assertFalse(loaded)
            }
        }

    @Test
    fun `a cold restore flushes a closing tab's captured resize before reading the character`() =
        runBlocking {
            withTimeout(5_000) {
                val (first, second) = List(2) { GameState() }
                val saved = mutableMapOf<String, MainWindowBounds>()
                val bounds = TabWindowBounds { id, value -> saved[id] = value }
                val group = GameWindowGroup(1, first, bounds).apply { addTab(second, select = false) }
                val old = MainWindowBounds(10, 10, 900, 700)
                val resized = MainWindowBounds(20, 20, 1100, 800)
                bounds.bind { resized } // the user resized; the observer has not sampled it yet
                val placed = bounds.restore(first, "A", { null }) { old }
                assertTrue(bounds.commit(first, placed, { true }, "A") {})
                bounds.resume(first, "A", placed)
                bounds.sample((first to "A") to old)
                val closing = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val close =
                    launch {
                        WindowGroupCloser(mutableListOf(group), Any(), {}, {}).closeTab(first) {
                            closing.complete(Unit)
                            release.await() // A's cleanup is held open: its captured resize is unwritten
                        }
                    }
                closing.await()
                assertNull(bounds.owner) // the close froze A's geometry before selecting its neighbour
                // B shares A's character and reads cold while A's captured write is still owed.
                val restoringSecond = bounds.restore(second, "A", { null }) { saved["A"] ?: old }
                assertEquals(resized, restoringSecond.bounds) // A's resize reached the record first
                assertTrue(bounds.commit(second, restoringSecond, { true }, "A") {})
                bounds.resume(second, "A", restoringSecond)
                bounds.sample((second to "A") to (restoringSecond.bounds ?: old))
                bounds.flush((second to "A") to (restoringSecond.bounds ?: old))
                release.complete(Unit)
                close.join()
                assertEquals(resized, saved["A"]) // A's captured dimensions are what the character keeps
            }
        }

    @Test
    fun `a restore released while its tab closes never takes the frozen window`() =
        runBlocking {
            withTimeout(5_000) {
                val tab = GameState()
                val bounds = TabWindowBounds { _, _ -> }
                val group = GameWindowGroup(1, tab, bounds)
                val windowState = WindowState(size = DpSize(640.dp, 480.dp), position = WindowPosition(50.dp, 60.dp))
                val loading = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val effect =
                    launch(Dispatchers.Default) {
                        placeTabWindow(
                            bounds,
                            windowState,
                            tab,
                            "A",
                            {
                                loading.complete(Unit)
                                release.await()
                                MainWindowBounds(10, 10, 900, 700)
                            },
                            // The pre-fix selection check still names this tab: only the freeze can refuse.
                            { group.activeTab === tab },
                            { null },
                        )
                    }
                loading.await()
                // The last-tab close freezes the window, then suspends in its connection cleanup.
                val closing = CompletableDeferred<Unit>()
                val cleanup = CompletableDeferred<Unit>()
                val close =
                    launch {
                        WindowGroupCloser(mutableListOf(group), Any(), {}, {}).closeGroup(group) {
                            closing.complete(Unit)
                            cleanup.await()
                        }
                    }
                closing.await()
                release.complete(Unit) // the restore finishes before the close does
                effect.join()
                assertNull(bounds.owner) // it did not restart sampling
                assertEquals(DpSize(640.dp, 480.dp), windowState.size) // nor move the window
                assertEquals(WindowPosition(50.dp, 60.dp), windowState.position)
                cleanup.complete(Unit)
                close.join()
                assertFalse(bounds.retains(tab)) // and bounds tracking released the closed tab
            }
        }

    @Test
    fun `a restore superseded while it loads neither applies its bounds nor takes the window`() =
        runBlocking {
            withTimeout(5_000) {
                val (first, second, third) = List(3) { GameState() }
                val loaded = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val bounds = TabWindowBounds { _, _ -> }
                val b = MainWindowBounds(20, 20, 500, 400)
                val c = MainWindowBounds(30, 30, 600, 500)
                second.initialBounds = WindowBounds(width = 1000)
                // B reads its own geometry while the user switches to C; its answer arrives too late.
                val restoredSecond = CompletableDeferred<RestoredTabBounds>()
                val restoringSecond =
                    launch(Dispatchers.Default) {
                        restoredSecond.complete(
                            bounds.restore(second, "B") {
                                loaded.complete(Unit)
                                release.await()
                                b
                            },
                        )
                    }
                loaded.await()
                val restoredThird = bounds.restore(third, "C") { c }
                release.complete(Unit)
                restoringSecond.join()
                val stale = restoredSecond.await()
                assertFalse(bounds.isCurrent(stale))
                assertNull(stale.bounds) // the superseded geometry never reached the window
                bounds.resume(second, "B", stale)
                assertNull(bounds.owner) // and B did not take the window from C
                assertEquals(1000, bounds.launchBoundsFor(second)?.width) // its launch geometry is still unapplied
                assertTrue(bounds.isCurrent(restoredThird))
                assertEquals(c, restoredThird.bounds)
                bounds.resume(third, "C", restoredThird)
                assertEquals(third to "C", bounds.owner)
            }
        }

    @Test
    fun `a platform axis that resolves after a tab switch never moves the window`() =
        runBlocking {
            val (first, second) = List(2) { GameState() }
            first.initialBounds = WindowBounds(width = 800, height = 600, positionX = 40) // only one axis
            val bounds = TabWindowBounds { _, _ -> }
            var active by mutableStateOf(first)
            var applied: WindowPosition? = null
            val restored = bounds.restore(first, null) { null }
            bounds.resume(first, null, restored)
            val waiting = CompletableDeferred<Unit>()
            val placed = CompletableDeferred<WindowPosition?>()
            // The production effect and its wait, held where the platform has not placed the window.
            val effect =
                launch {
                    val position =
                        platformAxisPosition(first.initialBounds, { null }, {
                            waiting.complete(Unit)
                            placed.await()
                        })
                    if (position != null) bounds.commit(first, restored, { active === first }) { applied = position }
                }
            waiting.await()
            active = second // the tab switch, before the next tab's restore or recomposition runs
            placed.complete(WindowPosition(10.dp, 20.dp))
            effect.join()
            // The restore token still names the first tab, so only the selection guard can refuse.
            assertNull(applied) // the pending effect did not take the window from the selected tab
            assertSame(second, active)
            // The same fallback still lands while its tab owns the window.
            active = first
            val restoredAgain = bounds.restore(first, null) { null }
            bounds.resume(first, null, restoredAgain)
            val position = platformAxisPosition(first.initialBounds, { null }, { WindowPosition(10.dp, 20.dp) })
            assertNotNull(position)
            assertTrue(bounds.commit(first, restoredAgain, { active === first }) { applied = position })
            assertEquals(position, applied)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `a tab switch collects the incoming tab's character afresh`() =
        runComposeUiTest {
            val first = GameState()
            val second = GameState().apply { initialBounds = WindowBounds(width = 1000) }
            val firstCharacter = MutableStateFlow<GameCharacter?>(GameCharacter("A", "TEST", "A"))
            val secondCharacter = MutableStateFlow<GameCharacter?>(null)
            val active = mutableStateOf(first)
            var collected: String? = null
            setContent {
                val tab = active.value
                collected = rememberCharacterId(tab, if (tab === first) firstCharacter else secondCharacter)
            }
            waitForIdle()
            assertEquals("A", collected)
            active.value = second // its character has not arrived yet
            waitForIdle()
            assertNull(collected) // the outgoing tab's id must not name the window now
            val saved = mutableMapOf<String, MainWindowBounds>()
            val bounds = TabWindowBounds { id, value -> saved[id] = value }
            val firstBounds = MainWindowBounds(10, 10, 900, 700)
            bounds.resume(first, "A") // A owned the window while it was on screen
            bounds.sample((first to "A") to firstBounds)
            val secondLaunch = bounds.launchBoundsFor(second)
            assertNull(bounds.restore(second, collected) { null }.bounds)
            assertNull(bounds.owner)
            assertEquals(firstBounds, saved["A"])
            assertEquals(1000, restoredWindowSize(secondLaunch, firstBounds, DpSize(640.dp, 480.dp)).width.value.toInt())
            secondCharacter.value = GameCharacter("A", "TEST", "A") // the same character as the first tab
            waitForIdle()
            assertEquals("A", collected)
            val secondBounds = bounds.restore(second, collected) { MainWindowBounds(20, 20, 500, 400) }.bounds
            assertEquals(1000, restoredWindowSize(secondLaunch, secondBounds, DpSize(640.dp, 480.dp)).width.value.toInt())
            bounds.resume(second, "A")
            bounds.sample((second to "A") to MainWindowBounds(30, 30, 600, 500))
            assertNull(bounds.launchBoundsFor(second)) // now that it has live geometry, a reselect keeps it
            assertEquals(MainWindowBounds(30, 30, 600, 500), bounds.restore(first, "A") { null }.bounds)
        }

    @Test
    fun `a newer save waits for an older one to the same character and commits last`() =
        runBlocking {
            val (first, second) = List(2) { GameState() }
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val saved = mutableListOf<MainWindowBounds>()
            var calls = 0
            val bounds =
                TabWindowBounds { _, value ->
                    if (calls++ == 0) {
                        started.complete(Unit)
                        release.await() // an older save still writing its fields
                    }
                    saved += value
                }
            val older = MainWindowBounds(10, 10, 900, 700)
            val newer = MainWindowBounds(20, 20, 500, 400)
            bounds.resume(first, "A")
            bounds.sample((first to "A") to older)
            val olderSave = launch { bounds.flush((first to "A") to older) }
            started.await()
            bounds.resume(second, "A")
            bounds.sample((second to "A") to newer)
            val newerSave = launch { bounds.flush((second to "A") to newer) }
            release.complete(Unit)
            olderSave.join()
            newerSave.join()
            assertEquals(listOf(older, newer), saved)
        }

    @Test
    fun `a closing tab's older sample does not overwrite a neighbour's newer save`() =
        runBlocking {
            val (first, second) = List(2) { GameState() }
            val saved = mutableListOf<MainWindowBounds>()
            val bounds = TabWindowBounds { _, value -> saved += value }
            val group = GameWindowGroup(1, second, bounds).apply { addTab(first, select = false) }
            val stale = MainWindowBounds(10, 10, 900, 700)
            val fresh = MainWindowBounds(20, 20, 500, 400)
            bounds.resume(second, "A")
            bounds.sample((second to "A") to stale)
            val closing = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val job =
                launch {
                    WindowGroupCloser(mutableListOf(group), Any(), {}, {}).closeTab(second) {
                        closing.complete(Unit)
                        release.await()
                    }
                }
            closing.await()
            group.selectTab(first) // the neighbour takes the window and saves while the close waits
            bounds.resume(first, "A")
            bounds.sample((first to "A") to fresh)
            bounds.flush((first to "A") to fresh)
            release.complete(Unit)
            job.join()
            assertEquals(listOf(fresh), saved) // the stale sample was dropped under the lock
        }

    @Test
    fun `launch geometry is applied only when a tab first takes the window`() =
        runBlocking {
            val first = GameState().apply { initialBounds = WindowBounds(width = 1000) }
            val second = GameState()
            val bounds = TabWindowBounds { _, _ -> }
            assertEquals(1000, bounds.launchBoundsFor(first)?.width)
            val restored = bounds.restore(first, null) { null } // the dashboard has no character to save geometry against
            assertEquals(1000, restored.launchBounds?.width) // offered with the placement ...
            assertTrue(bounds.commit(first, restored, { true }) { }) // ... and consumed by it
            bounds.resume(first, null)
            bounds.restore(second, null) { null }
            bounds.resume(second, null)
            assertNull(bounds.launchBoundsFor(first))
        }

    @Test
    fun `a character's saved record fills only the axes the launch left alone`() =
        runBlocking {
            val tab = GameState().apply { initialBounds = WindowBounds(width = 1000) }
            val bounds = TabWindowBounds { _, _ -> }
            // The platform has placed the window: its live geometry outranks the character's saved axes.
            val windowState = WindowState(size = DpSize(640.dp, 480.dp), position = WindowPosition(50.dp, 60.dp))
            // The dashboard is placed from the forwarded launch before a character names the window.
            placeTabWindow(bounds, windowState, tab, null, { null }, { true }, { null })
            assertEquals(
                1000,
                windowState.size.width.value
                    .toInt(),
            )
            // Login identifies the character; its saved record conflicts with the launched width and live ones.
            placeTabWindow(bounds, windowState, tab, "char-1", { MainWindowBounds(10, 10, 500, 400) }, { true }, { null })
            assertEquals(
                1000,
                windowState.size.width.value
                    .toInt(),
            ) // the launch width stayed
            assertEquals(
                400,
                windowState.size.height.value
                    .toInt(),
            ) // saved filled the height it omitted
            assertEquals(WindowPosition(10.dp, 10.dp), windowState.position) // saved filled the position it omitted
        }

    @Test
    fun `identifying a character after a launch resize keeps the live geometry`() =
        runBlocking {
            val tab = GameState().apply { initialBounds = WindowBounds(width = 1000) }
            val bounds = TabWindowBounds { _, _ -> }
            val windowState = WindowState(size = DpSize(640.dp, 480.dp))
            placeTabWindow(bounds, windowState, tab, null, { null }, { true }, { null })
            assertEquals(
                1000,
                windowState.size.width.value
                    .toInt(),
            )
            windowState.size = DpSize(900.dp, 700.dp) // the user resizes the dashboard
            placeTabWindow(bounds, windowState, tab, "char-1", { null }, { true }, { null })
            assertEquals(
                900,
                windowState.size.width.value
                    .toInt(),
            )
        }

    @Test
    fun `identification while a lone axis waits for native placement keeps the requested axis`() =
        runBlocking {
            val tab = GameState().apply { initialBounds = WindowBounds(positionX = 500) }
            val bounds = TabWindowBounds { _, _ -> }
            val windowState = WindowState(size = DpSize(640.dp, 480.dp))
            val placed = Channel<CompletableDeferred<WindowPosition>>(Channel.UNLIMITED)

            suspend fun place(characterId: String?) =
                placeTabWindow(bounds, windowState, tab, characterId, { null }, { true }) {
                    CompletableDeferred<WindowPosition>().also { placed.send(it) }.await()
                }
            val dashboard = launch { place(null) } // the window is placed before a character names it
            val firstPlacement = placed.receive() // waiting for the platform's other axis
            val identified = launch { place("char-1") } // the login names the tab without switching it
            val secondPlacement = placed.receive()
            firstPlacement.complete(WindowPosition(30.dp, 40.dp))
            secondPlacement.complete(WindowPosition(30.dp, 40.dp))
            dashboard.join()
            identified.join()
            // The axis named at launch survives the identification, next to the platform's own one.
            assertEquals(WindowPosition(500.dp, 40.dp), windowState.position)
        }

    @Test
    fun `a tab identifying in the background returns to the width the window last showed, not its own`() =
        runBlocking {
            val first = GameState().apply { initialBounds = WindowBounds(width = 1000) }
            val second = GameState().apply { initialBounds = WindowBounds(width = 700) }
            val bounds = TabWindowBounds { _, _ -> }
            // Native placement is still pending: the first tab's size must be captured anyway.
            val windowState = WindowState(size = DpSize(640.dp, 480.dp))
            var active = first
            // Both launch while selected, so the shared window ends up showing the second's width.
            placeTabWindow(bounds, windowState, first, null, { null }, { active === first }, { null })
            windowState.size = DpSize(1100.dp, 700.dp) // the user resizes the first tab before leaving it
            active = second
            placeTabWindow(bounds, windowState, second, null, { null }, { active === second }, { null })
            assertEquals(
                700,
                windowState.size.width.value
                    .toInt(),
            )
            // Its character arrives while the second tab is selected: the identify must not take the window.
            placeTabWindow(bounds, windowState, first, "char-1", { null }, { active === first }, { null })
            assertEquals(
                700,
                windowState.size.width.value
                    .toInt(),
            )
            // Selecting the first tab shows the width the window last showed, the second's, not its own
            active = first
            placeTabWindow(bounds, windowState, first, "char-1", { null }, { active === first }, { null })
            assertEquals(
                700,
                windowState.size.width.value
                    .toInt(),
            )
        }

    @Test
    fun `a lone launch axis survives a switch away and publishes no fabricated position`() =
        runBlocking {
            for (launch in listOf(WindowBounds(positionX = 500), WindowBounds(positionY = 300))) {
                val tab = GameState().apply { initialBounds = launch }
                val other = GameState()
                val saved = mutableMapOf<String, MainWindowBounds>()
                val bounds = TabWindowBounds { id, value -> saved[id] = value }
                val windowState = WindowState(size = DpSize(640.dp, 480.dp))
                // Production's own observer: every emitted geometry is sampled for the next save.
                val observer =
                    launch(Dispatchers.Unconfined) {
                        bounds.observe { windowState.currentBounds() }.collect { bounds.sample(it) }
                    }
                try {
                    val platform = CompletableDeferred<WindowPosition>()
                    val waiting = CompletableDeferred<Unit>()
                    var active = tab
                    val placing =
                        launch {
                            placeTabWindow(bounds, windowState, tab, "char-1", { null }, { active === tab }) {
                                waiting.complete(Unit)
                                platform.await()
                            }
                        }
                    // Identified, waiting for the platform's other axis; bounded so a lost axis fails, not hangs.
                    withTimeout(5_000) { waiting.await() }
                    Snapshot.sendApplyNotifications()
                    assertNull(bounds.owner) // the lone axis is still pending: nothing is published
                    active = other // the user switches away before the platform places the window
                    bounds.restore(other, null) { null }
                    Snapshot.sendApplyNotifications()
                    assertTrue(saved.isEmpty()) // a fabricated zero never reached the character
                    platform.complete(WindowPosition(30.dp, 40.dp)) // too late: its tab no longer owns it
                    placing.join()
                    assertEquals(WindowPosition.PlatformDefault, windowState.position) // the stale write did not land
                    // Selecting it again still requests the launched axis; only the platform's other axis completes it.
                    active = tab
                    placeTabWindow(bounds, windowState, tab, "char-1", { null }, { active === tab }) {
                        WindowPosition(30.dp, 40.dp)
                    }
                    Snapshot.sendApplyNotifications()
                    val (x, y) = if (launch.positionX != null) 500 to 40 else 30 to 300
                    assertEquals(WindowPosition(x.dp, y.dp), windowState.position)
                    bounds.restore(other, "char-2") { null } // switching away saves what the tab showed
                    assertEquals(MainWindowBounds(x, y, 640, 480), saved["char-1"])
                } finally {
                    observer.cancelAndJoin()
                }
            }
        }

    @Test
    fun `a drag on the active tab is saved under every member character`() =
        runBlocking {
            val (first, second) = List(2) { GameState() }
            val saved = mutableMapOf<String, MainWindowBounds>()
            val bounds = TabWindowBounds { id, value -> saved[id] = value }
            bounds.restore(first, "A") { null }
            bounds.resume(first, "A")
            bounds.restore(second, "B") { null }
            bounds.resume(second, "B")
            val g = MainWindowBounds(10, 10, 900, 700)
            bounds.sample((second to "B") to g)
            bounds.flush((second to "B") to g)
            assertEquals(g, saved["A"])
            assertEquals(g, saved["B"])
            assertFalse(saved.containsKey("C"))
        }

    @Test
    fun `two tabs on one character save that character once per sample`() =
        runBlocking {
            val (first, second) = List(2) { GameState() }
            val writes = mutableListOf<Pair<String, MainWindowBounds>>()
            val bounds = TabWindowBounds { id, value -> writes += id to value }
            bounds.restore(first, "A") { null }
            bounds.resume(first, "A")
            bounds.restore(second, "A") { null }
            bounds.resume(second, "A")
            val g = MainWindowBounds(10, 10, 900, 700)
            bounds.sample((second to "A") to g)
            bounds.flush((second to "A") to g)
            assertEquals(1, writes.count { it.first == "A" })
        }

    @Test
    fun `a closed tab's character is no longer written`() =
        runBlocking {
            val (first, second) = List(2) { GameState() }
            val saved = mutableMapOf<String, MainWindowBounds>()
            val bounds = TabWindowBounds { id, value -> saved[id] = value }
            bounds.restore(first, "A") { null }
            bounds.resume(first, "A")
            bounds.restore(second, "B") { null }
            bounds.resume(second, "B")
            val g = MainWindowBounds(10, 10, 900, 700)
            bounds.sample((second to "B") to g)
            bounds.flush((second to "B") to g)
            assertEquals(g, saved["B"])
            bounds.forget(second)
            bounds.resume(first, "A")
            val newer = MainWindowBounds(20, 20, 1000, 800)
            bounds.sample((first to "A") to newer)
            bounds.flush((first to "A") to newer)
            assertEquals(newer, saved["A"])
            assertEquals(g, saved["B"])
        }

    @Test
    fun `a sample already saved is not written again`() =
        runBlocking {
            val first = GameState()
            val writes = mutableListOf<Pair<String, MainWindowBounds>>()
            val bounds = TabWindowBounds { id, value -> writes += id to value }
            bounds.restore(first, "A") { null }
            bounds.resume(first, "A")
            val g = MainWindowBounds(10, 10, 900, 700)
            bounds.sample((first to "A") to g)
            bounds.flush((first to "A") to g)
            bounds.flush((first to "A") to g)
            assertEquals(1, writes.count { it.first == "A" })
        }

    @Test
    fun `a cold read on one character never writes another character's pending sample`() =
        runBlocking {
            val (first, second, third) = List(3) { GameState() }
            val saved = mutableMapOf<String, MainWindowBounds>()
            val bounds = TabWindowBounds { id, value -> saved[id] = value }
            bounds.restore(first, "A") { null }
            bounds.resume(first, "A")
            val g = MainWindowBounds(10, 10, 900, 700)
            bounds.sample((first to "A") to g)
            bounds.resume(second, "B") // first's sample stays pending while second takes over
            bounds.restore(third, "B") { null }
            assertTrue(saved.isEmpty()) // first's sample belongs to A, not B
        }

    @Test
    fun `a flush for one character never writes another character's pending sample`() =
        runBlocking {
            val (first, second) = List(2) { GameState() }
            val saved = mutableMapOf<String, MainWindowBounds>()
            val bounds = TabWindowBounds { id, value -> saved[id] = value }
            bounds.resume(first, "A")
            val a = MainWindowBounds(10, 10, 900, 700)
            bounds.sample((first to "A") to a)
            bounds.resume(second, "B")
            val b = MainWindowBounds(20, 20, 900, 700)
            bounds.sample((second to "B") to b)
            bounds.flushCharacterLocked("A")
            assertEquals(a, saved["A"])
            assertFalse(saved.containsKey("B"))
        }
}
