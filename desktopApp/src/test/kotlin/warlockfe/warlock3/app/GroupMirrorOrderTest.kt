package warlockfe.warlock3.app

import warlockfe.warlock3.compose.desktop.ui.game.DesktopDockHost
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.ui.game.NoMirrorOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class GroupMirrorOrderTest {
    @Test
    fun `a fresh group records no order`() {
        val group = GameWindowGroup(1, GameState())
        assertEquals(emptyList(), group.recorded())
    }

    @Test
    fun `a recorded order is kept`() {
        val group = GameWindowGroup(1, GameState())
        group.record(listOf("B", "A"))
        assertEquals(listOf("B", "A"), group.recorded())
    }

    @Test
    fun `a later record replaces the earlier one`() {
        val group = GameWindowGroup(1, GameState())
        group.record(listOf("B", "A"))
        group.record(listOf("C"))
        assertEquals(listOf("C"), group.recorded())
    }

    @Test
    fun `the order survives a leader change`() {
        val a = GameState()
        val b = GameState()
        val c = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        sources[c] = FakePanelSource("C")
        val group = groupOf(a, b, c, sources = sources)
        group.setLeader(a)
        group.record(listOf("B"))
        group.setLeader(b)
        group.setLeader(null)
        group.setLeader(a)
        assertEquals(listOf("B"), group.recorded())
    }

    @Test
    fun `the leader's dock host carries the group's order`() {
        val a = GameState()
        val b = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        val group = groupOf(a, b, sources = sources)
        group.setLeader(a)
        assertSame(group, group.dockHost(a).mirrorOrder)
    }

    @Test
    fun `a dock host with no leader carries no order`() {
        assertSame(NoMirrorOrder, DesktopDockHost().mirrorOrder)
    }
}
