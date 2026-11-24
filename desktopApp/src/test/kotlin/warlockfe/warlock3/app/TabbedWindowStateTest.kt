package warlockfe.warlock3.app

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import warlockfe.warlock3.compose.model.GameState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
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
}
