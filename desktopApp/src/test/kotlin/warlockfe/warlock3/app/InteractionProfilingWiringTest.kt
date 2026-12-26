package warlockfe.warlock3.app

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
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
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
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
    fun `group hud window records panel recomposition without recomposing chrome`() {
        assertEquals(1, runGroupHudPanelEmission(inlineBody = false), "window content must not recompose for member flow ticks")
        assertEquals(2, runGroupHudPanelEmission(inlineBody = true), "window content probe must trip when body is inlined")
    }

    private fun runGroupHudPanelEmission(inlineBody: Boolean): Int {
        var windowContentCompositions = 0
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
                        // Stands in for WarlockTitleBar, whose Tao window the test has no native chrome for.
                        titleBarContent = { BasicText("Group HUD") },
                        onWindowContentCompose = { windowContentCompositions++ },
                        inlineBody = inlineBody,
                    )
                }
                waitForIdle()
                assertEquals(1, windowContentCompositions)
                assertEquals("group_hud_recompose" to 2, samples.single().let { it.name to it.itemCount })
                assertTrue(samples.single().durationMs >= 0.0)
                onNodeWithText("Group HUD").assertIsDisplayed()
                runOnIdle { firstSource.panel("minivitals").value = listOf(healthPanel("45%")) }
                waitForIdle()
                onNodeWithText("45%").assertIsDisplayed()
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
        return windowContentCompositions
    }

    @Test
    fun `tab switch reports committed selection changes and recomposition keeps tab content`() =
        runComposeUiTest {
            val group = GameWindowGroup(1L, GameState()).apply { addTab(GameState(), select = false) }
            val samples = mutableListOf<InteractionSample>()
            InteractionProfiling.enabled = true
            InteractionProfiling.onInteraction = { samples += it }
            val tick = mutableIntStateOf(0)
            val contentInstances = mutableMapOf<GameState, Any>()
            var contentCompositions = 0
            setContent {
                tick.intValue
                TabbedContent(
                    group.activeTab,
                    group::viewModelStoreOwner,
                    tabCount = group.tabs.size,
                ) { tab ->
                    tick.intValue
                    contentCompositions++
                    contentInstances[tab] = remember { Any() }
                    BasicText("tab")
                }
            }
            waitForIdle()
            assertEquals(emptyList(), samples, "initial mount is not a switch")
            val firstInstance = contentInstances.getValue(group.tabs[0])
            val firstCompositions = contentCompositions
            tick.intValue = 1
            waitForIdle()
            assertTrue(contentCompositions > firstCompositions)
            assertSame(firstInstance, contentInstances.getValue(group.tabs[0]))
            assertEquals(emptyList(), samples, "recomposing the same tab is not a switch")
            group.selectTab(group.tabs[1])
            waitForIdle()
            assertEquals(listOf(InteractionProfiling.TAB_SWITCH to 2), samples.map { it.name to it.itemCount })
            assertTrue(samples.single().durationMs >= 0.0)
            val secondInstance = contentInstances.getValue(group.tabs[1])
            samples.clear()
            tick.intValue = 2
            waitForIdle()
            assertSame(secondInstance, contentInstances.getValue(group.tabs[1]))
            assertEquals(emptyList(), samples)
            group.selectTab(group.tabs[0])
            waitForIdle()
            assertEquals(listOf(InteractionProfiling.TAB_SWITCH to 2), samples.map { it.name to it.itemCount })
        }

    private fun healthPanel(text: String) =
        PanelObject.ProgressBar("health", null, null, null, null, null, null, null, null, Percentage(45), text)
}
