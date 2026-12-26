package warlockfe.warlock3.compose.ui.game

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ExperimentalComposeRuntimeApi
import androidx.compose.runtime.RecomposeScope
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.tooling.CompositionObserver
import androidx.compose.runtime.tooling.CompositionObserverHandle
import androidx.compose.runtime.tooling.CompositionRegistrationObserver
import androidx.compose.runtime.tooling.ObservableComposition
import androidx.compose.runtime.tooling.observe
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.platform.registerSkikoComposeImplementation
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Dispatchers
import org.jetbrains.skia.Surface
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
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

    private fun deadMember(
        id: String = "tab-1",
        name: String = "Prisym",
    ) = GroupHudMember(id = id, name = name, health = HudVitalBar(50, "50%"), isDead = true)

    private fun livingMember(
        id: String = "tab-2",
        name: String = "Rial",
    ) = GroupHudMember(id = id, name = name, health = HudVitalBar(50, "50%"), isDead = false)

    private fun PixelMap.changedPixels(other: PixelMap): Int {
        if (width != other.width || height != other.height) return -1
        var changed = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (this[x, y] != other[x, y]) changed++
            }
        }
        return changed
    }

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
    fun `dead row pulse animates its background while the sibling row stays still`() =
        runComposeUiTest {
            mainClock.autoAdvance = false
            setContent(hud(listOf(deadMember(), livingMember())))
            mainClock.advanceTimeByFrame()
            waitForIdle()
            val deadBounds = onNodeWithText("Prisym", substring = true).fetchSemanticsNode().boundsInRoot
            val livingBounds = onNodeWithText("Rial", substring = true).fetchSemanticsNode().boundsInRoot
            val deadTop = floor(deadBounds.top).toInt()
            val deadBottom = ceil(deadBounds.bottom).toInt()
            val livingTop = floor(livingBounds.top).toInt()
            val livingBottom = ceil(livingBounds.bottom).toInt()
            val first = onRoot().captureToImage().toPixelMap()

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
        }

    @Test
    fun `dead row animation draws without recomposing the enclosing hud or sibling row`() {
        val probeTick = mutableIntStateOf(0)
        val content: @Composable () -> Unit = {
            probeTick.value
            GroupHudView(
                members = listOf(deadMember(), livingMember()),
                visibleColumns = setOf(GroupHudColumn.HEALTH),
                onToggleColumn = {},
                onSelectMember = {},
            )
        }
        ObservedComposeScene(width = 300, height = 180, content = content).use { scene ->
            val first = scene.render(0L)
            val second = scene.render(16_000_000L)
            scene.clearEnteredScopes()

            val third = scene.render(716_000_000L)
            val fourth = scene.render(1_416_000_000L)

            assertTrue(
                second.changedPixels(third) > 0 && third.changedPixels(fourth) > 0,
                "the dead row pulse should repaint on animation frames",
            )
            assertTrue(
                scene.enteredScopes.isEmpty(),
                "animation frames must only invalidate drawing, not recompose the column, rows or sibling: ${scene.enteredScopes.size} scopes entered",
            )

            // Negative control: the observer must notice a composition-scope invalidation.
            probeTick.value = 1
            scene.render(2_116_000_000L)
            assertTrue(
                scene.enteredScopes.isNotEmpty(),
                "the composition observer should fire when a read state is invalidated",
            )
        }
    }

    @Test
    fun `living row background does not animate`() =
        runComposeUiTest {
            mainClock.autoAdvance = false
            setContent(hud(listOf(livingMember())))
            mainClock.advanceTimeByFrame()
            waitForIdle()
            val first = onRoot().captureToImage().toPixelMap()

            mainClock.advanceTimeBy(700, ignoreFrameDuration = true)
            mainClock.advanceTimeByFrame()
            waitForIdle()
            val second = onRoot().captureToImage().toPixelMap()

            assertEquals(0, first.changedPixels(second))
        }

    @OptIn(ExperimentalComposeRuntimeApi::class, InternalComposeUiApi::class)
    private class ObservedComposeScene(
        width: Int,
        height: Int,
        content: @Composable () -> Unit,
    ) : AutoCloseable {
        private val surface = Surface.makeRasterN32Premul(width, height)
        private val frameRecomposer: FrameRecomposer
        private val scene: ComposeScene
        private val observerHandle: CompositionObserverHandle
        val enteredScopes = mutableListOf<RecomposeScope>()

        init {
            registerSkikoComposeImplementation()
            frameRecomposer = FrameRecomposer(Dispatchers.Unconfined)
            val recomposer = frameRecomposer.compositionContext as Recomposer
            val observer =
                object : CompositionObserver {
                    override fun onBeginComposition(composition: ObservableComposition) {}

                    override fun onScopeEnter(scope: RecomposeScope) {
                        enteredScopes += scope
                    }

                    override fun onReadInScope(
                        scope: RecomposeScope,
                        value: Any,
                    ) {}

                    override fun onScopeExit(scope: RecomposeScope) {}

                    override fun onEndComposition(composition: ObservableComposition) {}

                    override fun onScopeInvalidated(
                        scope: RecomposeScope,
                        value: Any?,
                    ) {}

                    override fun onScopeDisposed(scope: RecomposeScope) {}
                }
            observerHandle =
                recomposer.observe(
                    object : CompositionRegistrationObserver {
                        override fun onCompositionRegistered(composition: ObservableComposition) {
                            composition.setObserver(observer)
                        }

                        override fun onCompositionUnregistered(composition: ObservableComposition) {}
                    },
                )
            scene =
                CanvasLayersComposeScene(
                    frameRecomposer = frameRecomposer,
                    density = Density(1f),
                    size = IntSize(width, height),
                )
            scene.setContent(content = content)
        }

        fun render(frameTimeNanos: Long): PixelMap {
            surface.canvas.clear(0)
            frameRecomposer.performFrame(frameTimeNanos)
            scene.measureAndLayout()
            scene.draw(surface.canvas.asComposeCanvas())
            return surface.makeImageSnapshot().toComposeImageBitmap().toPixelMap()
        }

        fun clearEnteredScopes() {
            enteredScopes.clear()
        }

        override fun close() {
            observerHandle.dispose()
            scene.close()
            frameRecomposer.close()
            surface.close()
        }
    }
}
