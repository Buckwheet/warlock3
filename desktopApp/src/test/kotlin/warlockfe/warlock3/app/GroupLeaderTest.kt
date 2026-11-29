package warlockfe.warlock3.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.ui.game.PanelSource
import warlockfe.warlock3.core.client.PanelObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/** A panel source the test drives: its character name and each panel's objects are flows it holds. */
internal class FakePanelSource(
    name: String? = "Sibling",
) : PanelSource {
    override val characterName = MutableStateFlow<String?>(name)
    private val panels = mutableMapOf<String, MutableStateFlow<List<PanelObject>>>()

    fun panel(id: String): MutableStateFlow<List<PanelObject>> = panels.getOrPut(id) { MutableStateFlow(emptyList()) }

    override fun panelObjects(id: String): StateFlow<List<PanelObject>> = panel(id)
}

/** A group whose tabs' sources come only from [sources]: a tab with no entry offers none. */
internal fun groupOf(
    vararg tabs: GameState,
    sources: MutableMap<GameState, FakePanelSource>,
): GameWindowGroup =
    GameWindowGroup(1, tabs.first(), panelSourceOf = { sources[it] }).apply {
        tabs.drop(1).forEach { addTab(it, select = false) }
    }

class GroupLeaderTest {
    @Test
    fun `no tab is leader until one is chosen`() {
        val a = GameState()
        val b = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        val group = groupOf(a, b, sources = sources)
        assertNull(group.leaderTab)
        assertNull(group.storedLeader)
    }

    @Test
    fun `a live member chosen as leader is the leader`() {
        val a = GameState()
        val b = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        val group = groupOf(a, b, sources = sources)
        group.setLeader(a)
        assertSame(a, group.leaderTab)
    }

    @Test
    fun `a tab outside the group is ignored as leader`() {
        val a = GameState()
        val b = GameState()
        val outsider = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        val group = groupOf(a, b, sources = sources)
        group.setLeader(a)
        group.setLeader(outsider)
        assertSame(a, group.leaderTab)
        assertSame(a, group.storedLeader)
    }

    @Test
    fun `setLeader ignores a closing tab and keeps the live leader`() {
        val a = GameState()
        val b = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        val group = groupOf(a, b, sources = sources)
        group.setLeader(a)
        b.beginClose()
        group.setLeader(b)
        assertSame(a, group.leaderTab)
        assertSame(a, group.storedLeader)
    }

    @Test
    fun `a leader that closes or loses its source is no longer the leader`() {
        // (i) Closing the leader makes it not leader, but storedLeader still names it.
        val a = GameState()
        val b = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        val group = groupOf(a, b, sources = sources)
        group.setLeader(a)
        a.beginClose()
        assertNull(group.leaderTab)
        // (ii) Removing the source also hides it from leaderTab.
        val group2 = groupOf(a, b, sources = sources)
        sources.remove(a)
        group2.setLeader(a)
        assertNull(group2.leaderTab)
    }

    @Test
    fun `closing the leader tab releases the stored leader`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B")
            val group = groupOf(a, b, sources = sources)
            group.setLeader(a)
            group.closeTab(a)
            assertNull(group.storedLeader)
            assertNull(group.leaderTab)
        }

    @Test
    fun `closing a sibling keeps the leader`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B")
            val group = groupOf(a, b, sources = sources)
            group.setLeader(a)
            group.closeTab(b)
            assertSame(a, group.storedLeader)
        }

    @Test
    fun `closeTabs releases the stored leader before the first close runs`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B")
            val group = groupOf(a, b, sources = sources)
            group.setLeader(a)
            var closes = 0
            group.closeTabs { tab ->
                assertNull(group.storedLeader)
                closes++
            }
            assertEquals(2, closes)
            assertNull(group.storedLeader)
        }
}
