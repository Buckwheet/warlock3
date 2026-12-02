package warlockfe.warlock3.compose.ui.dashboard

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MultiLaunchSelectionTest {
    @Test
    fun `toggling an id selects it`() {
        val selection = MultiLaunchSelection()
        selection.toggle("a")
        assertTrue(selection.isSelected("a"))
        assertEquals(setOf("a"), selection.selectedIds)
    }

    @Test
    fun `toggling a selected id again unselects it`() {
        val selection = MultiLaunchSelection()
        selection.toggle("a")
        selection.toggle("a")
        assertFalse(selection.isSelected("a"))
        assertEquals(emptySet(), selection.selectedIds)
    }

    @Test
    fun `toggling one id does not select another`() {
        val selection = MultiLaunchSelection()
        selection.toggle("a")
        assertFalse(selection.isSelected("b"))
    }

    @Test
    fun `clear removes every selection`() {
        val selection = MultiLaunchSelection()
        selection.toggle("a")
        selection.toggle("b")
        selection.clear()
        assertEquals(emptySet(), selection.selectedIds)
    }

    @Test
    fun `clear on an empty selection stays empty`() {
        val selection = MultiLaunchSelection()
        selection.clear()
        assertEquals(emptySet(), selection.selectedIds)
    }
}
