package warlockfe.warlock3.app

import warlockfe.warlock3.compose.model.GameState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MultiLaunchTabsTest {
    private fun groupWithFirst(): Pair<GameWindowGroup, GameState> {
        val first = GameState(startupConnection = null)
        val group = GameWindowGroup(1, first)
        return group to first
    }

    @Test
    fun `openTab adds a tab, links it to the group, and keeps the active tab`() {
        val (group, first) = groupWithFirst()
        assertSame(group, first.multiLaunchTabs)
        val newTab = group.openTab()
        assertEquals(2, group.tabs.size)
        assertSame(group, newTab.multiLaunchTabs)
        assertSame(first, group.activeTab)
    }

    @Test
    fun `select makes the given tab active`() {
        val (group, first) = groupWithFirst()
        val second = GameState(startupConnection = null)
        group.addTab(second, select = false)
        group.select(second)
        assertSame(second, group.activeTab)
    }

    @Test
    fun `select of a tab outside the group leaves the active tab alone`() {
        val (group, first) = groupWithFirst()
        val outsider = GameState(startupConnection = null)
        group.select(outsider)
        assertSame(first, group.activeTab)
    }

    @Test
    fun `alreadyConnected is empty for a fresh group with no launched ids`() {
        val (group, _) = groupWithFirst()
        assertTrue(group.alreadyConnected().isEmpty())
    }

    @Test
    fun `alreadyConnected ignores a tab that has a launched id but is on the dashboard`() {
        val (group, first) = groupWithFirst()
        first.launchedConnectionId = "a"
        assertFalse(group.alreadyConnected().contains("a"))
    }

    @Test
    fun `alreadyConnected ignores a connected-looking tab that has no launched id`() {
        val (group, first) = groupWithFirst()
        assertEquals(emptySet(), group.alreadyConnected())
    }

    @Test
    fun `discardTab removes the tab it is given and keeps the others`() {
        val (group, first) = groupWithFirst()
        val second = group.openTab()
        group.discardTab(second)
        assertEquals(listOf(first), group.tabs.toList())
    }

    @Test
    fun `discardTab of the active tab makes the home tab active again`() {
        val (group, first) = groupWithFirst()
        val second = group.openTab()
        group.select(second)
        group.discardTab(second)
        assertSame(first, group.activeTab)
    }

    @Test
    fun `discardTab of an inactive tab leaves the active tab alone`() {
        val (group, first) = groupWithFirst()
        val second = group.openTab()
        val third = group.openTab()
        group.select(third)
        group.discardTab(second)
        assertSame(third, group.activeTab)
        assertEquals(listOf(first, third), group.tabs.toList())
    }

    @Test
    fun `discardTab of a tab the group does not hold changes nothing`() {
        val (group, first) = groupWithFirst()
        val other = GameState(startupConnection = null)
        group.discardTab(other)
        assertEquals(1, group.tabs.size)
        assertSame(first, group.activeTab)
    }

    @Test
    fun `theGroupIsTheCommandBroadcastOfItsFirstTab`() {
        val (group, first) = groupWithFirst()
        assertSame(group, first.commandBroadcast)
    }

    @Test
    fun `aTabOpenedInTheGroupHasTheGroupAsItsCommandBroadcast`() {
        val (group, _) = groupWithFirst()
        val tab = group.openTab()
        assertSame(group, tab.commandBroadcast)
    }

    @Test
    fun `aTabOutsideTheGroupHasNoCommandBroadcast`() {
        assertNull(GameState().commandBroadcast)
    }

    @Test
    fun `addingAGroupTabLeavesTheFirstTabsBroadcastAlone`() {
        val (group, first) = groupWithFirst()
        val newTab = group.openTab()
        assertSame(group, first.commandBroadcast)
        assertSame(group, newTab.commandBroadcast)
    }
}
