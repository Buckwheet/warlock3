package warlockfe.warlock3.compose.desktop.ui.game

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MirrorToggleTest {
    @Test
    fun `the toggle reports the named mirror's new state to the leader item`() {
        val recorded = mutableListOf<Pair<String, Boolean>>()
        val leader =
            LeaderItem(
                checked = false,
                onToggle = {},
                onSetMirrorShown = { name, shown -> recorded.add(name to shown) },
            )
        mirrorToggle(leader, "B")(false)
        assertEquals(listOf("B" to false), recorded)
    }

    @Test
    fun `the toggle reports only its own mirror`() {
        val recorded = mutableListOf<Pair<String, Boolean>>()
        val leader =
            LeaderItem(
                checked = false,
                onToggle = {},
                onSetMirrorShown = { name, shown -> recorded.add(name to shown) },
            )
        mirrorToggle(leader, "B")(true)
        assertEquals(listOf("B" to true), recorded)
        assertTrue(recorded.none { it.first == "C" })
    }

    @Test
    fun `a toggle with no leader item does nothing`() {
        val recorded = mutableListOf<Pair<String, Boolean>>()
        mirrorToggle(null, "B")(true) // must not throw
        assertTrue(recorded.isEmpty())
    }

    @Test
    fun `a leader item has no mirrors unless given some`() {
        assertTrue(LeaderItem(checked = false, onToggle = {}).mirrors.isEmpty())
        val entries = listOf(MirrorEntry("A", true), MirrorEntry("B", false))
        assertEquals(entries, LeaderItem(checked = false, onToggle = {}, mirrors = entries).mirrors)
    }

    @Test
    fun `the UberBars category starts expanded`() {
        assertTrue(MIRRORS_EXPANDED_BY_DEFAULT)
    }
}
