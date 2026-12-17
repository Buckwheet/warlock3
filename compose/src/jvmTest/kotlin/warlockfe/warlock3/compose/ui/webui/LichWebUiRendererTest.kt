package warlockfe.warlock3.compose.ui.webui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsEqualTo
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
import kotlin.test.Test
import kotlin.test.assertEquals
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
            setContent {
                val density = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(density.density, fontScale = 2f),
                ) {
                    LichWebUiNodeView(
                        node = checkboxes,
                        onEvent = { cid, event, payload ->
                            events.add(Event(cid, event, payload))
                        },
                    )
                }
            }

            onAllNodesWithTag("checkbox-mark", useUnmergedTree = true).fetchSemanticsNodes().let { marks ->
                assertEquals(1, marks.size)
            }
            onAllNodesWithTag("checkbox-box", useUnmergedTree = true)
                .also {
                    assertEquals(2, it.fetchSemanticsNodes().size)
                }[0]
                .assertWidthIsEqualTo(16.dp)
            onAllNodesWithTag("checkbox-box", useUnmergedTree = true)[1].assertWidthIsEqualTo(16.dp)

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
}
