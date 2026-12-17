package warlockfe.warlock3.compose.ui.webui

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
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
