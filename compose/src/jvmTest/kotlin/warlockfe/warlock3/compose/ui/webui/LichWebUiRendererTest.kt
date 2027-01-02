package warlockfe.warlock3.compose.ui.webui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import warlockfe.warlock3.core.webui.LichWebUiConnectionState
import warlockfe.warlock3.core.webui.WebUiNode
import warlockfe.warlock3.core.webui.WebUiPageDescriptor
import warlockfe.warlock3.core.webui.WebUiServerMessage
import java.awt.image.BufferedImage
import java.nio.file.Files
import javax.imageio.ImageIO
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
    fun `renders canvas markers and dispatches click coordinates`() =
        runComposeUiTest {
            val events = mutableListOf<Event>()
            val markers =
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("type", JsonPrimitive("circle"))
                            put("cx", JsonPrimitive(50))
                            put("cy", JsonPrimitive(50))
                            put("r", JsonPrimitive(15))
                            put("fill", rgba(1f, 0f, 0f, 1f))
                        },
                    )
                    add(
                        buildJsonObject {
                            put("type", JsonPrimitive("rect"))
                            put("x", JsonPrimitive(0))
                            put("y", JsonPrimitive(0))
                            put("w", JsonPrimitive(10))
                            put("h", JsonPrimitive(10))
                            put("fill", JsonPrimitive("#00ff00"))
                        },
                    )
                    add(
                        buildJsonObject {
                            put("type", JsonPrimitive("line"))
                            put("x1", JsonPrimitive(0))
                            put("y1", JsonPrimitive(95))
                            put("x2", JsonPrimitive(99))
                            put("y2", JsonPrimitive(95))
                            put("stroke", rgba(0f, 0f, 1f, 1f))
                            put("stroke_width", JsonPrimitive(4))
                        },
                    )
                    add(
                        buildJsonObject {
                            put("type", JsonPrimitive("arc"))
                            put("cx", JsonPrimitive(80))
                            put("cy", JsonPrimitive(20))
                            put("r", JsonPrimitive(10))
                            put("start", JsonPrimitive(0.0))
                            put("end", JsonPrimitive(kotlin.math.PI))
                            put("fill", rgba(1f, 1f, 0f, 1f))
                        },
                    )
                }
            val tree =
                WebUiNode(
                    cid = "map-1",
                    type = "canvas",
                    props =
                        mapOf(
                            "width" to JsonPrimitive(100),
                            "height" to JsonPrimitive(100),
                            "markers" to markers,
                        ),
                )
            setContent {
                Box(modifier = Modifier.background(Color.White)) {
                    LichWebUiNodeView(
                        node = tree,
                        onEvent = { cid, event, payload ->
                            events.add(Event(cid, event, payload))
                        },
                    )
                }
            }

            waitForIdle()
            val canvas = onNodeWithTag("webui-canvas")
            val pixels = canvas.captureToImage().toPixelMap()
            assertEquals(100, pixels.width)
            assertEquals(100, pixels.height)

            val center = pixels[50, 50]
            assertTrue(center.red > 0.8f && center.green < 0.2f && center.blue < 0.2f, "circle should be red")
            val rectPixel = pixels[5, 5]
            assertTrue(rectPixel.green > 0.8f && rectPixel.red < 0.2f && rectPixel.blue < 0.2f, "rect should be green")
            val linePixel = pixels[50, 95]
            assertTrue(linePixel.blue > 0.8f && linePixel.red < 0.2f && linePixel.green < 0.2f, "line should be blue")
            val arcPixel = pixels[80, 26]
            assertTrue(arcPixel.red > 0.8f && arcPixel.green > 0.8f && arcPixel.blue < 0.2f, "arc should be yellow")

            canvas.performClick()
            val event = events.single()
            assertEquals("map-1", event.cid)
            assertEquals("click", event.event)
            val payload = event.payload as JsonObject
            assertEquals(50, (payload["x"] as JsonPrimitive).content.toInt())
            assertEquals(50, (payload["y"] as JsonPrimitive).content.toInt())
            assertEquals(1, (payload["button"] as JsonPrimitive).content.toInt())
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `renders image node from readable file and dispatches click`() =
        runComposeUiTest {
            val directory = Files.createTempDirectory("webui-image-render-test")
            try {
                val imageFile = directory.resolve("map.png").toFile()
                val image = BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB)
                val graphics = image.createGraphics()
                graphics.color = java.awt.Color(0, 0, 255)
                graphics.fillRect(0, 0, 4, 4)
                graphics.dispose()
                ImageIO.write(image, "png", imageFile)
                val events = mutableListOf<Event>()
                val tree =
                    WebUiNode(
                        cid = "img-1",
                        type = "image",
                        props =
                            mapOf(
                                "src" to JsonPrimitive(imageFile.toURI().toString()),
                                "width" to JsonPrimitive(40),
                                "height" to JsonPrimitive(40),
                            ),
                    )
                setContent {
                    Box(modifier = Modifier.background(Color.White)) {
                        LichWebUiNodeView(
                            node = tree,
                            onEvent = { cid, event, payload ->
                                events.add(Event(cid, event, payload))
                            },
                        )
                    }
                }

                waitForIdle()
                val imageNode = onNodeWithTag("webui-image")
                waitUntil(timeoutMillis = 5_000) {
                    runCatching {
                        val pixels = imageNode.captureToImage().toPixelMap()
                        val center = pixels[pixels.width / 2, pixels.height / 2]
                        center.blue > 0.8f && center.red < 0.2f && center.green < 0.2f
                    }.getOrDefault(false)
                }

                val pixels = imageNode.captureToImage().toPixelMap()
                assertEquals(40, pixels.width)
                assertEquals(40, pixels.height)
                val center = pixels[20, 20]
                assertTrue(center.blue > 0.8f && center.red < 0.2f && center.green < 0.2f, "base image should be blue")
                assertFalse(onAllNodesWithTag("webui-canvas").fetchSemanticsNodes().isNotEmpty())

                imageNode.performClick()
                val event = events.single()
                assertEquals("img-1", event.cid)
                assertEquals("click", event.event)
                val payload = event.payload as JsonObject
                assertEquals(20, (payload["x"] as JsonPrimitive).content.toInt())
                assertEquals(20, (payload["y"] as JsonPrimitive).content.toInt())
                assertEquals(1, (payload["button"] as JsonPrimitive).content.toInt())
            } finally {
                Files.walk(directory).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `renders menu items and dispatches clicks for enabled items`() =
        runComposeUiTest {
            val events = mutableListOf<Event>()
            val tree =
                WebUiNode(
                    type = "menu",
                    children =
                        listOf(
                            WebUiNode(
                                cid = "mi-1",
                                type = "menu_item",
                                props = mapOf("label" to JsonPrimitive("Players")),
                            ),
                            WebUiNode(
                                cid = "mi-2",
                                type = "menu_item",
                                props =
                                    mapOf(
                                        "label" to JsonPrimitive("Auto map"),
                                        "checked" to JsonPrimitive(true),
                                    ),
                            ),
                            WebUiNode(
                                cid = "mi-3",
                                type = "menu_item",
                                props =
                                    mapOf(
                                        "label" to JsonPrimitive("Disabled"),
                                        "disabled" to JsonPrimitive(true),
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

            onNodeWithText("Players").assertIsDisplayed().performClick()
            onNodeWithText("Auto map").assertIsDisplayed().performClick()
            onNodeWithText("Disabled").assertIsDisplayed().performClick()

            assertEquals(
                listOf(
                    Event("mi-1", "click", null),
                    Event("mi-2", "click", null),
                ),
                events,
            )
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `grid lays out children in rows and columns by placement props`() =
        runComposeUiTest {
            val tree =
                WebUiNode(
                    type = "grid",
                    children =
                        listOf(
                            gridText("row1-col0", left = 0, top = 1),
                            gridText("row0-col1", left = 1, top = 0),
                            gridText("row1-col1", left = 1, top = 1),
                            gridText("row0-col0", left = 0, top = 0),
                        ),
                )
            setContent {
                LichWebUiNodeView(node = tree, onEvent = { _, _, _ -> })
            }

            val row0col0 = onNodeWithText("row0-col0").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val row0col1 = onNodeWithText("row0-col1").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val row1col0 = onNodeWithText("row1-col0").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val row1col1 = onNodeWithText("row1-col1").assertIsDisplayed().fetchSemanticsNode().boundsInRoot

            assertTrue(row0col0.left < row0col1.left, "second column should sit to the right of the first")
            assertTrue(kotlin.math.abs(row0col0.top - row0col1.top) < 2f, "same row should share a top edge")
            assertTrue(row1col0.top > row0col0.top, "second row should sit below the first")
            assertTrue(row1col1.left < row1col1.right && row1col1.left > row1col0.left)
            assertTrue(kotlin.math.abs(row0col0.left - row1col0.left) < 2f, "columns should align across rows")
            assertTrue(kotlin.math.abs(row0col1.left - row1col1.left) < 2f, "columns should align across rows")
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `grid aligns columns across rows with different cell counts and spans`() =
        runComposeUiTest {
            val tree =
                WebUiNode(
                    type = "grid",
                    children =
                        listOf(
                            gridText("r0c0", left = 0, top = 0),
                            gridText("r0c1", left = 1, top = 0),
                            gridText("r0c2", left = 2, top = 0),
                            gridText("r1c0", left = 0, top = 1),
                            gridText("r1span", left = 1, top = 1, width = 2),
                            gridText("r2c0", left = 0, top = 2),
                            gridText("r2c2", left = 2, top = 2),
                        ),
                )
            setContent {
                LichWebUiNodeView(node = tree, onEvent = { _, _, _ -> })
            }

            val r0c0 = onNodeWithText("r0c0").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val r0c1 = onNodeWithText("r0c1").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val r0c2 = onNodeWithText("r0c2").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val r1c0 = onNodeWithText("r1c0").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val r1span = onNodeWithText("r1span").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val r2c0 = onNodeWithText("r2c0").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val r2c2 = onNodeWithText("r2c2").assertIsDisplayed().fetchSemanticsNode().boundsInRoot

            assertTrue(kotlin.math.abs(r0c0.left - r1c0.left) < 2f, "column 0 should align across rows")
            assertTrue(kotlin.math.abs(r0c0.left - r2c0.left) < 2f, "column 0 should align across rows")
            assertTrue(
                kotlin.math.abs(r0c1.left - r1span.left) < 2f,
                "spanning cell should start at column 1 rather than halfway across the row",
            )
            assertTrue(
                kotlin.math.abs(r0c2.left - r2c2.left) < 2f,
                "column 2 should align even when the middle column is empty",
            )
            assertTrue(r1span.right > r0c1.right, "spanning cell should be wider than one column")
            assertTrue(r1span.right <= r0c2.right + 1f, "spanning cell should end at column 2")
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `grid preserves signed coordinates crossing zero on both axes`() =
        runComposeUiTest {
            val tree =
                WebUiNode(
                    type = "grid",
                    children =
                        listOf(
                            gridText("r0-c0", left = 0, top = 0),
                            gridText("r-1-c-1", left = -1, top = -1),
                            gridText("r-1-c0", left = 0, top = -1),
                            gridText("r0-c-1", left = -1, top = 0),
                            gridText("r1-c1", left = 1, top = 1),
                        ),
                )
            setContent {
                Box(modifier = Modifier.size(width = 300.dp, height = 200.dp)) {
                    LichWebUiNodeView(node = tree, onEvent = { _, _, _ -> })
                }
            }

            val topLeft = onNodeWithText("r-1-c-1").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val topMid = onNodeWithText("r-1-c0").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val midLeft = onNodeWithText("r0-c-1").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val midMid = onNodeWithText("r0-c0").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val botRight = onNodeWithText("r1-c1").assertIsDisplayed().fetchSemanticsNode().boundsInRoot

            assertTrue(topLeft.top < midLeft.top, "row -1 should sit above row 0")
            assertTrue(midLeft.top < botRight.top, "row 0 should sit above row 1")
            assertTrue(kotlin.math.abs(topLeft.top - topMid.top) < 2f, "row -1 cells should share a top edge")
            assertTrue(kotlin.math.abs(midLeft.top - midMid.top) < 2f, "row 0 cells should share a top edge")
            assertTrue(topLeft.left < topMid.left, "column -1 should sit left of column 0")
            assertTrue(midLeft.left < midMid.left, "row 0 column -1 should sit left of column 0")
            assertTrue(midMid.right < botRight.left, "column 1 should sit right of column 0")
            assertTrue(kotlin.math.abs(topLeft.left - midLeft.left) < 2f, "column -1 should align across rows")
            assertTrue(kotlin.math.abs(topMid.left - midMid.left) < 2f, "column 0 should align across rows")
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `heightless scrolled node scrolls inside dialog without unbounded measurement`() =
        runComposeUiTest {
            val tree =
                WebUiNode(
                    type = "scrolled",
                    children =
                        (1..40).map { line ->
                            WebUiNode(
                                type = "text",
                                props = mapOf("text" to JsonPrimitive("Line $line")),
                            )
                        },
                )
            val state =
                LichWebUiDialogState(
                    isOpen = true,
                    connectionState =
                        LichWebUiConnectionState.Connected(viewer = "viewer", contractVersion = 1),
                    pages = listOf(WebUiPageDescriptor(address = "p1", title = "Page One")),
                    selectedPageAddress = "p1",
                    activeRender = WebUiServerMessage.Render(page = "p1", generation = 1, tree = tree),
                )
            setContent {
                Box(modifier = Modifier.size(width = 400.dp, height = 500.dp)) {
                    LichWebUiDialogContent(
                        state = state,
                        onSelectPage = {},
                        onEvent = { _, _, _ -> },
                        onClose = {},
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }

            waitForIdle()
            val scrollbar = onAllNodesWithTag("webui-scrollbar")[0]
            val beforeThumb = scrollbar.captureToImage().toPixelMap().scrollbarThumbRows()
            val bottom = onNodeWithText("Line 40")
            bottom.assertIsNotDisplayed()
            onNodeWithTag("webui-scrolled").performScrollToNode(hasText("Line 40"))
            waitForIdle()
            bottom.assertIsDisplayed()
            val afterThumb = scrollbar.captureToImage().toPixelMap().scrollbarThumbRows()
            assertTrue(
                afterThumb.first > beforeThumb.first,
                "scrollbar thumb should move down as content scrolls (before=$beforeThumb after=$afterThumb)",
            )
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `scrollbar thumb moves in a short scrolled viewport`() =
        runComposeUiTest {
            val tree =
                WebUiNode(
                    type = "scrolled",
                    props = mapOf("height" to JsonPrimitive(24)),
                    children =
                        (1..40).map { line ->
                            WebUiNode(
                                type = "text",
                                props = mapOf("text" to JsonPrimitive("Line $line")),
                            )
                        },
                )
            setContent {
                Box(modifier = Modifier.size(width = 200.dp, height = 60.dp).background(Color.Black)) {
                    LichWebUiNodeView(node = tree, onEvent = { _, _, _ -> })
                }
            }

            waitForIdle()
            val scrollbar = onNodeWithTag("webui-scrollbar")
            val beforeThumb = scrollbar.captureToImage().toPixelMap().scrollbarThumbRows()
            onNodeWithTag("webui-scrolled").performScrollToNode(hasText("Line 40"))
            waitForIdle()
            val afterThumb = scrollbar.captureToImage().toPixelMap().scrollbarThumbRows()
            assertTrue(
                afterThumb.first > beforeThumb.first,
                "short viewport thumb should still have travel (before=$beforeThumb after=$afterThumb)",
            )
            assertTrue(
                beforeThumb.last < 24 - 1 || afterThumb.last <= 24 - 1,
                "thumb should stay inside the viewport",
            )
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `grid without placement props renders children in order`() =
        runComposeUiTest {
            val tree =
                WebUiNode(
                    type = "grid",
                    children =
                        listOf(
                            gridText("first"),
                            gridText("second"),
                            gridText("third"),
                        ),
                )
            setContent {
                Box(modifier = Modifier.size(width = 300.dp, height = 200.dp)) {
                    LichWebUiNodeView(node = tree, onEvent = { _, _, _ -> })
                }
            }

            val first = onNodeWithText("first").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val second = onNodeWithText("second").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val third = onNodeWithText("third").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(first.top < second.top, "fallback should stack children in order")
            assertTrue(second.top < third.top, "fallback should stack children in order")
            assertTrue(kotlin.math.abs(first.left - second.left) < 2f, "fallback should share one full-width column")
            assertTrue(kotlin.math.abs(second.left - third.left) < 2f, "fallback should share one full-width column")
            assertTrue(
                first.right - first.left > 250f,
                "fallback children should use the full available width rather than one column each",
            )
            assertTrue(
                kotlin.math.abs(second.right - third.right) < 2f,
                "fallback children should share the same right edge",
            )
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

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `notebook renders only active tab content and dispatches select_tab`() =
        runComposeUiTest {
            val events = mutableListOf<Event>()
            val tree =
                WebUiNode(
                    cid = "nb-1",
                    type = "notebook",
                    props =
                        mapOf(
                            "active_tab" to JsonPrimitive(0),
                            "tab_labels" to
                                buildJsonArray {
                                    add(JsonPrimitive("First"))
                                    add(JsonPrimitive("Second"))
                                },
                        ),
                    children =
                        listOf(
                            WebUiNode(type = "text", props = mapOf("text" to JsonPrimitive("Tab zero content"))),
                            WebUiNode(type = "text", props = mapOf("text" to JsonPrimitive("Tab one content"))),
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

            onNodeWithText("Tab zero content").assertIsDisplayed()
            onNodeWithText("Tab one content").assertDoesNotExist()
            onNodeWithText("First").assertIsDisplayed()
            onNodeWithText("Second").assertIsDisplayed().performClick()

            assertEquals(
                listOf(Event("nb-1", "select_tab", JsonPrimitive(1))),
                events,
            )
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `switching notebook tab while field is focused does not focus incoming field`() =
        runComposeUiTest {
            var activeTab by mutableIntStateOf(0)

            fun notebook(): WebUiNode =
                WebUiNode(
                    cid = "nb-1",
                    type = "notebook",
                    props =
                        mapOf(
                            "active_tab" to JsonPrimitive(activeTab),
                            "tab_labels" to
                                buildJsonArray {
                                    add(JsonPrimitive("First"))
                                    add(JsonPrimitive("Second"))
                                },
                        ),
                    children =
                        listOf(
                            WebUiNode(
                                cid = "inp-0",
                                type = "input",
                                props = mapOf("value" to JsonPrimitive("page zero")),
                            ),
                            WebUiNode(
                                cid = "inp-1",
                                type = "input",
                                props = mapOf("value" to JsonPrimitive("page one")),
                            ),
                        ),
                )
            setContent {
                LichWebUiNodeView(node = notebook(), onEvent = { _, _, _ -> })
            }

            onNode(hasSetTextAction() and hasText("page zero"))
                .performClick()
                .assertIsFocused()
            mainClock.autoAdvance = false
            activeTab = 1
            mainClock.advanceTimeByFrame()
            waitForIdle()

            onNode(hasSetTextAction() and hasText("page one"))
                .assertIsDisplayed()
                .assertIsNotFocused()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `select toggles options and dispatches change index`() =
        runComposeUiTest {
            val events = mutableListOf<Event>()
            val tree =
                WebUiNode(
                    cid = "select-1",
                    type = "select",
                    props =
                        mapOf(
                            "options" to
                                buildJsonArray {
                                    add(JsonPrimitive("Alpha"))
                                    add(JsonPrimitive("Beta"))
                                },
                            "active" to JsonPrimitive(0),
                            "disabled" to JsonPrimitive(false),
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

            onNodeWithText("Alpha").assertIsDisplayed()
            onNodeWithText("Beta").assertDoesNotExist()
            onNodeWithText("Alpha").performClick()
            onNodeWithText("Beta").assertIsDisplayed().performClick()

            assertEquals(
                listOf(Event("select-1", "change", JsonPrimitive(1))),
                events,
            )
            onNodeWithText("Beta").assertDoesNotExist()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `unselected select shows accessible label and indicator and selects first option`() =
        runComposeUiTest {
            val events = mutableListOf<Event>()
            var active by mutableIntStateOf(-1)
            setContent {
                Box(modifier = Modifier.background(Color.White)) {
                    LichWebUiNodeView(
                        node =
                            WebUiNode(
                                cid = "select-unselected",
                                type = "select",
                                props =
                                    mapOf(
                                        "options" to
                                            buildJsonArray {
                                                add(JsonPrimitive("Alpha"))
                                                add(JsonPrimitive("Beta"))
                                            },
                                        "active" to JsonPrimitive(active),
                                        "disabled" to JsonPrimitive(false),
                                    ),
                            ),
                        onEvent = { cid, event, payload ->
                            events.add(Event(cid, event, payload))
                            if (event == "change") {
                                active = (payload as? JsonPrimitive)?.intOrNull ?: -1
                            }
                        },
                    )
                }
            }

            val trigger =
                onNodeWithTag("webui-select")
                    .assertIsDisplayed()
                    .assertHasClickAction()
            val triggerBounds = trigger.fetchSemanticsNode().boundsInRoot
            assertTrue(triggerBounds.width > 16f && triggerBounds.height > 12f, "unselected select should have labeled trigger bounds")
            onNodeWithText("Select...").assertIsDisplayed().assertHasClickAction()
            onNodeWithText("v", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithText("Alpha").assertDoesNotExist()

            trigger.performTouchInput { click() }
            waitForIdle()
            onNodeWithText("^", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithText("Alpha").assertIsDisplayed().performTouchInput { click() }
            waitForIdle()

            assertEquals(
                listOf(Event("select-unselected", "change", JsonPrimitive(0))),
                events,
            )
            onNodeWithText("Alpha").assertIsDisplayed()
            onNodeWithText("Beta").assertDoesNotExist()
            onNodeWithText("v", useUnmergedTree = true).assertIsDisplayed()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `expander hides children while collapsed and dispatches toggle`() =
        runComposeUiTest {
            val events = mutableListOf<Event>()
            var expanded by mutableStateOf(false)
            setContent {
                LichWebUiNodeView(
                    node =
                        WebUiNode(
                            cid = "exp-1",
                            type = "expander",
                            props =
                                mapOf(
                                    "label" to JsonPrimitive("Details"),
                                    "expanded" to JsonPrimitive(expanded),
                                ),
                            children =
                                listOf(
                                    WebUiNode(type = "text", props = mapOf("text" to JsonPrimitive("Hidden child"))),
                                ),
                        ),
                    onEvent = { cid, event, payload ->
                        events.add(Event(cid, event, payload))
                        if (event == "toggle") {
                            expanded = (payload as? JsonPrimitive)?.booleanOrNull ?: false
                        }
                    },
                )
            }

            onNodeWithText("> Details").assertIsDisplayed()
            onNodeWithText("Hidden child").assertDoesNotExist()
            onNodeWithText("> Details").performClick()
            waitForIdle()

            onNodeWithText("v Details").assertIsDisplayed()
            onNodeWithText("Hidden child").assertIsDisplayed()
            assertEquals(
                listOf(Event("exp-1", "toggle", JsonPrimitive(true))),
                events,
            )
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `table renders header and rows and dispatches select_row`() =
        runComposeUiTest {
            val events = mutableListOf<Event>()
            val tree =
                WebUiNode(
                    cid = "table-1",
                    type = "table",
                    props =
                        mapOf(
                            "columns" to
                                buildJsonArray {
                                    add(JsonPrimitive("Name"))
                                    add(JsonPrimitive("Level"))
                                },
                            "rows" to
                                buildJsonArray {
                                    add(
                                        buildJsonArray {
                                            add(JsonPrimitive("Alice"))
                                            add(JsonPrimitive("10"))
                                        },
                                    )
                                    add(
                                        buildJsonArray {
                                            add(JsonPrimitive("Bob"))
                                            add(JsonPrimitive("20"))
                                        },
                                    )
                                },
                            "selected_row" to JsonPrimitive(0),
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

            onNodeWithText("Name").assertIsDisplayed()
            onNodeWithText("Level").assertIsDisplayed()
            onNodeWithText("Alice").assertIsDisplayed()
            onNodeWithText("Bob").assertIsDisplayed().performClick()

            assertEquals(
                listOf(Event("table-1", "select_row", JsonPrimitive(1))),
                events,
            )
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `table aligns cells across a row with multiline content and clicks the same row`() =
        runComposeUiTest {
            val events = mutableListOf<Event>()
            val tree =
                WebUiNode(
                    cid = "table-1",
                    type = "table",
                    props =
                        mapOf(
                            "columns" to
                                buildJsonArray {
                                    add(JsonPrimitive("Name"))
                                    add(JsonPrimitive("Level"))
                                },
                            "rows" to
                                buildJsonArray {
                                    add(
                                        buildJsonArray {
                                            add(JsonPrimitive("Long\nmultiline\ncell"))
                                            add(JsonPrimitive("10"))
                                        },
                                    )
                                    add(
                                        buildJsonArray {
                                            add(JsonPrimitive("Bob"))
                                            add(JsonPrimitive("20"))
                                        },
                                    )
                                },
                            "selected_row" to JsonPrimitive(-1),
                        ),
                )
            setContent {
                Box(modifier = Modifier.size(width = 240.dp, height = 240.dp)) {
                    LichWebUiNodeView(
                        node = tree,
                        onEvent = { cid, event, payload ->
                            events.add(Event(cid, event, payload))
                        },
                    )
                }
            }

            val row0Col0 =
                onNodeWithText("Long\nmultiline\ncell", useUnmergedTree = true)
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .boundsInRoot
            val row0Col1 =
                onNodeWithText("10", useUnmergedTree = true)
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .boundsInRoot
            val row1Col0 =
                onNodeWithText("Bob", useUnmergedTree = true)
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .boundsInRoot
            val row1Col1 =
                onNodeWithText("20", useUnmergedTree = true)
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .boundsInRoot

            assertTrue(
                kotlin.math.abs(row0Col0.left - row1Col0.left) < 2f,
                "first column should align across rows",
            )
            assertTrue(
                kotlin.math.abs(row0Col1.left - row1Col1.left) < 2f,
                "second column should align across rows",
            )
            assertTrue(
                kotlin.math.abs(row1Col0.top - row1Col1.top) < 2f,
                "cells in the same row should share a top edge even when a cell wraps",
            )
            assertTrue(
                row1Col0.top >= row0Col0.bottom - 1f,
                "second row should sit below the multiline row",
            )

            onNodeWithText("10", useUnmergedTree = true).performTouchInput { click() }
            onNodeWithText("Bob", useUnmergedTree = true).performTouchInput { click() }
            onNodeWithText("20", useUnmergedTree = true).performTouchInput { click() }

            assertEquals(
                listOf(
                    Event("table-1", "select_row", JsonPrimitive(0)),
                    Event("table-1", "select_row", JsonPrimitive(1)),
                    Event("table-1", "select_row", JsonPrimitive(1)),
                ),
                events,
            )
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `select and table in a row share width with input and leave room for button`() =
        runComposeUiTest {
            val events = mutableListOf<Event>()
            val longOption =
                "This is a very long dropdown option that should wrap instead of pushing the following button out of the row"
            val wideColumns = listOf("Name", "Level", "Guild", "Status")
            val wideRow =
                listOf(
                    "A rather long character name",
                    "Champion level one hundred",
                    "Order of the Long Guild",
                    "Somewhere far away",
                )
            val tree =
                WebUiNode(
                    type = "column",
                    children =
                        listOf(
                            WebUiNode(
                                type = "row",
                                children =
                                    listOf(
                                        WebUiNode(
                                            cid = "row-select-input",
                                            type = "input",
                                            props = mapOf("value" to JsonPrimitive("Query")),
                                        ),
                                        WebUiNode(
                                            cid = "row-select",
                                            type = "select",
                                            props =
                                                mapOf(
                                                    "options" to
                                                        buildJsonArray {
                                                            add(JsonPrimitive("Short"))
                                                            add(JsonPrimitive(longOption))
                                                        },
                                                    "active" to JsonPrimitive(0),
                                                ),
                                        ),
                                        WebUiNode(
                                            cid = "after-select",
                                            type = "button",
                                            props = mapOf("label" to JsonPrimitive("After select")),
                                        ),
                                    ),
                            ),
                            WebUiNode(
                                type = "row",
                                children =
                                    listOf(
                                        WebUiNode(
                                            cid = "row-table-input",
                                            type = "input",
                                            props = mapOf("value" to JsonPrimitive("Filter")),
                                        ),
                                        WebUiNode(
                                            cid = "row-table",
                                            type = "table",
                                            props =
                                                mapOf(
                                                    "columns" to
                                                        buildJsonArray {
                                                            wideColumns.forEach { add(JsonPrimitive(it)) }
                                                        },
                                                    "rows" to
                                                        buildJsonArray {
                                                            add(
                                                                buildJsonArray {
                                                                    wideRow.forEach { add(JsonPrimitive(it)) }
                                                                },
                                                            )
                                                            add(
                                                                buildJsonArray {
                                                                    add(JsonPrimitive("Bob"))
                                                                    add(JsonPrimitive("20"))
                                                                },
                                                            )
                                                        },
                                                    "selected_row" to JsonPrimitive(-1),
                                                ),
                                        ),
                                        WebUiNode(
                                            cid = "after-table",
                                            type = "button",
                                            props = mapOf("label" to JsonPrimitive("After table")),
                                        ),
                                    ),
                            ),
                        ),
                )
            setContent {
                Box(modifier = Modifier.size(width = 320.dp, height = 800.dp)) {
                    LichWebUiNodeView(
                        node = tree,
                        onEvent = { cid, event, payload ->
                            events.add(Event(cid, event, payload))
                        },
                    )
                }
            }

            onNode(hasSetTextAction() and hasText("Query")).assertIsDisplayed()
            onNode(hasSetTextAction() and hasText("Filter")).assertIsDisplayed()

            val selectTrigger = onNodeWithTag("webui-select").assertIsDisplayed()
            assertTrue(selectTrigger.fetchSemanticsNode().boundsInRoot.width > 1f, "select should get non-zero width")
            selectTrigger.performTouchInput { click() }
            onNodeWithText(longOption).assertIsDisplayed().performTouchInput { click() }

            val selectButton = onNodeWithText("After select").assertIsDisplayed()
            val tableButton = onNodeWithText("After table").assertIsDisplayed()
            assertTrue(selectButton.fetchSemanticsNode().boundsInRoot.width > 1f, "button after select should be visible")
            assertTrue(tableButton.fetchSemanticsNode().boundsInRoot.width > 1f, "button after table should be visible")

            val tableRow = onNodeWithText("Bob", useUnmergedTree = true).assertIsDisplayed()
            assertTrue(tableRow.fetchSemanticsNode().boundsInRoot.width > 1f, "table should get non-zero width")
            tableRow.performTouchInput { click() }

            selectButton.performTouchInput { click() }
            tableButton.performTouchInput { click() }

            assertEquals(
                listOf(
                    Event("row-select", "change", JsonPrimitive(1)),
                    Event("row-table", "select_row", JsonPrimitive(1)),
                    Event("after-select", "click", null),
                    Event("after-table", "click", null),
                ),
                events,
            )
        }

    private fun gridText(
        text: String,
        left: Int? = null,
        top: Int? = null,
        width: Int? = null,
    ): WebUiNode {
        val props = mutableMapOf<String, JsonElement>("text" to JsonPrimitive(text))
        if (left != null) props["grid_left"] = JsonPrimitive(left)
        if (top != null) props["grid_top"] = JsonPrimitive(top)
        if (width != null) props["grid_width"] = JsonPrimitive(width)
        return WebUiNode(type = "text", props = props)
    }

    private fun rgba(
        red: Float,
        green: Float,
        blue: Float,
        alpha: Float = 1f,
    ): JsonArray =
        buildJsonArray {
            add(JsonPrimitive(red))
            add(JsonPrimitive(green))
            add(JsonPrimitive(blue))
            add(JsonPrimitive(alpha))
        }

    private fun PixelMap.isNonWhitePixel(
        x: Int,
        y: Int,
    ): Boolean {
        val pixel = this[x, y]
        return pixel.alpha > 0.5f && (pixel.red < 0.9f || pixel.green < 0.9f || pixel.blue < 0.9f)
    }

    private fun PixelMap.scrollbarThumbRows(): IntRange {
        val columns = (width - 12).coerceAtLeast(0) until width
        val rows =
            (0 until height).filter { y ->
                columns.any { x -> this[x, y].red > 0.3f }
            }
        assertTrue(rows.isNotEmpty(), "scrollbar thumb should be drawn")
        return rows.first()..rows.last()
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
