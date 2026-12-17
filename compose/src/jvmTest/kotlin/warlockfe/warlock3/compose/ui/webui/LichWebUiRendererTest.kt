package warlockfe.warlock3.compose.ui.webui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import warlockfe.warlock3.core.webui.WebUiNode
import kotlin.math.ceil
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LichWebUiRendererTest {
    private data class Event(
        val cid: String,
        val event: String,
        val payload: JsonElement?,
    )

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `renders nested nodes and dispatches button and checkbox events`() =
        runComposeUiTest {
            val events = mutableListOf<Event>()
            val tree =
                WebUiNode(
                    type = "column",
                    children =
                        listOf(
                            WebUiNode(type = "text", props = mapOf("text" to JsonPrimitive("Hello"))),
                            WebUiNode(
                                cid = "btn-1",
                                type = "button",
                                props = mapOf("label" to JsonPrimitive("Press me")),
                            ),
                            WebUiNode(
                                cid = "chk-1",
                                type = "checkbox",
                                props =
                                    mapOf(
                                        "label" to JsonPrimitive("Enabled"),
                                        "checked" to JsonPrimitive(false),
                                    ),
                            ),
                            WebUiNode(
                                cid = "inp-1",
                                type = "input",
                                props =
                                    mapOf(
                                        "label" to JsonPrimitive("Name"),
                                        "value" to JsonPrimitive("Alice"),
                                    ),
                            ),
                        ),
                )
            setContent {
                LichWebUiNodeView(
                    node = tree,
                    onEvent = { cid, event, payload ->
                        events.add(Event(cid, event, payload))
                    },
                )
            }

            onNodeWithText("Hello").assertIsDisplayed()
            onNodeWithText("Name").assertIsDisplayed()

            onNodeWithText("Press me").performClick()
            onNodeWithText("Enabled").performClick()

            onNode(hasSetTextAction() and hasText("Alice"))
                .assertIsDisplayed()
                .performTextReplacement("Bob")

            assertEquals(
                listOf(
                    Event("btn-1", "click", null),
                    Event("chk-1", "change", JsonPrimitive(true)),
                    Event("inp-1", "change", JsonPrimitive("Bob")),
                ),
                events,
            )
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `disabled button does not invoke onEvent when clicked`() =
        runComposeUiTest {
            var invoked = false
            val tree =
                WebUiNode(
                    cid = "btn-disabled",
                    type = "button",
                    props =
                        mapOf(
                            "label" to JsonPrimitive("Do not press"),
                            "disabled" to JsonPrimitive(true),
                        ),
                )
            setContent {
                LichWebUiNodeView(
                    node = tree,
                    onEvent = { _, _, _ -> invoked = true },
                )
            }

            onNodeWithText("Do not press").performClick()

            assertTrue(!invoked)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `checkbox marker stays inside its box at large font scales`() =
        runComposeUiTest {
            val events = mutableListOf<Event>()
            val checkboxes =
                WebUiNode(
                    type = "column",
                    children =
                        listOf(
                            WebUiNode(
                                cid = "chk-on",
                                type = "checkbox",
                                props =
                                    mapOf(
                                        "label" to JsonPrimitive("On"),
                                        "checked" to JsonPrimitive(true),
                                    ),
                            ),
                            WebUiNode(
                                cid = "chk-off",
                                type = "checkbox",
                                props =
                                    mapOf(
                                        "label" to JsonPrimitive("Off"),
                                        "checked" to JsonPrimitive(false),
                                    ),
                            ),
                        ),
                )
            lateinit var testDensity: Density
            setContent {
                val density = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(density.density, fontScale = 2f),
                ) {
                    testDensity = LocalDensity.current
                    Box(modifier = Modifier.background(Color.White)) {
                        LichWebUiNodeView(
                            node = checkboxes,
                            onEvent = { cid, event, payload ->
                                events.add(Event(cid, event, payload))
                            },
                        )
                    }
                }
            }

            waitForIdle()
            onAllNodesWithTag("checkbox-mark", useUnmergedTree = true).fetchSemanticsNodes().let { marks ->
                assertEquals(1, marks.size)
            }
            val boxes = onAllNodesWithTag("checkbox-box", useUnmergedTree = true)
            assertEquals(2, boxes.fetchSemanticsNodes().size)
            val checkedBox = boxes[0].assertWidthIsEqualTo(16.dp).assertHeightIsEqualTo(16.dp)
            val uncheckedBox = boxes[1].assertWidthIsEqualTo(16.dp).assertHeightIsEqualTo(16.dp)

            val checkedPixels = checkedBox.captureToImage().toPixelMap()
            val uncheckedPixels = uncheckedBox.captureToImage().toPixelMap()
            val interiorInset = ceil(with(testDensity) { 2.dp.toPx() }).toInt()

            assertBorderDrawn(checkedPixels)
            assertBorderDrawn(uncheckedPixels)

            val checkedInteriorHasMark =
                (interiorInset until (checkedPixels.width - interiorInset)).any { x ->
                    (interiorInset until (checkedPixels.height - interiorInset)).any { y ->
                        checkedPixels.isNonWhitePixel(x, y)
                    }
                }
            assertTrue(checkedInteriorHasMark, "checked box should draw a visible mark inside its border")
            assertTrue(
                checkedPixels.isNonWhitePixel(checkedPixels.width / 2, checkedPixels.height / 2),
                "checked box center should be visibly marked",
            )
            assertInteriorGapClear(checkedPixels, interiorInset)

            val uncheckedInteriorHasMark =
                (interiorInset until (uncheckedPixels.width - interiorInset)).any { x ->
                    (interiorInset until (uncheckedPixels.height - interiorInset)).any { y ->
                        uncheckedPixels.isNonWhitePixel(x, y)
                    }
                }
            assertFalse(uncheckedInteriorHasMark, "unchecked box should have an empty interior")

            onNodeWithText("Off").performClick()
            assertEquals(listOf(Event("chk-off", "change", JsonPrimitive(true))), events)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `unknown node type without children renders unsupported fallback`() =
        runComposeUiTest {
            val tree = WebUiNode(type = "mystery")
            setContent {
                LichWebUiNodeView(node = tree, onEvent = { _, _, _ -> })
            }

            onNodeWithText("[unsupported: mystery]").assertIsDisplayed()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `unknown node type with children renders its children`() =
        runComposeUiTest {
            val tree =
                WebUiNode(
                    type = "mystery",
                    children =
                        listOf(
                            WebUiNode(type = "text", props = mapOf("text" to JsonPrimitive("Child text"))),
                        ),
                )
            setContent {
                Column {
                    LichWebUiNodeView(node = tree, onEvent = { _, _, _ -> })
                }
            }

            onNodeWithText("Child text").assertIsDisplayed()
        }

    private fun PixelMap.isNonWhitePixel(
        x: Int,
        y: Int,
    ): Boolean {
        val pixel = this[x, y]
        return pixel.alpha > 0.5f && (pixel.red < 0.9f || pixel.green < 0.9f || pixel.blue < 0.9f)
    }

    private fun assertBorderDrawn(pixels: PixelMap) {
        val midX = pixels.width / 2
        val midY = pixels.height / 2
        assertTrue(pixels.isNonWhitePixel(midX, 0), "top border should be drawn")
        assertTrue(pixels.isNonWhitePixel(midX, pixels.height - 1), "bottom border should be drawn")
        assertTrue(pixels.isNonWhitePixel(0, midY), "left border should be drawn")
        assertTrue(pixels.isNonWhitePixel(pixels.width - 1, midY), "right border should be drawn")
    }

    private fun assertInteriorGapClear(
        pixels: PixelMap,
        inset: Int,
    ) {
        val xs = inset until (pixels.width - inset)
        val ys = inset until (pixels.height - inset)
        val gapDrawn =
            xs.any { x -> pixels.isNonWhitePixel(x, inset) || pixels.isNonWhitePixel(x, pixels.height - inset - 1) } ||
                ys.any { y -> pixels.isNonWhitePixel(inset, y) || pixels.isNonWhitePixel(pixels.width - inset - 1, y) }
        assertFalse(gapDrawn, "mark should stay strictly inside the border without touching the inset gap")
    }
}
