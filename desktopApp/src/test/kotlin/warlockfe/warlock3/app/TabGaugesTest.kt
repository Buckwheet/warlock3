package warlockfe.warlock3.app

import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import warlockfe.warlock3.compose.ui.window.ComposePanelState
import warlockfe.warlock3.compose.ui.window.ComposeTextStream
import warlockfe.warlock3.compose.ui.window.PanelWindowData
import warlockfe.warlock3.compose.ui.window.StreamWindowData
import warlockfe.warlock3.compose.ui.window.StreamWorkQueue
import warlockfe.warlock3.compose.ui.window.WindowUiState
import warlockfe.warlock3.compose.util.HighlightIndex
import warlockfe.warlock3.core.client.PanelJustify
import warlockfe.warlock3.core.client.PanelObject
import warlockfe.warlock3.core.text.StyleDefinition
import warlockfe.warlock3.core.text.StyledString
import warlockfe.warlock3.core.util.SoundPlayer
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TabGaugesTest {
    private fun window(data: warlockfe.warlock3.compose.ui.window.WindowData?) =
        WindowUiState(
            name = "w",
            windowInfo = mutableStateOf(null),
            style = StyleDefinition(),
            data = data,
        )

    @Test
    fun `no tabs reads as an empty array, not null`() {
        val reg = MetricRegistry()
        TabGauges(reg)
        val snap = reg.snapshotJson()
        assertEquals(0, snap["tabs"]!!.jsonArray.size)
    }

    @Test
    fun `update replaces the list`() {
        val reg = MetricRegistry()
        val gauges = TabGauges(reg)
        gauges.update(
            listOf(
                TabStat("a", true, 1, 2, 2, 3),
                TabStat("b", true, 2, 4, 3, 5),
            ),
        )
        gauges.update(listOf(TabStat("c", false, 3, 6, 6, 9)))
        val arr = reg.snapshotJson()["tabs"]!!.jsonArray
        assertEquals(1, arr.size)
        assertEquals("c", arr[0].jsonObject["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a tab entry carries every field with the right value`() {
        val reg = MetricRegistry()
        val gauges = TabGauges(reg)
        gauges.update(listOf(TabStat("bob", true, 2, 10, 7, 4)))
        val obj = reg.snapshotJson()["tabs"]!!.jsonArray[0].jsonObject
        assertEquals("bob", obj["name"]!!.jsonPrimitive.content)
        assertEquals("true", obj["connected"]!!.jsonPrimitive.content)
        assertEquals(2, obj["windows"]!!.jsonPrimitive.long)
        assertEquals(10, obj["streamLines"]!!.jsonPrimitive.long)
        assertEquals(7, obj["maxStreamLines"]!!.jsonPrimitive.long)
        assertEquals(4, obj["panelObjects"]!!.jsonPrimitive.long)
    }

    @Test
    fun `the tabGauges capability is true`() {
        val reg = MetricRegistry()
        TabGauges(reg)
        assertEquals(
            true,
            reg
                .capabilitiesJson()["tabGauges"]!!
                .jsonPrimitive.content
                .toBoolean(),
        )
    }

    @Test
    fun `tabStatOf counts panel objects and windows`() {
        val panel = ComposePanelState("p")
        runBlocking {
            panel.setObject(PanelObject.Label("l1", null, null, null, null, null, null, null, null, "v1", PanelJustify.Left))
            panel.setObject(PanelObject.Label("l2", null, null, null, null, null, null, null, null, "v2", PanelJustify.Left))
            panel.updateState()
        }
        val windows =
            listOf(
                window(PanelWindowData(panel)),
                window(PanelWindowData(panel)),
            )
        val stat = tabStatOf("bob", true, windows)
        assertEquals(2, stat.windows)
        assertEquals(4, stat.panelObjects)
    }

    @Test
    fun `windows whose data is null add 0 to every sum`() {
        val stat = tabStatOf("bob", true, listOf(window(null), window(null)))
        assertEquals(2, stat.windows)
        assertEquals(0, stat.streamLines)
        assertEquals(0, stat.maxStreamLines)
        assertEquals(0, stat.panelObjects)
    }

    private fun newStream(id: String, scope: CoroutineScope) =
        ComposeTextStream(
            id = id,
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

    @Test
    fun `tabStatOf sums and maximizes stream lines from real streams`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val s1 = newStream("s1", scope)
                val s2 = newStream("s2", scope)
                repeat(3) { s1.appendLine(StyledString("line$it"), ignoreWhenBlank = false, showWhenClosed = null) }
                repeat(5) { s2.appendLine(StyledString("line$it"), ignoreWhenBlank = false, showWhenClosed = null) }
                withTimeout(5.seconds) { s1.lines.first { it.size == 3 } }
                withTimeout(5.seconds) { s2.lines.first { it.size == 5 } }
                val stat =
                    tabStatOf(
                        "bob",
                        true,
                        listOf(window(StreamWindowData(s1)), window(StreamWindowData(s2))),
                    )
                assertEquals(8, stat.streamLines)
                assertEquals(5, stat.maxStreamLines)
            } finally {
                scope.cancel()
            }
        }
}
