package warlockfe.warlock3.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.model.WindowBounds
import warlockfe.warlock3.core.client.GameCharacter
import warlockfe.warlock3.core.prefs.repositories.MainWindowBounds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
            val (first, second) = List(2) { GameState() }
            val saved = mutableMapOf<String, MainWindowBounds>()
            val bounds = TabWindowBounds { id, value -> saved[id] = value }
            val a = MainWindowBounds(10, 10, 900, 700)
            val b = MainWindowBounds(20, 20, 500, 400)
            var geometry by mutableStateOf(a)
            val bLoaded = CompletableDeferred<MainWindowBounds?>()
            val bReading = CompletableDeferred<Unit>()

            fun apply() = Snapshot.sendApplyNotifications()
            val emitted = mutableListOf<Pair<BoundsOwner, MainWindowBounds>?>()
            val observer =
                launch(Dispatchers.Unconfined) {
                    bounds.observe { geometry }.collect { emitted += it.also(bounds::sample) }
                }
            bounds.restore(first, "A") { null }
            bounds.resume(first, "A")
            apply()
            assertEquals(listOf(null, (first to "A") to a), emitted) // a change of owner alone emits

            val reading =
                launch {
                    bounds.restore(second, "A") {
                        bReading.complete(Unit)
                        bLoaded.await()
                    }
                    bounds.resume(second, "A")
                }
            bReading.await()
            apply()
            assertEquals(a, saved["A"]) // the outgoing geometry was written under its own id
            bounds.sample((second to "A") to a) // the observer would never attribute this to the second tab
            bounds.flush((second to "A") to a)
            assertEquals(a, saved["A"]) // the incoming tab cannot claim the outgoing tab's window

            reading.cancelAndJoin()
            assertEquals(a, bounds.restore(first, "A") { null })
            bounds.resume(first, "A")
            apply()
            assertEquals(a, saved["A"])

            // The second tab's geometry is kept for the second tab, though it shares A's character.
            geometry = b
            assertEquals(b, bounds.restore(second, "A") { b })
            bounds.resume(second, "A")
            apply()
            bounds.sample((second to "A") to b)
            bounds.flush((second to "A") to b)
            assertEquals(b, saved["A"])
            assertEquals(a, bounds.restore(first, "A") { null }) // the first tab still gets its own bounds
            // A tab's launch bounds still win over anything saved for its character...
            assertEquals(1000, restoredWindowSize(WindowBounds(width = 1000), b, DpSize(640.dp, 480.dp)).width.value.toInt())
            assertNull(bounds.launchBoundsFor(first)) // but a tab with live geometry keeps it when reselected
            observer.cancelAndJoin()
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
            // The geometry follows the collected id, as Main.kt's restore effect does.
            val saved = mutableMapOf<String, MainWindowBounds>()
            val bounds = TabWindowBounds { id, value -> saved[id] = value }
            val firstBounds = MainWindowBounds(10, 10, 900, 700)
            bounds.resume(first, "A") // A owned the window while it was on screen
            bounds.sample((first to "A") to firstBounds)
            assertNull(bounds.restore(second, collected) { null })
            assertNull(bounds.owner)
            assertEquals(firstBounds, saved["A"])
            // The incoming tab's explicit launch width wins even while its character is unknown.
            assertEquals(1000, restoredWindowSize(bounds.launchBoundsFor(second), firstBounds, DpSize(640.dp, 480.dp)).width.value.toInt())

            secondCharacter.value = GameCharacter("A", "TEST", "A") // the same character as the first tab
            waitForIdle()
            assertEquals("A", collected)
            val secondBounds = bounds.restore(second, collected) { MainWindowBounds(20, 20, 500, 400) }
            assertEquals(1000, restoredWindowSize(bounds.launchBoundsFor(second), secondBounds, DpSize(640.dp, 480.dp)).width.value.toInt())
            bounds.resume(second, "A")
            bounds.sample((second to "A") to MainWindowBounds(30, 30, 600, 500))
            assertNull(bounds.launchBoundsFor(second)) // now that it has live geometry, a reselect keeps it
            // Switching back restores the first tab's own geometry, not the second tab's.
            assertEquals(firstBounds, bounds.restore(first, "A") { null })
        }
}
