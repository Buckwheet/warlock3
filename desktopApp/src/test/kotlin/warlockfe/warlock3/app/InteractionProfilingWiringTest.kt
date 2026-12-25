package warlockfe.warlock3.app

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.ui.window.InteractionProfiling
import warlockfe.warlock3.compose.ui.window.InteractionSample
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class InteractionProfilingWiringTest {
    @AfterTest
    fun reset() {
        InteractionProfiling.enabled = false
        InteractionProfiling.onInteraction = null
    }

    @Test
    fun `monitor drops samples while disabled and aggregates jank boundaries`() {
        val monitor = PerformanceMonitor()
        monitor.recordInteraction(InteractionSample("x", 250.0))
        val initial = monitor.state.value
        assertTrue(initial.interactionSamples.isEmpty())
        monitor.setEnabled(true)
        assertTrue(InteractionProfiling.enabled)
        listOf(32.9, 33.0, 49.9, 50.0, 99.9, 100.0, 249.9, 250.0).forEach {
            monitor.recordInteraction(InteractionSample("x", it, itemCount = 4))
        }
        val state = monitor.state.value
        val s = state.interactionSummaries.getValue("x")
        assertEquals(listOf(8, 7, 5, 3, 1, 250.0, 250.0), listOf(s.count, s.jank33, s.jank50, s.jank100, s.jank250, s.maxMs, s.p95Ms))
        repeat(200) { monitor.recordInteraction(InteractionSample("x", 1.0)) }
        val bounded = monitor.state.value
        assertEquals(200, bounded.interactionSamples.size)
        monitor.setEnabled(false)
        assertFalse(InteractionProfiling.enabled)
    }

    @Test
    fun `registerPerformanceMonitor wires interactions and cleanup disconnects them`() {
        val monitor = PerformanceMonitor()
        val cleanups = mutableListOf<() -> Unit>()
        monitor.setEnabled(true)
        registerPerformanceMonitor(monitor, cleanups)
        InteractionProfiling.onInteraction!!.invoke(InteractionSample("group_hud_recompose", 12.5, 2))
        val samples = monitor.state.value.interactionSamples
        assertEquals(2, samples.single().itemCount)
        cleanups.forEach { it() }
        assertNull(InteractionProfiling.onInteraction)
        assertFalse(InteractionProfiling.enabled)
    }

    @Test
    fun `group hud member extraction records the recomposition`() =
        runComposeUiTest {
            val first = GameState()
            val second = GameState()
            val sources = mutableMapOf(first to FakePanelSource("A"), second to FakePanelSource("B"))
            val group = groupOf(first, second, sources = sources)
            val samples = mutableListOf<InteractionSample>()
            InteractionProfiling.enabled = true
            InteractionProfiling.onInteraction = { samples += it }
            try {
                setContent { groupHudMembers(group) }
                waitForIdle()
            } finally {
                runBlocking {
                    group.closeTabs { }
                    group.mirrorScope.coroutineContext[Job]?.join()
                }
            }
            val sample = samples.single()
            assertEquals("group_hud_recompose", sample.name)
            assertTrue(sample.durationMs >= 0.0)
            assertEquals(2, sample.itemCount)
        }
}
