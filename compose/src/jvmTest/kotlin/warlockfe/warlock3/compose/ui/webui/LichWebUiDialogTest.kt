package warlockfe.warlock3.compose.ui.webui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import warlockfe.warlock3.compose.util.LocalDarkTheme
import warlockfe.warlock3.core.webui.LichWebUiClient
import warlockfe.warlock3.core.webui.LichWebUiConnectionState
import warlockfe.warlock3.core.webui.WebUiNode
import warlockfe.warlock3.core.webui.WebUiPageDescriptor
import warlockfe.warlock3.core.webui.WebUiServerMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LichWebUiDialogTest {
    private data class Event(
        val cid: String,
        val event: String,
        val payload: JsonElement?,
    )

    private val p1 = WebUiPageDescriptor(address = "p1", title = "Page One")
    private val p2 = WebUiPageDescriptor(address = "p2", title = "Page Two")

    private fun connectedState(lastRefusal: WebUiServerMessage.Refusal? = null): LichWebUiDialogState =
        LichWebUiDialogState(
            isOpen = true,
            connectionState = LichWebUiConnectionState.Connected(viewer = "viewer", contractVersion = 1),
            pages = listOf(p1, p2),
            selectedPageAddress = p1.address,
            activeRender =
                WebUiServerMessage.Render(
                    page = p1.address,
                    generation = 1,
                    tree =
                        WebUiNode(
                            type = "column",
                            children =
                                listOf(
                                    WebUiNode(
                                        cid = "act-1",
                                        type = "button",
                                        props = mapOf("label" to JsonPrimitive("Do action")),
                                    ),
                                ),
                        ),
                ),
            lastRefusal = lastRefusal,
        )

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `selects a page tab and dispatches node and close events`() =
        runComposeUiTest {
            val selected = mutableListOf<String>()
            val events = mutableListOf<Event>()
            var closed = 0
            setContent {
                LichWebUiDialogContent(
                    state = connectedState(),
                    onSelectPage = { selected.add(it) },
                    onEvent = { cid, event, payload -> events.add(Event(cid, event, payload)) },
                    onClose = { closed++ },
                )
            }

            onNodeWithText("Lich WebUI").assertIsDisplayed()
            onNodeWithText("Connected").assertIsDisplayed()

            onNodeWithText("Page Two").performClick()
            onNodeWithText("Do action").performClick()
            onNodeWithText("Close").performClick()

            assertEquals(listOf(p2.address), selected)
            assertEquals(listOf(Event("act-1", "click", null)), events)
            assertEquals(1, closed)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `displays refusal message when present`() =
        runComposeUiTest {
            setContent {
                LichWebUiDialogContent(
                    state =
                        connectedState(
                            lastRefusal =
                                WebUiServerMessage.Refusal(
                                    reason = "stale_generation",
                                    message = "Refused: stale generation",
                                ),
                        ),
                    onSelectPage = {},
                    onEvent = { _, _, _ -> },
                    onClose = {},
                )
            }

            onNodeWithText("Refused: stale generation").assertIsDisplayed()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `dialog palette follows Warlock active theme`() =
        runComposeUiTest {
            val controller =
                LichWebUiDialogController(
                    client = LichWebUiClient(openTransport = { awaitCancellation() }),
                    scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                )
            controller.open("ws://example")
            setContent {
                Box(modifier = Modifier.size(width = 300.dp, height = 200.dp)) {
                    CompositionLocalProvider(LocalDarkTheme provides false) {
                        LichWebUiDialog(controller = controller, modifier = Modifier.fillMaxSize())
                    }
                }
            }

            waitForIdle()
            val lightHeader = onRoot().captureToImage().toPixelMap()[150, 4]
            assertTrue(
                lightHeader.red > 0.9f && lightHeader.green > 0.9f && lightHeader.blue > 0.9f,
                "light theme should produce a light header (was $lightHeader)",
            )
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `dialog palette is dark when Warlock is in dark mode`() =
        runComposeUiTest {
            val controller =
                LichWebUiDialogController(
                    client = LichWebUiClient(openTransport = { awaitCancellation() }),
                    scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                )
            controller.open("ws://example")
            setContent {
                Box(modifier = Modifier.size(width = 300.dp, height = 200.dp)) {
                    CompositionLocalProvider(LocalDarkTheme provides true) {
                        LichWebUiDialog(controller = controller, modifier = Modifier.fillMaxSize())
                    }
                }
            }

            waitForIdle()
            val darkHeader = onRoot().captureToImage().toPixelMap()[150, 4]
            assertTrue(
                darkHeader.red < 0.5f && darkHeader.green < 0.5f && darkHeader.blue < 0.5f,
                "dark theme should produce a dark header (was $darkHeader)",
            )
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `closed controller renders no dialog header or close button`() =
        runComposeUiTest {
            val client = LichWebUiClient(openTransport = { error("no transport expected") })
            val controller =
                LichWebUiDialogController(
                    client = client,
                    scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                )
            setContent {
                LichWebUiDialog(controller = controller)
            }

            assertTrue(
                onAllNodesWithText("Lich WebUI").fetchSemanticsNodes().isEmpty(),
                "closed dialog should not render its header",
            )
            assertTrue(
                onAllNodesWithText("Close").fetchSemanticsNodes().isEmpty(),
                "closed dialog should not render a Close button",
            )
        }
}
