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
import kotlin.test.assertNotEquals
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
        val runId = InteractionProfiling.currentSession().runId
        listOf(32.9, 33.0, 49.9, 50.0, 99.9, 100.0, 249.9, 250.0).forEach {
            monitor.recordInteraction(InteractionSample("x", it, itemCount = 4, runId = runId))
        }
        val state = monitor.state.value
        val s = state.interactionSummaries.getValue("x")
        assertEquals(listOf(8, 7, 5, 3, 1, 250.0, 250.0), listOf(s.count, s.jank33, s.jank50, s.jank100, s.jank250, s.maxMs, s.p95Ms))
        repeat(200) { monitor.recordInteraction(InteractionSample("x", 1.0, runId = runId)) }
        val bounded = monitor.state.value
        assertEquals(200, bounded.interactionSamples.size)
        monitor.setEnabled(false)
        assertFalse(InteractionProfiling.enabled)
    }

    @Test
    fun `registerPerformanceMonitor wires interactions, drops a superseded run, and cleanup disconnects them`() {
        val monitor = PerformanceMonitor()
        val cleanups = mutableListOf<() -> Unit>()
        monitor.setEnabled(true)
        registerPerformanceMonitor(monitor, cleanups)
        val stopped = InteractionSample("group_hud_recompose", 12.5, 2, runId = InteractionProfiling.currentSession().runId)
        monitor.setEnabled(false)
        monitor.setEnabled(true)
        assertNotEquals(stopped.runId, InteractionProfiling.currentSession().runId, "the restart reused the stopped run")
        InteractionProfiling.onInteraction!!.invoke(stopped)
        assertTrue(
            monitor.state.value.interactionSamples
                .isEmpty(),
            "a sample from the stopped run was accepted",
        )
        InteractionProfiling.onInteraction!!.invoke(stopped.copy(runId = InteractionProfiling.currentSession().runId))
        val samples = monitor.state.value.interactionSamples
        assertEquals(2, samples.single().itemCount)
        cleanups.forEach { it() }
        assertNull(InteractionProfiling.onInteraction)
        assertFalse(InteractionProfiling.enabled)
    }

    @Test
    fun `group hud content records initial and recomposed member extraction`() =
        runComposeUiTest {
            val first = GameState()
            val second = GameState()
            val disconnected = GameState()
            val firstSource = FakePanelSource("A")
            val secondSource = FakePanelSource("B")
            val sources = mutableMapOf(first to firstSource, second to secondSource)
            val group = groupOf(first, second, disconnected, sources = sources)
            val controls = GroupHudWindowControls(onMinimizeAction = {}, onCloseAction = {})
            val samples = mutableListOf<InteractionSample>()
            InteractionProfiling.enabled = true
            InteractionProfiling.onInteraction = { samples += it }
            try {
                setContent { GroupHudContent(group, controls) }
                waitForIdle()
                val initial = samples.single()
                assertEquals("group_hud_recompose", initial.name)
                assertTrue(initial.durationMs >= 0.0)
                assertEquals(2, initial.itemCount, "only the connected tabs are counted, not the disconnected one")
                assertEquals(InteractionProfiling.currentSession().runId, initial.runId)

                runOnIdle { firstSource.characterName.value = "Renamed" }
                waitForIdle()
                assertTrue(samples.size > 1, "a member state change did not emit a fresh sample")
                val fresh = samples.last()
                assertEquals("group_hud_recompose", fresh.name)
                assertTrue(fresh.durationMs >= 0.0)
                assertEquals(2, fresh.itemCount)
                assertEquals(InteractionProfiling.currentSession().runId, fresh.runId)
            } finally {
                InteractionProfiling.enabled = false
                InteractionProfiling.onInteraction = null
                runBlocking {
                    group.closeTabs { }
                    group.mirrorScope.coroutineContext[Job]?.join()
                }
            }
        }
}
