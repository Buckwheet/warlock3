package warlockfe.warlock3.app

import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.ui.game.GroupMirrorProfiling
import warlockfe.warlock3.compose.ui.window.ComposePanelState
import warlockfe.warlock3.compose.ui.window.PanelWindowData
import warlockfe.warlock3.compose.ui.window.WindowUiState
import warlockfe.warlock3.core.text.StyleDefinition
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class GroupMirrorGaugesTest {
    private fun uberBarWindow() =
        WindowUiState(
            "UberBar",
            mutableStateOf(null),
            StyleDefinition(),
            data = PanelWindowData(ComposePanelState("UberBar")),
        )

    @Test
    fun `unread gauges are JSON null and the groupMirror capability is false`() {
        val reg = MetricRegistry()
        GroupMirrorGauges(reg)
        val snap = reg.snapshotJson()
        assertEquals(JsonNull, snap["groupMirror.liveSiblings"])
        assertEquals("false", reg.capabilitiesJson()["groupMirror"]!!.jsonPrimitive.content)
    }

    @Test
    fun `update publishes the counts and turns the capability true`() {
        val reg = MetricRegistry()
        GroupMirrorGauges(reg).update(listOf(GroupMirrorStat(true, 2, 1)))
        val snap = reg.snapshotJson()
        assertEquals("true", snap["groupMirror.leaderPresent"]!!.jsonPrimitive.content)
        assertEquals(2, snap["groupMirror.liveSiblings"]!!.jsonPrimitive.long)
        assertEquals(1, snap["groupMirror.mirrorWindows"]!!.jsonPrimitive.long)
        assertEquals("true", reg.capabilitiesJson()["groupMirror"]!!.jsonPrimitive.content)
    }

    @Test
    fun `no leader reads false and zero, not null`() {
        val reg = MetricRegistry()
        GroupMirrorGauges(reg).update(listOf(GroupMirrorStat(false, 0, 0)))
        val snap = reg.snapshotJson()
        assertEquals("false", snap["groupMirror.leaderPresent"]!!.jsonPrimitive.content)
        assertEquals(0, snap["groupMirror.liveSiblings"]!!.jsonPrimitive.long)
        assertEquals(0, snap["groupMirror.mirrorWindows"]!!.jsonPrimitive.long)
    }

    @Test
    fun `counts add up across groups and leaderPresent is any`() {
        val combined = combineMirrorStats(listOf(GroupMirrorStat(true, 2, 1), GroupMirrorStat(false, 1, 0)))
        assertEquals(GroupMirrorStat(true, 3, 1), combined)
    }

    @Test
    fun `a group with a leader and two siblings reports liveSiblings 2`() {
        val a = GameState()
        val b = GameState()
        val c = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        sources[c] = FakePanelSource("C")
        val group = groupOf(a, b, c, sources = sources)
        group.setLeader(a)
        val stat = group.mirrorStat()
        assertTrue(stat.leaderPresent)
        assertEquals(2, stat.liveSiblings)
    }

    @Test
    fun `no leader means no live siblings and no mirror windows`() {
        val a = GameState()
        val b = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        val group = groupOf(a, b, sources = sources)
        val stat = group.mirrorStat()
        assertFalse(stat.leaderPresent)
        assertEquals(0, stat.liveSiblings)
        assertEquals(0, stat.mirrorWindows)
    }

    @Test
    fun `a live sibling without an UberBar window is live but not mirrored`() {
        val a = GameState()
        val b = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        val group = groupOf(a, b, sources = sources)
        group.setLeader(a)
        val stat = group.mirrorStat()
        assertEquals(1, stat.liveSiblings)
        assertEquals(0, stat.mirrorWindows)
    }

    @Test
    fun `mirrorWindows counts the mirrors once they publish`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] =
                FakePanelSource("B").apply {
                    windows.value = listOf(uberBarWindow())
                }
            val group = groupOf(a, b, sources = sources)
            group.setLeader(a)
            withTimeout(5.seconds) { group.mirrors.first { it.size == 1 } }
            assertEquals(1, group.mirrorStat().mirrorWindows)
        }

    @Test
    fun `two live siblings are tracked once each`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val c = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B")
            sources[c] = FakePanelSource("C")
            val group = groupOf(a, b, c, sources = sources)
            group.setLeader(a)
            withTimeout(5.seconds) { while (group.trackedSiblingCount.get() != 2) delay(10) }
            assertEquals(2, group.mirrorStat().liveSiblings)
        }

    @Test
    fun `closing a sibling drops it from the tracked count`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val c = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B")
            sources[c] = FakePanelSource("C")
            val group = groupOf(a, b, c, sources = sources)
            group.setLeader(a)
            withTimeout(5.seconds) { while (group.trackedSiblingCount.get() != 2) delay(10) }
            group.closeTab(b)
            withTimeout(5.seconds) { while (group.trackedSiblingCount.get() != 1) delay(10) }
            assertEquals(1, group.mirrorStat().liveSiblings)
        }

    @Test
    fun `no leader tracks nothing`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B")
            val group = groupOf(a, b, sources = sources)
            assertEquals(0, group.trackedSiblingCount.get())
            group.setLeader(a)
            withTimeout(5.seconds) { while (group.trackedSiblingCount.get() != 1) delay(10) }
            group.setLeader(null)
            withTimeout(5.seconds) { while (group.trackedSiblingCount.get() != 0) delay(10) }
        }

    @Test
    fun `a reference the mirror never released makes trackedSiblings differ from liveSiblings`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B")
            val group = groupOf(a, b, sources = sources)
            group.setLeader(a)
            withTimeout(5.seconds) { while (group.trackedSiblingCount.get() != 1) delay(10) }
            group.trackedSiblingCount.incrementAndGet()
            val stat = group.mirrorStat()
            assertEquals(2, stat.trackedSiblings)
            assertEquals(1, stat.liveSiblings)
        }

    private fun readPanel(reg: MetricRegistry) = reg.snapshotJson()["groupMirror.panelUpdates"]!!.jsonObject

    @Test
    fun `a panel update is attributed to the sibling that emitted it`() {
        val reg = MetricRegistry()
        val gauges = GroupMirrorGauges(reg)
        val cleanups = mutableListOf<() -> Unit>()
        try {
            gauges.attachHooks(cleanups)
            GroupMirrorProfiling.onPanelUpdate?.invoke("Bob")
            GroupMirrorProfiling.onPanelUpdate?.invoke("Bob")
            GroupMirrorProfiling.onPanelUpdate?.invoke("Ann")
            val panel = readPanel(reg)
            assertEquals(3, panel["total"]!!.jsonPrimitive.long)
            assertEquals(2, panel["bySibling"]!!.jsonObject["Bob"]!!.jsonPrimitive.long)
            assertEquals(1, panel["bySibling"]!!.jsonObject["Ann"]!!.jsonPrimitive.long)
        } finally {
            cleanups.forEach { it() }
        }
    }

    @Test
    fun `a sibling that did not update is absent from bySibling`() {
        val reg = MetricRegistry()
        val gauges = GroupMirrorGauges(reg)
        val cleanups = mutableListOf<() -> Unit>()
        try {
            gauges.attachHooks(cleanups)
            GroupMirrorProfiling.onPanelUpdate?.invoke("Bob")
            val panel = readPanel(reg)
            assertFalse(panel["bySibling"]!!.jsonObject.containsKey("Carl"))
        } finally {
            cleanups.forEach { it() }
        }
    }

    @Test
    fun `a second read with no new updates reads zero`() {
        val reg = MetricRegistry()
        val gauges = GroupMirrorGauges(reg)
        val cleanups = mutableListOf<() -> Unit>()
        try {
            gauges.attachHooks(cleanups)
            GroupMirrorProfiling.onRecomposed?.invoke()
            GroupMirrorProfiling.onPanelUpdate?.invoke("Bob")
            val snap1 = reg.snapshotJson()
            assertEquals(1, snap1["groupMirror.mirrorRecompositions"]!!.jsonPrimitive.long)
            assertEquals(1, snap1["groupMirror.panelUpdates"]!!.jsonObject["total"]!!.jsonPrimitive.long)
            val snap2 = reg.snapshotJson()
            assertEquals(0, snap2["groupMirror.mirrorRecompositions"]!!.jsonPrimitive.long)
            assertEquals(0, snap2["groupMirror.panelUpdates"]!!.jsonObject["total"]!!.jsonPrimitive.long)
        } finally {
            cleanups.forEach { it() }
        }
    }

    @Test
    fun `recompositions are counted through the hook`() {
        val reg = MetricRegistry()
        val gauges = GroupMirrorGauges(reg)
        val cleanups = mutableListOf<() -> Unit>()
        try {
            gauges.attachHooks(cleanups)
            repeat(4) { GroupMirrorProfiling.onRecomposed?.invoke() }
            assertEquals(4, reg.snapshotJson()["groupMirror.mirrorRecompositions"]!!.jsonPrimitive.long)
        } finally {
            cleanups.forEach { it() }
        }
    }

    @Test
    fun `no hook means no count`() {
        val reg = MetricRegistry()
        GroupMirrorGauges(reg)
        assertNull(GroupMirrorProfiling.onRecomposed)
        assertNull(GroupMirrorProfiling.onPanelUpdate)
        assertEquals(0, reg.snapshotJson()["groupMirror.mirrorRecompositions"]!!.jsonPrimitive.long)
    }

    @Test
    fun `cleanup clears the hooks`() {
        val reg = MetricRegistry()
        val gauges = GroupMirrorGauges(reg)
        val cleanups = mutableListOf<() -> Unit>()
        gauges.attachHooks(cleanups)
        assertNotNull(GroupMirrorProfiling.onRecomposed)
        cleanups.forEach { it() }
        assertNull(GroupMirrorProfiling.onRecomposed)
        assertNull(GroupMirrorProfiling.onPanelUpdate)
    }

    @Test
    fun `names beyond the cap are counted under other`() {
        val reg = MetricRegistry()
        val gauges = GroupMirrorGauges(reg)
        val cleanups = mutableListOf<() -> Unit>()
        try {
            gauges.attachHooks(cleanups)
            repeat(33) { i -> GroupMirrorProfiling.onPanelUpdate?.invoke("Sibling$i") }
            val panel = readPanel(reg)
            val by = panel["bySibling"]!!.jsonObject
            assertTrue(by.size <= 33)
            assertNotNull(by["other"])
        } finally {
            cleanups.forEach { it() }
        }
    }

    @Test
    fun `Main wires the hooks up`() {
        val src = File("src/main/kotlin/warlockfe/warlock3/app/Main.kt").readText()
        assertTrue(src.contains("groupMirror.attachHooks(cleanups)"))
    }
}
