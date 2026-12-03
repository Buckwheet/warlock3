package warlockfe.warlock3.app

import warlockfe.warlock3.compose.desktop.ui.game.DesktopDockHost
import warlockfe.warlock3.compose.model.GameState
import com.seanproctor.docking.model.DockRegion
import warlockfe.warlock3.compose.ui.game.NoMirrorOrder
import warlockfe.warlock3.compose.ui.game.RememberedSpot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertNull


private fun sampleSpot(): RememberedSpot = RememberedSpot(listOf("Bob"), DockRegion.East, 0.3f)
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

    @Test
    fun `a fresh group remembers no mirror spot`() {
        assertNull(GameWindowGroup(1, GameState()).spotOf("Alice"))
    }

    @Test
    fun `a spot recorded for a character is returned for that character`() {
        val group = GameWindowGroup(1, GameState())
        val s = sampleSpot()
        group.recordSpot("Alice", s)
        assertEquals(s, group.spotOf("Alice"))
    }

    @Test
    fun `a later spot for the same character replaces the earlier one`() {
        val group = GameWindowGroup(1, GameState())
        val s1 = sampleSpot()
        val s2 = RememberedSpot(listOf("Carol"), DockRegion.West, 0.5f)
        group.recordSpot("Alice", s1)
        group.recordSpot("Alice", s2)
        assertEquals(s2, group.spotOf("Alice"))
    }

    @Test
    fun `two characters' spots do not mix`() {
        val group = GameWindowGroup(1, GameState())
        val a = sampleSpot()
        val b = RememberedSpot(listOf("Dave"), DockRegion.North, 0.7f)
        group.recordSpot("Alice", a)
        group.recordSpot("Bob", b)
        assertEquals(a, group.spotOf("Alice"))
        assertEquals(b, group.spotOf("Bob"))
        assertNull(group.spotOf("Carol"))
    }

    @Test
    fun `a spot is keyed by character name, not by mirror window name`() {
        val group = GameWindowGroup(1, GameState())
        val s = sampleSpot()
        group.recordSpot("Alice", s)
        assertNull(group.spotOf("group-uberbar-0"))
        assertEquals(s, group.spotOf("Alice"))
    }

    @Test
    fun `the spot survives a leader change`() {
        val a = GameState()
        val b = GameState()
        val c = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        sources[c] = FakePanelSource("C")
        val group = groupOf(a, b, c, sources = sources)
        group.setLeader(a)
        val s = sampleSpot()
        group.recordSpot("B", s)
        group.setLeader(b)
        group.setLeader(null)
        group.setLeader(a)
        assertEquals(s, group.spotOf("B"))
    }

    @Test
    fun `the no-order default remembers no spot`() {
        val s = sampleSpot()
        NoMirrorOrder.recordSpot("Alice", s)
        assertNull(NoMirrorOrder.spotOf("Alice"))
    }
}
