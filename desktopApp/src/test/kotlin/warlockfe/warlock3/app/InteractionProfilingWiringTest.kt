package warlockfe.warlock3.app

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.ui.window.InteractionProfiling
import warlockfe.warlock3.compose.ui.window.InteractionSample
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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
        monitor.setEnabled(true)
        assertTrue(InteractionProfiling.enabled)
        monitor.recordInteraction(InteractionSample("x", 12.5, itemCount = 4))
        monitor.flushInteractions()
        val before = monitor.state.value
        assertEquals(1, before.interactionSamples.size)
        assertEquals(1, before.interactionSummaries.getValue("x").count)

        // Stopped: a sample arriving now is dropped, leaving the buffer and summary as they were.
        monitor.setEnabled(false)
        assertFalse(InteractionProfiling.enabled)
        monitor.recordInteraction(InteractionSample("x", 250.0, itemCount = 4))
        monitor.flushInteractions()
        val stopped = monitor.state.value
        assertEquals(before.interactionSamples, stopped.interactionSamples)
        assertEquals(before.interactionSummaries, stopped.interactionSummaries)

        monitor.setEnabled(true)
        monitor.reset()
        listOf(32.9, 33.0, 49.9, 50.0, 99.9, 100.0, 249.9, 250.0).forEach {
            monitor.recordInteraction(InteractionSample("x", it, itemCount = 4))
        }
        monitor.flushInteractions()
        val s =
            monitor.state.value.interactionSummaries
                .getValue("x")
        assertEquals(listOf(8, 7, 5, 3, 1, 250.0, 250.0), listOf(s.count, s.jank33, s.jank50, s.jank100, s.jank250, s.maxMs, s.p95Ms))
        // Pending buffer itself is bounded even before flushing.
        repeat(250) { monitor.recordInteraction(InteractionSample("x", it.toDouble())) }
        monitor.flushInteractions()
        assertEquals(200, monitor.state.value.interactionSamples.size)
        assertEquals(
            50.0,
            monitor.state.value.interactionSamples
                .first()
                .durationMs,
        )
        assertEquals(
            249.0,
            monitor.state.value.interactionSamples
                .last()
                .durationMs,
        )
        monitor.setEnabled(false)
        assertFalse(InteractionProfiling.enabled)
    }

    @Test
    fun `registerPerformanceMonitor wires onInteraction, stops delivery when cleared, and cleanup disconnects it`() {
        val monitor = PerformanceMonitor()
        val cleanups = mutableListOf<() -> Unit>()
        monitor.setEnabled(true)
        registerPerformanceMonitor(monitor, cleanups)
        assertNotNull(InteractionProfiling.onInteraction)

        // A measurement spanning a Stop/restart belongs to neither run and must not reach the monitor.
        InteractionProfiling.measure("group_hud_recompose", itemCount = 2) {
            monitor.setEnabled(false)
            monitor.setEnabled(true)
        }
        monitor.flushInteractions()
        assertTrue(
            monitor.state.value.interactionSamples
                .isEmpty(),
            "a measurement from the stopped run was accepted",
        )

        InteractionProfiling.measure("group_hud_recompose", itemCount = 2) {}
        monitor.flushInteractions()
        val sample =
            monitor.state.value.interactionSamples
                .single()
        assertEquals("group_hud_recompose", sample.name)
        assertTrue(sample.durationMs >= 0.0)
        assertEquals(2, sample.itemCount)

        // Clearing the hook stops delivery while profiling stays enabled.
        val installed = InteractionProfiling.onInteraction!!
        InteractionProfiling.onInteraction = null
        assertTrue(InteractionProfiling.enabled)
        InteractionProfiling.measure("group_hud_recompose", itemCount = 2) {}
        monitor.flushInteractions()
        assertEquals(1, monitor.state.value.interactionSamples.size, "clearing onInteraction must stop delivery")

        InteractionProfiling.onInteraction = installed
        cleanups.forEach { it() }
        assertNull(InteractionProfiling.onInteraction)
        assertFalse(InteractionProfiling.enabled)
        InteractionProfiling.measure("group_hud_recompose", itemCount = 2) {}
        monitor.flushInteractions()
        assertEquals(1, monitor.state.value.interactionSamples.size, "a measurement was recorded after cleanup")
    }

    @Test
    fun `a sample paused after the profiler check is dropped after restart`() {
        val monitor = PerformanceMonitor()
        val cleanups = mutableListOf<() -> Unit>()
        monitor.setEnabled(true)
        registerPerformanceMonitor(monitor, cleanups)

        val installed = InteractionProfiling.onInteraction!!
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pauseNext = AtomicBoolean(true)
        InteractionProfiling.onInteraction = { sample ->
            if (pauseNext.compareAndSet(true, false)) {
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS), "delivery was never released")
            }
            installed(sample)
        }

        val worker =
            thread {
                InteractionProfiling.measure("story_page_scroll", itemCount = 12) {}
            }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS), "delivery never passed the profiler check")
            monitor.setEnabled(false)
            monitor.setEnabled(true)
            release.countDown()
            worker.join(5_000)
            monitor.flushInteractions()

            assertTrue(
                monitor.state.value.interactionSamples
                    .isEmpty(),
                "a sample from the stopped run was recorded after restart",
            )
            assertTrue(
                monitor.state.value.interactionSummaries
                    .isEmpty(),
            )

            InteractionProfiling.measure("story_page_scroll", itemCount = 12) {}
            monitor.flushInteractions()
            assertEquals(1, monitor.state.value.interactionSamples.size)
            assertEquals(
                1,
                monitor.state.value.interactionSummaries
                    .getValue("story_page_scroll")
                    .count,
            )
        } finally {
            release.countDown()
            worker.join(5_000)
            cleanups.forEach { it() }
        }
    }

    @Test
    fun `interaction callback does not wait on monitor lock or compute summaries on UI path`() {
        val gateArmed = AtomicBoolean(false)
        val enteredMonitorLock = CountDownLatch(1)
        val releaseMonitorLock = CountDownLatch(1)
        val monitor =
            PerformanceMonitor(
                initialEnabled = true,
                gcReader = {
                    if (gateArmed.compareAndSet(true, false)) {
                        enteredMonitorLock.countDown()
                        assertTrue(releaseMonitorLock.await(5, TimeUnit.SECONDS), "monitor lock was never released")
                    }
                    GcTotals(0, 0)
                },
            )
        val cleanups = mutableListOf<() -> Unit>()
        registerPerformanceMonitor(monitor, cleanups)

        gateArmed.set(true)
        val sampler =
            thread {
                monitor.sample(1, 1, 1)
            }
        try {
            assertTrue(enteredMonitorLock.await(5, TimeUnit.SECONDS), "sampler never acquired monitor lock")
            // Must return immediately without waiting on the monitor lock held by the sampler.
            InteractionProfiling.measure("story_page_scroll", itemCount = 7) {}
            // Summaries are computed outside the interaction callback, not eagerly on record.
            assertTrue(
                monitor.state.value.interactionSamples
                    .isEmpty(),
            )
            assertTrue(
                monitor.state.value.interactionSummaries
                    .isEmpty(),
            )

            releaseMonitorLock.countDown()
            sampler.join(5_000)

            assertEquals(1, monitor.state.value.interactionSamples.size)
            assertEquals(
                7,
                monitor.state.value.interactionSamples
                    .single()
                    .itemCount,
            )
            assertEquals(
                1,
                monitor.state.value.interactionSummaries
                    .getValue("story_page_scroll")
                    .count,
            )
        } finally {
            releaseMonitorLock.countDown()
            sampler.join(5_000)
            cleanups.forEach { it() }
        }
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

                runOnIdle { firstSource.characterName.value = "Renamed" }
                waitForIdle()
                assertTrue(samples.size > 1, "a member state change did not emit a fresh sample")
                val fresh = samples.last()
                assertEquals("group_hud_recompose", fresh.name)
                assertTrue(fresh.durationMs >= 0.0)
                assertEquals(2, fresh.itemCount)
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
