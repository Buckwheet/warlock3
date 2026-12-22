package warlockfe.warlock3.compose.ui.dashboard

import warlockfe.warlock3.core.sge.ConnectionProxySettings
import warlockfe.warlock3.core.sge.StoredConnection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private fun conn(id: String) =
    StoredConnection(
        id = id,
        name = id.uppercase(),
        username = "acct",
        password = "pw",
        character = "char-$id",
        code = "C",
        proxySettings = ConnectionProxySettings.NONE,
    )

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

    @Test
    fun `tickedCount counts only ticks of listed connections`() {
        val selection = MultiLaunchSelection()
        selection.toggle("a")
        selection.toggle("zz")
        assertEquals(1, selection.tickedCount(listOf(conn("a"), conn("b"))))
    }

    @Test
    fun `tickedCount is zero when every tick is for an unlisted connection`() {
        val selection = MultiLaunchSelection()
        selection.toggle("zz")
        assertEquals(0, selection.tickedCount(listOf(conn("a"))))
    }

    @Test
    fun `tickedCount on an empty list is zero even with ticks`() {
        val selection = MultiLaunchSelection()
        selection.toggle("a")
        assertEquals(0, selection.tickedCount(emptyList()))
    }

    @Test
    fun `tickedCount counts every listed tick`() {
        val selection = MultiLaunchSelection()
        selection.toggle("a")
        selection.toggle("b")
        assertEquals(2, selection.tickedCount(listOf(conn("a"), conn("b"), conn("c"))))
    }

    @Test
    fun `tickedCount excludes a ticked connection whose mode no longer supports multi launch`() {
        val selection = MultiLaunchSelection()
        selection.toggle("a")
        selection.toggle("b")
        val connections = listOf(conn("a").copy(lichVm = true), conn("b"))
        assertEquals(1, selection.tickedCount(connections))
    }

    @Test
    fun `tickedCount is zero with no ticks`() {
        val selection = MultiLaunchSelection()
        assertEquals(0, selection.tickedCount(listOf(conn("a"))))
    }
}
