package warlockfe.warlock3.compose.desktop.ui.game

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class GroupLeaderLabelTest {
    @Test
    fun `the label leads with a check mark only when the leader is checked`() {
        assertEquals("\u2713 Group leader", groupLeaderLabel(true))
    }

    @Test
    fun `an unchecked leader item has no check mark`() {
        val label = groupLeaderLabel(false)
        assertEquals("Group leader", label)
        assertFalse(label.contains("\u2713"))
    }

    @Test
    fun `the label keeps the plain name for an unchecked item even when the text is compared exactly`() {
        assertNotEquals(groupLeaderLabel(false), groupLeaderLabel(true))
        assertTrue(groupLeaderLabel(true).endsWith("Group leader"))
    }

    // The item's text lives inside a Jewel menu content lambda, which this module's jvmTest JVM
    // (21, vs Jewel's 25) cannot render. Guard the wiring instead: the item must draw the label.
    @Test
    fun `the menu item draws the label text`() {
        val source =
            File("src/jvmMain/kotlin/warlockfe/warlock3/compose/desktop/ui/game/DesktopGameDocking.kt").readText()
        assertTrue(
            source.contains("Text(groupLeaderLabel(leaderItem.checked))"),
            "the Group leader item must draw groupLeaderLabel(leaderItem.checked)",
        )
    }
}
