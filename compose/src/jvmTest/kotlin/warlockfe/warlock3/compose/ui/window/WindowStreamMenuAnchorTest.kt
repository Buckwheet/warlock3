package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import warlockfe.warlock3.compose.util.HighlightIndex
import warlockfe.warlock3.core.client.WarlockAction
import warlockfe.warlock3.core.client.WarlockMenuData
import warlockfe.warlock3.core.text.StyleDefinition
import warlockfe.warlock3.core.util.SoundPlayer
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A stream link's menu anchors in the content container's coordinates: the press is observed once on
 * it, so a click on any row reaches [WindowViewScaffold]'s anchor unshifted by list or row padding.
 */
@OptIn(ExperimentalTestApi::class)
class WindowStreamMenuAnchorTest {
    @Test
    fun clicksAnchorTheMenuInContainerCoordinatesAcrossRows() =
        runComposeUiTest {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val stream = stream(scope)
                stream.lines.value =
                    (0L until 6L).map { serial ->
                        StreamTextLine(
                            text = AnnotatedString("row $serial"),
                            entireLineStyle = null,
                            serialNumber = serial,
                            showWhenClosed = null,
                            isPrompt = false,
                        )
                    }
                val uiState =
                    WindowUiState(
                        name = "main",
                        windowInfo = mutableStateOf(null),
                        style = StyleDefinition(),
                        data = StreamWindowData(stream),
                    )
                var anchor: Offset? = null
                var dismiss: (() -> Unit)? = null
                setContent {
                    WindowViewScaffold(
                        uiState = uiState,
                        canHide = false,
                        defaultStyle = StyleDefinition(),
                        isSelected = true,
                        openWindows = listOf("main"),
                        menuData = WarlockMenuData(id = 7, items = emptyList()),
                        onActionClick = { 7 },
                        onCloseClick = {},
                        onSelect = {},
                        onOpenWindowSettings = {},
                        clearStream = {},
                        scrollEvents = emptyList(),
                        handledScrollEvent = {},
                        defaultFontSize = 20.sp,
                        surface = { modifier, content -> Box(modifier) { content() } },
                        header = { _, _ -> },
                        listContainer = { _, _, content -> content() },
                        actionContextMenu = { offset, _, onDismiss ->
                            anchor = offset
                            dismiss = onDismiss
                        },
                        panelContent = { _, _, _, _, _ -> },
                    )
                }
                waitForIdle()
                for (press in listOf(Offset(120f, 10f), Offset(200f, 100f))) {
                    onRoot().performMouseInput { click(press) }
                    // The menu arrives from the server as a response to the link, after the press.
                    runOnUiThread { stream.actionHandler?.invoke(WarlockAction.RequestMenu("row", null)) }
                    waitForIdle()
                    assertEquals(press, anchor, "the menu must open at the click in container coordinates")
                    runOnUiThread { dismiss?.invoke() }
                    waitForIdle()
                }
            } finally {
                scope.cancel()
            }
        }

    private fun stream(scope: CoroutineScope) =
        ComposeTextStream(
            id = "main",
            maxLines = 100,
            markLinks = false,
            showImages = false,
            showTimestamps = false,
            suppressPrompts = false,
            highlights = MutableStateFlow(HighlightIndex(emptyList())),
            names = MutableStateFlow(emptyList()),
            ignores = MutableStateFlow(emptyList()),
            alterations = MutableStateFlow(emptyList()),
            presets = MutableStateFlow(emptyMap()),
            monoFont = MutableStateFlow(null),
            soundPlayer =
                object : SoundPlayer {
                    override suspend fun playSound(filename: String): String? = null
                },
            workQueue = StreamWorkQueue(scope),
            scope = scope,
        )
}
