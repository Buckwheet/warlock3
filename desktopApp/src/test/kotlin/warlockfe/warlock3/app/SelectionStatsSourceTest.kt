package warlockfe.warlock3.app

import androidx.compose.ui.text.AnnotatedString
import warlockfe.warlock3.compose.ui.window.WindowSelection
import warlockfe.warlock3.compose.ui.window.WindowSelectionController
import warlockfe.warlock3.compose.ui.window.WindowSelectionRegistry
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SelectionStatsSourceTest {
    private val unregisters = mutableListOf<() -> Unit>()

    @AfterTest
    fun unregisterAll() {
        unregisters.forEach { it() }
        unregisters.clear()
    }

    private fun register(
        windowName: String,
        selection: WindowSelection,
    ) {
        val controller = WindowSelectionController()
        controller.register(windowName, selection)
        unregisters += WindowSelectionRegistry.register(controller) { windowName }
    }

    @Test
    fun `selectionStatsOf reports the selected line count and the pinned serial range`() {
        val stats = selectionStatsOf("Main", FakeSelection(listOf(AnnotatedString("a"), AnnotatedString("b")), setOf(9L, 5L, 7L)))
        assertTrue(stats.hasSelection)
        assertEquals(2, stats.selectedLineCount)
        assertEquals(3, stats.pinnedRowCount)
        assertEquals(5L, stats.oldestSerial)
        assertEquals(9L, stats.newestSerial)
    }

    @Test
    fun `hasSelection is false when no text is selected`() {
        val stats = selectionStatsOf("Main", FakeSelection(emptyList(), setOf(1L)))
        assertFalse(stats.hasSelection)
        assertEquals(0, stats.selectedLineCount)
    }

    @Test
    fun `a single pinned row gives equal oldest and newest serials`() {
        val stats = selectionStatsOf("Main", FakeSelection(listOf(AnnotatedString("a")), setOf(4L)))
        assertEquals(4L, stats.oldestSerial)
        assertEquals(4L, stats.newestSerial)
    }

    @Test
    fun `no pinned rows give null serials and a zero count`() {
        val stats = selectionStatsOf("Main", FakeSelection(listOf(AnnotatedString("a")), emptySet()))
        assertNull(stats.oldestSerial)
        assertNull(stats.newestSerial)
        assertEquals(0, stats.pinnedRowCount)
    }

    @Test
    fun `selectionStatsOf carries only the window name as a string`() {
        val stats = selectionStatsOf("Main", FakeSelection(listOf(AnnotatedString("SECRET")), setOf(4L)))
        val body = uncaughtExceptionBody(RuntimeException("x"), "AWT-EventQueue-0", stats, null, null, 1234L)
        val sel = body["selection"] as kotlinx.serialization.json.JsonObject
        assertEquals("Main", (sel["windowName"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertFalse(sel.toString().contains("SECRET"))
    }

    @Test
    fun `liveSelectionStats is null when no window is registered`() {
        assertNull(liveSelectionStats())
    }

    @Test
    fun `liveSelectionStats reads the selected window's selection`() {
        register("Main", FakeSelection(listOf(AnnotatedString("a")), setOf(1L)))
        val stats = liveSelectionStats()
        assertEquals("Main", stats?.windowName)
    }

    @Test
    fun `liveSelectionStats skips a window with no selection and returns the next one`() {
        val other = WindowSelectionController()
        unregisters += WindowSelectionRegistry.register(other) { "Other" }
        register("Main", FakeSelection(listOf(AnnotatedString("a")), setOf(1L)))
        val stats = liveSelectionStats()
        assertEquals("Main", stats?.windowName)
    }

    @Test
    fun `liveSelectionStats is null when a selection read throws`() {
        register("Main", FakeSelection(listOf(AnnotatedString("a")), setOf(1L), throws = true))
        assertNull(liveSelectionStats())
    }

    @Test
    fun `an unregister action removes its window`() {
        val controller = WindowSelectionController()
        controller.register("Main", FakeSelection(listOf(AnnotatedString("a")), setOf(1L)))
        val unregister = WindowSelectionRegistry.register(controller) { "Main" }
        assertEquals("Main", liveSelectionStats()?.windowName)
        unregister()
        assertNull(liveSelectionStats())
    }

    private class FakeSelection(
        private val texts: List<AnnotatedString>,
        private val serials: Set<Long>,
        private val throws: Boolean = false,
    ) : WindowSelection {
        override val selectedTexts: List<AnnotatedString>
            get() {
                if (throws) throw IllegalStateException("boom")
                return texts
            }

        override fun selectAll() {}

        override val pinnedSerials: Set<Long>
            get() {
                if (throws) throw IllegalStateException("boom")
                return serials
            }
    }
}
