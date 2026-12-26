package warlockfe.warlock3.compose.ui.game

import androidx.compose.runtime.Composable
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.tooling.RecompositionTracer
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runComposeUiTest
import kotlinx.coroutines.Dispatchers
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, InternalComposeTracingApi::class)
class GroupHudDeadRowTest {
    private fun hud(members: List<GroupHudMember>): @Composable () -> Unit =
        {
            GroupHudView(
                members = members,
                visibleColumns = setOf(GroupHudColumn.HEALTH),
                onToggleColumn = {},
                onSelectMember = {},
            )
        }

    private fun deadMember() = GroupHudMember(id = "tab-1", name = "Prisym", health = HudVitalBar(50, "50%"), isDead = true)

    private fun livingMember() = GroupHudMember(id = "tab-2", name = "Rial", health = HudVitalBar(50, "50%"), isDead = false)

    private fun PixelMap.changedPixelsInBand(
        other: PixelMap,
        top: Int,
        bottom: Int,
    ): Int {
        if (width != other.width || height != other.height) return -1
        var changed = 0
        for (y in top.coerceAtLeast(0) until bottom.coerceAtMost(height)) {
            for (x in 0 until width) {
                if (this[x, y] != other[x, y]) changed++
            }
        }
        return changed
    }

    @Test
    fun `dead member renders the DEAD badge`() =
        runComposeUiTest {
            setContent(hud(listOf(deadMember())))

            onNodeWithText("DEAD").assertIsDisplayed()
        }

    @Test
    fun `living member does not render the DEAD badge`() =
        runComposeUiTest {
            setContent(hud(listOf(livingMember())))

            onNodeWithText("DEAD").assertDoesNotExist()
        }

    @Test
    fun `dead row pulse repaints only its row without recomposing sibling scopes`() =
        runComposeUiTest {
            mainClock.autoAdvance = false
            var recompositions = 0
            val tracer =
                RecompositionTracer(
                    object : RecompositionTracer.TraceCollector {
                        override fun beginSection(
                            name: String,
                            trace: List<Long>,
                        ) {
                            recompositions++
                        }

                        override fun endSection() {}

                        override fun instantEvent(
                            name: String,
                            stackTrace: List<StackTraceElement>,
                            kind: Int,
                            trace: List<Long>,
                        ) {}

                        override fun isEnabled() = true
                    },
                )
            val tracing = tracer.installTracing(Dispatchers.Unconfined)
            try {
                val probeTick = mutableIntStateOf(0)
                setContent {
                    probeTick.value
                    hud(listOf(deadMember(), livingMember()))()
                }
                mainClock.advanceTimeByFrame()
                waitForIdle()
                val deadBounds = onNodeWithText("Prisym", substring = true).fetchSemanticsNode().boundsInRoot
                val livingBounds = onNodeWithText("Rial", substring = true).fetchSemanticsNode().boundsInRoot
                val deadTop = floor(deadBounds.top).toInt()
                val deadBottom = ceil(deadBounds.bottom).toInt()
                val livingTop = floor(livingBounds.top).toInt()
                val livingBottom = ceil(livingBounds.bottom).toInt()
                val first = onRoot().captureToImage().toPixelMap()

                recompositions = 0
                mainClock.advanceTimeBy(700, ignoreFrameDuration = true)
                mainClock.advanceTimeByFrame()
                waitForIdle()
                val second = onRoot().captureToImage().toPixelMap()

                assertTrue(
                    first.changedPixelsInBand(second, deadTop, deadBottom) > 0,
                    "dead row pulse should repaint its background as the animation advances",
                )
                assertEquals(
                    0,
                    first.changedPixelsInBand(second, livingTop, livingBottom),
                    "the living sibling row should not repaint while the dead row pulses",
                )
                assertEquals(
                    0,
                    recompositions,
                    "animation frames must only invalidate drawing, not recompose the column, rows or sibling",
                )

                // Negative control: a read state write must still be observed as a recomposition.
                probeTick.value = 1
                mainClock.advanceTimeByFrame()
                waitForIdle()
                assertTrue(recompositions > 0, "the recomposition observer should fire for an invalidated read state")
            } finally {
                tracing.cancel()
            }
        }
}
