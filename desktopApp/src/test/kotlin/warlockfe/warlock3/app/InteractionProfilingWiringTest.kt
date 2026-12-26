package warlockfe.warlock3.app

import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import dev.nucleusframework.window.DecoratedWindowScope
import dev.nucleusframework.window.DecoratedWindowState
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.ui.window.InteractionProfiling
import warlockfe.warlock3.compose.ui.window.InteractionSample
import warlockfe.warlock3.core.client.PanelObject
import warlockfe.warlock3.core.client.Percentage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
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
    fun `wiring records asynchronously, aggregates jank boundaries, and cleans up`() {
        val gate = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val monitor =
            PerformanceMonitor(
                gcReader = {
                    if (gate.compareAndSet(true, false)) {
                        entered.countDown()
                        assertTrue(release.await(5, TimeUnit.SECONDS))
                    }
                    GcTotals(0, 0)
                },
            )
        val cleanups = mutableListOf<() -> Unit>()
        monitor.setEnabled(true)
        registerPerformanceMonitor(monitor, cleanups)
        gate.set(true)
        val sampler = thread { monitor.sample(1, 1, 1) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            InteractionProfiling.measure("story_page_scroll", 7) {}
            assertTrue(
                monitor.state.value.interactionSummaries
                    .isEmpty(),
            )
            release.countDown()
            sampler.join(5_000)
            assertEquals(
                1,
                monitor.state.value.interactionSummaries
                    .getValue("story_page_scroll")
                    .count,
            )
        } finally {
            release.countDown()
            sampler.join(5_000)
        }
        monitor.setEnabled(false)
        monitor.recordInteraction(InteractionSample("x", 250.0))
        monitor.flushInteractions()
        assertFalse("x" in monitor.state.value.interactionSummaries)
        monitor.setEnabled(true)
        monitor.reset()
        listOf(32.9, 33.0, 49.9, 50.0, 99.9, 100.0, 249.9, 250.0).forEach {
            monitor.recordInteraction(InteractionSample("x", it, 4))
        }
        monitor.flushInteractions()
        val s =
            monitor.state.value.interactionSummaries
                .getValue("x")
        assertEquals(listOf(8, 7, 5, 3, 1, 250.0, 250.0), listOf(s.count, s.jank33, s.jank50, s.jank100, s.jank250, s.maxMs, s.p95Ms))
        repeat(250) { monitor.recordInteraction(InteractionSample("x", it.toDouble())) }
        monitor.flushInteractions()
        assertEquals(200, monitor.state.value.interactionSamples.size)
        cleanups.forEach { it() }
        assertNull(InteractionProfiling.onInteraction)
        assertFalse(InteractionProfiling.enabled)
    }

    @Test
    fun `group hud window records initial and recomposed member extraction`() =
        runComposeUiTest {
            val first = GameState()
            val second = GameState()
            val firstSource = FakePanelSource("A")
            val group = groupOf(first, second, GameState(), sources = mutableMapOf(first to firstSource, second to FakePanelSource("B")))
            val samples = mutableListOf<InteractionSample>()
            val scope =
                object : DecoratedWindowScope {
                    override val state = DecoratedWindowState.of()
                }
            InteractionProfiling.enabled = true
            InteractionProfiling.onInteraction = { samples += it }
            try {
                setContent {
                    GroupHudWindow(
                        group = group,
                        appIcon = ColorPainter(Color.Transparent),
                        onCloseRequest = {},
                        windowHost = { content -> scope.content() },
                        titleBarContent = {},
                    )
                }
                waitForIdle()
                assertEquals("group_hud_recompose" to 2, samples.single().let { it.name to it.itemCount })
                assertTrue(samples.single().durationMs >= 0.0)
                runOnIdle { firstSource.characterName.value = "Renamed" }
                waitForIdle()
                assertTrue(samples.size > 1)
                assertEquals("group_hud_recompose" to 2, samples.last().let { it.name to it.itemCount })
            } finally {
                InteractionProfiling.enabled = false
                InteractionProfiling.onInteraction = null
                runBlocking {
                    group.closeTabs { }
                    group.mirrorScope.coroutineContext[Job]?.join()
                }
            }
        }

    @Test
    fun `group hud window chrome does not recompose when a member panel emits`() =
        runComposeUiTest {
            val first = GameState()
            val second = GameState()
            val firstSource = FakePanelSource("A")
            val group = groupOf(first, second, sources = mutableMapOf(first to firstSource, second to FakePanelSource("B")))
            val samples = mutableListOf<InteractionSample>()
            val chromeRecompositions = AtomicInteger()
            val scope =
                object : DecoratedWindowScope {
                    override val state = DecoratedWindowState.of()
                }
            InteractionProfiling.enabled = true
            InteractionProfiling.onInteraction = { samples += it }
            try {
                setContent {
                    GroupHudWindow(
                        group = group,
                        appIcon = ColorPainter(Color.Transparent),
                        onCloseRequest = {},
                        windowHost = { content -> scope.content() },
                        // Stands in for WarlockTitleBar, whose Tao window the test has no native chrome
                        // for; it sits in production's chrome scope, right beside GroupHudBody.
                        titleBarContent = { BasicText("Group HUD") },
                        onChromeCompose = { chromeRecompositions.incrementAndGet() },
                    )
                }
                waitForIdle()
                assertEquals(1, samples.size)
                assertEquals(1, chromeRecompositions.get())
                onNodeWithText("Group HUD").assertIsDisplayed()
                onNodeWithText("45%").assertDoesNotExist()
                val baselineChrome = chromeRecompositions.get()
                val baselineSamples = samples.size

                runOnIdle {
                    firstSource.panel("minivitals").value =
                        listOf(
                            PanelObject.ProgressBar(
                                id = "health",
                                left = null,
                                top = null,
                                width = null,
                                height = null,
                                align = null,
                                topAnchor = null,
                                leftAnchor = null,
                                tooltip = null,
                                value = Percentage(45),
                                text = "45%",
                            ),
                        )
                }
                waitForIdle()

                onNodeWithText("45%").assertIsDisplayed()
                assertTrue(samples.size > baselineSamples, "the member body should recompose for the panel emit")
                assertEquals(baselineChrome, chromeRecompositions.get(), "window chrome must not recompose for member flow ticks")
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
