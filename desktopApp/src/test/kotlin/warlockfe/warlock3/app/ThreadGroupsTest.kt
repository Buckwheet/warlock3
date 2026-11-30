package warlockfe.warlock3.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ThreadGroupsTest {
    private val names =
        listOf(
            "telemetry-writer",
            "telemetry-reader",
            "DefaultDispatcher-worker-1",
            "main",
        )

    @Test
    fun `threads are grouped by the first matching prefix`() {
        assertEquals("telemetry", threadGroupOf("telemetry-writer"))
        assertEquals("coroutine", threadGroupOf("DefaultDispatcher-worker-1"))
        assertEquals("awt", threadGroupOf("AWT-EventQueue-0"))
    }

    @Test
    fun `an unmatched name falls into other`() {
        assertEquals("other", threadGroupOf("main"))
        val registry = MetricRegistry()
        registerThreadGroups(registry) { names }
        val snapshot = registry.snapshotJson()
        assertTrue(snapshot.toString().contains("\"other\":1"), snapshot.toString())
    }

    @Test
    fun `the group counts add up to threads total`() {
        val registry = MetricRegistry()
        registerThreadGroups(registry) { names }
        val snapshot = registry.snapshotJson()
        val total = snapshot["threads.total"].toString().trim('"').toDouble()
        val byGroup = snapshot["threads.byGroup"].toString()
        val sum = Regex("\":(\\d+)").findAll(byGroup).map { it.groupValues[1].toInt() }.sum()
        assertEquals(total.toInt(), sum, byGroup)
    }

    @Test
    fun `an empty group is absent, not 0`() {
        val registry = MetricRegistry()
        registerThreadGroups(registry) { names }
        val snapshot = registry.snapshotJson()
        assertFalse(snapshot.toString().contains("\"skiko\""), snapshot.toString())
    }
}
