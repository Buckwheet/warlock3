package warlockfe.warlock3.app

import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.ui.game.GROUP_MIRROR_PREFIX
import warlockfe.warlock3.compose.ui.window.ComposePanelState
import warlockfe.warlock3.compose.ui.window.PanelWindowData
import warlockfe.warlock3.compose.ui.window.WindowUiState
import warlockfe.warlock3.core.text.StyleDefinition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private fun FakePanelSource.withUberBar(): FakePanelSource =
    apply {
        windows.value =
            listOf(
                WindowUiState(
                    "UberBar",
                    mutableStateOf(null),
                    StyleDefinition(),
                    data = PanelWindowData(ComposePanelState("UberBar")),
                ),
            )
    }

private suspend fun awaitTrue(cond: () -> Boolean) {
    repeat(500) {
        if (cond()) return
        delay(10)
    }
    throw AssertionError("condition not met")
}

class MirrorShownTest {
    @Test
    fun `a sibling is mirrored when the default rule is on`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B").withUberBar()
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                }
            group.setLeader(a)
            val bars = group.siblingUberBars()
            assertEquals(1, bars.size)
            assertEquals(GROUP_MIRROR_PREFIX + 1, bars.single().name)
        }

    @Test
    fun `a sibling is not mirrored when the default rule is off`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B").withUberBar()
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { false }).apply {
                    addTab(b, select = false)
                }
            group.setLeader(a)
            assertTrue(group.siblingUberBars().isEmpty())
        }

    @Test
    fun `hiding a sibling removes its mirror from siblingUberBars`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B").withUberBar()
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                }
            group.setLeader(a)
            assertEquals(1, group.siblingUberBars().size)
            group.setMirrorShown("B", false)
            assertTrue(group.siblingUberBars().isEmpty())
        }

    @Test
    fun `showing a hidden sibling again restores its mirror`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B").withUberBar()
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                }
            group.setLeader(a)
            group.setMirrorShown("B", false)
            assertTrue(group.siblingUberBars().isEmpty())
            group.setMirrorShown("B", true)
            assertEquals(1, group.siblingUberBars().size)
        }

    @Test
    fun `an explicit show overrides a default-off rule`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B").withUberBar()
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { false }).apply {
                    addTab(b, select = false)
                }
            group.setLeader(a)
            assertTrue(group.siblingUberBars().isEmpty())
            group.setMirrorShown("B", true)
            assertEquals(1, group.siblingUberBars().size)
        }

    @Test
    fun `hiding one sibling leaves another on the default`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val c = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B").withUberBar()
            sources[c] = FakePanelSource("C").withUberBar()
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                    addTab(c, select = false)
                }
            group.setLeader(a)
            group.setMirrorShown("B", false)
            val bars = group.siblingUberBars()
            assertEquals(1, bars.size)
            assertEquals(GROUP_MIRROR_PREFIX + 2, bars.single().name)
        }

    @Test
    fun `the hide is keyed by character name, so a reorder keeps it hidden`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val c = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B").withUberBar()
            sources[c] = FakePanelSource("C").withUberBar()
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                    addTab(c, select = false)
                }
            group.setLeader(a)
            group.setMirrorShown("B", false)
            group.tabs.reverse()
            val bars = group.siblingUberBars()
            assertEquals(1, bars.size)
            // C keeps the id it was given when it joined, not its position after the reversal
            assertEquals(GROUP_MIRROR_PREFIX + 2, bars.single().name)
            group.setMirrorShown("B", true)
            assertEquals(2, group.siblingUberBars().size)
        }

    @Test
    fun `closing a middle tab keeps a later sibling's mirror name`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val c = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B").withUberBar()
            sources[c] = FakePanelSource("C").withUberBar()
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                    addTab(c, select = false)
                }
            group.setLeader(a)
            assertEquals(listOf(GROUP_MIRROR_PREFIX + 1, GROUP_MIRROR_PREFIX + 2), group.siblingUberBars().map { it.name })
            group.closeTab(b)
            assertEquals(listOf(GROUP_MIRROR_PREFIX + 2), group.siblingUberBars().map { it.name })
            assertFalse(group.siblingUberBars().any { it.name == GROUP_MIRROR_PREFIX + 1 })
        }

    @Test
    fun `a tab added after a close takes a new mirror name, not the closed tab's`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val c = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B").withUberBar()
            sources[c] = FakePanelSource("C").withUberBar()
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                    addTab(c, select = false)
                }
            group.setLeader(a)
            group.closeTab(b)
            val d = GameState()
            sources[d] = FakePanelSource("D").withUberBar()
            group.addTab(d, select = false)
            assertEquals(listOf(GROUP_MIRROR_PREFIX + 2, GROUP_MIRROR_PREFIX + 3), group.siblingUberBars().map { it.name })
            assertFalse(group.siblingUberBars().any { it.name == GROUP_MIRROR_PREFIX + 1 })
        }

    @Test
    fun `a blank name keeps its Tab n after a middle tab closes`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val c = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("")
            sources[c] = FakePanelSource("")
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                    addTab(c, select = false)
                }
            group.setLeader(a)
            assertEquals(listOf("Tab 2", "Tab 3"), group.mirrorEntries().map { it.name })
            group.closeTab(b)
            assertEquals(listOf("Tab 3"), group.mirrorEntries().map { it.name })
            assertFalse(group.mirrorEntries().any { it.name == "Tab 2" })
        }

    @Test
    fun `a blank character name is keyed as Tab n`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("").withUberBar()
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                }
            group.setLeader(a)
            assertEquals(1, group.siblingUberBars().size)
            group.setMirrorShown("Tab 2", false)
            assertTrue(group.siblingUberBars().isEmpty())
        }

    @Test
    fun `a null character name is keyed as Tab n`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource(null).withUberBar()
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                }
            group.setLeader(a)
            assertEquals(1, group.siblingUberBars().size)
            group.setMirrorShown("Tab 2", false)
            assertTrue(group.siblingUberBars().isEmpty())
        }

    @Test
    fun `no leader means no mirror even when the default rule is on`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B").withUberBar()
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                }
            assertTrue(group.siblingUberBars().isEmpty())
        }

    @Test
    fun `setMirrorShown does not consult the default rule for the sibling it sets`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B").withUberBar()
            var calls = 0
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = {
                    calls++
                    false
                }).apply {
                    addTab(b, select = false)
                }
            group.setLeader(a)
            calls = 0
            group.setMirrorShown("B", true)
            assertEquals(0, calls)
        }

    @Test
    fun `the default rule is off with no explicit default`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B").withUberBar()
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }).apply {
                    addTab(b, select = false)
                }
            group.setLeader(a)
            assertTrue(group.siblingUberBars().isEmpty())
        }

    @Test
    fun `setMirrorShown republishes the mirrors`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B").withUberBar()
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                }
            group.setLeader(a)
            withTimeout(5.seconds) { group.mirrors.first { it.size == 1 } }
            group.setMirrorShown("B", false)
            withTimeout(5.seconds) { group.mirrors.first { it.isEmpty() } }
            Unit
        }

    @Test
    fun `a shown sibling is tracked by the mirror flow`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B").withUberBar()
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                }
            group.setLeader(a)
            group.clearMirrorsCollector()
            val job = launch(Dispatchers.Default) { group.mirrorsFlow().collect { } }
            awaitTrue { group.trackedSiblingCount.get() == 1 }
            job.cancel()
        }

    @Test
    fun `a hidden sibling is not tracked by the mirror flow`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B").withUberBar()
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                }
            group.setLeader(a)
            group.setMirrorShown("B", false)
            val job = launch(Dispatchers.Default) { group.mirrorsFlow().collect { } }
            delay(200)
            assertEquals(0, group.trackedSiblingCount.get())
            job.cancel()
        }

    @Test
    fun `hiding a sibling drops it from the live mirrors`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B").withUberBar()
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                }
            group.setLeader(a)
            withTimeout(5.seconds) { group.mirrors.first { it.size == 1 } }
            group.setMirrorShown("B", false)
            awaitTrue { group.mirrors.value.isEmpty() }
            awaitTrue { group.trackedSiblingCount.get() == 0 }
        }

    @Test
    fun `a hidden sibling's re-emitted window does not bring its mirror back`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            val sourceB = FakePanelSource("B").withUberBar()
            sources[b] = sourceB
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                }
            group.setLeader(a)
            withTimeout(5.seconds) { group.mirrors.first { it.size == 1 } }
            group.setMirrorShown("B", false)
            awaitTrue { group.mirrors.value.isEmpty() }
            sourceB.windows.value =
                listOf(
                    WindowUiState(
                        "UberBar",
                        mutableStateOf(null),
                        StyleDefinition(),
                        data = PanelWindowData(ComposePanelState("UberBar")),
                    ),
                )
            delay(200)
            assertTrue(group.mirrors.value.isEmpty())
        }

    @Test
    fun `showing a sibling again tracks it and restores its mirror`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B").withUberBar()
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                }
            group.setLeader(a)
            withTimeout(5.seconds) { group.mirrors.first { it.size == 1 } }
            group.setMirrorShown("B", false)
            awaitTrue { group.mirrors.value.isEmpty() }
            group.setMirrorShown("B", true)
            withTimeout(5.seconds) { group.mirrors.first { it.size == 1 } }
            awaitTrue { group.trackedSiblingCount.get() == 1 }
        }

    @Test
    fun `each sibling gets an entry named by its character name, in tab order`() {
        val a = GameState()
        val b = GameState()
        val c = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        sources[c] = FakePanelSource("C")
        val group = groupOf(a, b, c, sources = sources)
        group.setLeader(a)
        assertEquals(listOf("B", "C"), group.mirrorEntries().map { it.name })
    }

    @Test
    fun `the leader has no entry`() {
        val a = GameState()
        val b = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        val group = groupOf(a, b, sources = sources)
        group.setLeader(a)
        assertFalse(group.mirrorEntries().any { it.name == "A" })
    }

    @Test
    fun `no leader means no entries`() {
        val a = GameState()
        val b = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        val group = groupOf(a, b, sources = sources)
        assertTrue(group.mirrorEntries().isEmpty())
    }

    @Test
    fun `a sibling without a panel source has no entry`() {
        val a = GameState()
        val b = GameState()
        val c = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[c] = FakePanelSource("C")
        val group = groupOf(a, b, c, sources = sources)
        group.setLeader(a)
        assertEquals(listOf("C"), group.mirrorEntries().map { it.name })
    }

    @Test
    fun `a blank character name is listed as Tab n`() {
        val a = GameState()
        val b = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("")
        val group = groupOf(a, b, sources = sources)
        group.setLeader(a)
        assertEquals("Tab 2", group.mirrorEntries().single().name)
    }

    @Test
    fun `a hidden sibling entry says shown false and a shown one says true`() {
        val a = GameState()
        val b = GameState()
        val c = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        sources[c] = FakePanelSource("C")
        val group = groupOf(a, b, c, sources = sources)
        group.setLeader(a)
        group.setMirrorShown("B", false)
        assertEquals(listOf("B" to false, "C" to true), group.mirrorEntries().map { it.name to it.shown })
    }

    @Test
    fun `the default rule sets the shown flag for a sibling with no choice`() {
        val a = GameState()
        val b = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        val off = GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { false }).apply { addTab(b, select = false) }
        off.setLeader(a)
        assertEquals(false, off.mirrorEntries().single().shown)
        val on = GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply { addTab(b, select = false) }
        on.setLeader(a)
        assertEquals(true, on.mirrorEntries().single().shown)
    }

    @Test
    fun `changing the leader moves the entries`() {
        val a = GameState()
        val b = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        val group = groupOf(a, b, sources = sources)
        group.setLeader(a)
        group.setLeader(b)
        assertEquals(listOf("A"), group.mirrorEntries().map { it.name })
    }

    @Test
    fun `a reorder reverses the entries`() {
        val a = GameState()
        val b = GameState()
        val c = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        sources[c] = FakePanelSource("C")
        val group = groupOf(a, b, c, sources = sources)
        group.setLeader(a)
        group.tabs.reverse()
        assertEquals(listOf("C", "B"), group.mirrorEntries().map { it.name })
    }

    @Test
    fun `a closing sibling has no entry`() {
        val a = GameState()
        val b = GameState()
        val c = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        sources[c] = FakePanelSource("C")
        val group = groupOf(a, b, c, sources = sources)
        group.setLeader(a)
        b.beginClose()
        assertEquals(listOf("C"), group.mirrorEntries().map { it.name })
    }

    @Test
    fun `the leader item marks the leader checked and a sibling not checked`() {
        val a = GameState()
        val b = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        val group = groupOf(a, b, sources = sources)
        group.setLeader(a)
        assertTrue(group.leaderItemFor(a).checked)
        assertFalse(group.leaderItemFor(b).checked)
    }

    @Test
    fun `the leader item lists the group's mirror entries`() {
        val a = GameState()
        val b = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        val group = groupOf(a, b, sources = sources)
        group.setLeader(a)
        assertEquals(group.mirrorEntries(), group.leaderItemFor(a).mirrors)
        val noLeader = groupOf(a, b, sources = sources)
        assertTrue(noLeader.leaderItemFor(a).mirrors.isEmpty())
    }

    @Test
    fun `the leader item's setter hides and shows that sibling's mirror`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B").withUberBar()
            val group = groupOf(a, b, sources = sources)
            group.setLeader(a)
            group.leaderItemFor(a).onSetMirrorShown("B", false)
            assertTrue(group.siblingUberBars().isEmpty())
            group.leaderItemFor(a).onSetMirrorShown("B", true)
            assertEquals(1, group.siblingUberBars().size)
        }

    @Test
    fun `the leader item's toggle moves the leader to the tab and back`() {
        val a = GameState()
        val b = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        val group = groupOf(a, b, sources = sources)
        group.leaderItemFor(b).onToggle()
        assertEquals(b, group.leaderTab)
        group.leaderItemFor(b).onToggle()
        assertNull(group.leaderTab)
    }

    @Test
    fun `a hide made before the name arrives still applies once it does`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            val bSource = FakePanelSource("").withUberBar()
            sources[b] = bSource
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                }
            group.setLeader(a)
            group.setMirrorShown("Tab 2", false)
            bSource.characterName.value = "Bob"
            assertTrue(group.siblingUberBars().isEmpty())
            val entries = group.mirrorEntries()
            assertEquals(listOf("Bob"), entries.map { it.name })
            assertEquals(listOf(false), entries.map { it.shown })
        }

    @Test
    fun `a show made before the name arrives still applies once it does`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            val bSource = FakePanelSource("").withUberBar()
            sources[b] = bSource
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { false }).apply {
                    addTab(b, select = false)
                }
            group.setLeader(a)
            group.setMirrorShown("Tab 2", true)
            assertEquals(1, group.siblingUberBars().size)
            bSource.characterName.value = "Bob"
            assertEquals(1, group.siblingUberBars().size)
        }

    @Test
    fun `a hide on a blank sibling does not hide a named sibling`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val c = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("")
            sources[c] = FakePanelSource("C").withUberBar()
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                    addTab(c, select = false)
                }
            group.setLeader(a)
            group.setMirrorShown("Tab 2", false)
            assertEquals(1, group.siblingUberBars().size)
            assertEquals(GROUP_MIRROR_PREFIX + 2, group.siblingUberBars().single().name)
        }

    @Test
    fun `a hide on a blank sibling does not hide another blank sibling`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val c = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("").withUberBar()
            sources[c] = FakePanelSource("").withUberBar()
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                    addTab(c, select = false)
                }
            group.setLeader(a)
            group.setMirrorShown("Tab 2", false)
            assertEquals(1, group.siblingUberBars().size)
            assertEquals(GROUP_MIRROR_PREFIX + 2, group.siblingUberBars().single().name)
        }

    @Test
    fun `a name's own choice wins over a hide left under its placeholder`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            val bSource = FakePanelSource("").withUberBar()
            sources[b] = bSource
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                }
            group.setLeader(a)
            group.setMirrorShown("Tab 2", false)
            bSource.characterName.value = "Bob"
            group.setMirrorShown("Bob", true)
            assertEquals(1, group.siblingUberBars().size)
            assertEquals(listOf(true), group.mirrorEntries().map { it.shown })
        }

    @Test
    fun `closing a group cancels its mirror scope`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B")
            val group = GameWindowGroup(1, a, panelSourceOf = { sources[it] }).apply { addTab(b, select = false) }
            group.setLeader(a)
            assertTrue(group.mirrorScope.isActive)
            group.closeTabs { }
            assertFalse(group.mirrorScope.isActive)
        }

    @Test
    fun `closing a tab drops the override of the mirror name it showed`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val b2 = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B")
            sources[b2] = FakePanelSource("B")
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply { addTab(b, select = false) }
            group.setLeader(a)
            group.setMirrorShown("B", false)
            group.closeTab(b)
            group.addTab(b2, select = false)
            assertEquals(true, group.mirrorEntries().single { it.name == "B" }.shown)
        }

    @Test
    fun `closing a tab with a blank name drops the "Tab 2" override`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val c = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("")
            sources[c] = FakePanelSource("")
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                    addTab(c, select = false)
                }
            group.setLeader(a)
            group.setMirrorShown("Tab 2", false)
            group.closeTab(b)
            assertTrue(group.mirrorEntries().all { it.shown })
        }

    @Test
    fun `closing one of two same-named tabs keeps the override`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val b2 = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B")
            sources[b2] = FakePanelSource("B")
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                    addTab(b2, select = false)
                }
            group.setLeader(a)
            group.setMirrorShown("B", false)
            group.closeTab(b)
            assertEquals(false, group.mirrorEntries().single { it.name == "B" }.shown)
        }

    @Test
    fun `closing a tab keeps the override of another character`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val c = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("C")
            sources[c] = FakePanelSource("B")
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                    addTab(c, select = false)
                }
            group.setLeader(a)
            group.setMirrorShown("B", false)
            group.closeTab(b)
            assertEquals(false, group.mirrorEntries().single { it.name == "B" }.shown)
        }

    @Test
    fun `closing a tab with no panel source keeps every override`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val c = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[c] = FakePanelSource("B")
            val group =
                GameWindowGroup(1, a, panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
                    addTab(b, select = false)
                    addTab(c, select = false)
                }
            group.setLeader(a)
            group.setMirrorShown("B", false)
            group.closeTab(b)
            assertEquals(false, group.mirrorEntries().single { it.name == "B" }.shown)
        }
}
