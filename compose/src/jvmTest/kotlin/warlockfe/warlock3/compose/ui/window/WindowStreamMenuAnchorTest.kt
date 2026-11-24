package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import warlockfe.warlock3.compose.util.HighlightIndex
import warlockfe.warlock3.core.client.WarlockAction
import warlockfe.warlock3.core.client.WarlockMenuData
import warlockfe.warlock3.core.text.StyleDefinition
import warlockfe.warlock3.core.text.StyledString
import warlockfe.warlock3.core.text.WarlockStyle
import warlockfe.warlock3.core.util.SoundPlayer
import kotlin.test.Test
import kotlin.test.assertNotNull

@OptIn(ExperimentalTestApi::class)
class WindowStreamMenuAnchorTest {
    @Test
    fun clicksAnchorTheMenuInContainerCoordinatesAcrossRows() =
        runComposeUiTest {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val workQueue = StreamWorkQueue(scope)
                val stream =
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
                        workQueue = workQueue,
                        scope = scope,
                    )
                runBlocking {
                    listOf("menu 0", "menu 1").forEach {
                        val action = WarlockAction.RequestMenu(it, null)
                        stream.appendLine(StyledString(it, WarlockStyle.Link(action)))
                    }
                    workQueue.awaitFlushed()
                }
                val uiState = WindowUiState("main", mutableStateOf(null), StyleDefinition(), data = StreamWindowData(stream))
                var offset: Offset? = null
                var container: Offset? = null
                var dismiss: (() -> Unit)? = null
                setContent {
                    WindowViewScaffold(
                        uiState = uiState,
                        canHide = false,
                        defaultStyle = StyleDefinition(),
                        isSelected = true,
                        openWindows = listOf("main"),
                        onActionClick = { 7 },
                        menuData = WarlockMenuData(id = 7, items = emptyList()),
                        onCloseClick = {},
                        onSelect = {},
                        onOpenWindowSettings = {},
                        clearStream = {},
                        scrollEvents = emptyList(),
                        handledScrollEvent = {},
                        defaultFontSize = 20.sp,
                        surface = { modifier, content -> Box(modifier) { content() } },
                        header = { _, _ -> Box(Modifier.height(48.dp)) },
                        listContainer = { _, _, content -> content() },
                        actionContextMenu = { clickOffset, _, onDismiss ->
                            offset = clickOffset
                            dismiss = onDismiss
                            // A popup in this slot anchors to the box these bounds belong to.
                            Box(Modifier.fillMaxSize().onGloballyPositioned { container = it.boundsInRoot().topLeft })
                        },
                        panelContent = { _, _, _, _, _ -> },
                    )
                }
                val clicks = mutableListOf<Offset>()
                for (label in listOf("menu 0", "menu 1")) {
                    val link = onNodeWithText(label, useUnmergedTree = true)
                    clicks += link.fetchSemanticsNode().boundsInRoot.center
                    link.performMouseInput { click() }
                    waitForIdle()
                    check(clicks.last() == assertNotNull(container) + assertNotNull(offset)) { "anchored at the press" }
                    runOnUiThread { dismiss?.invoke() }
                }
                check(clicks[1].y > clicks[0].y) { "the links must be on separate rows" }
            } finally {
                scope.cancel()
            }
        }
}
