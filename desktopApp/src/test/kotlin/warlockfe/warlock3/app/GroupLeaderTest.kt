package warlockfe.warlock3.app

import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.ui.game.GROUP_MIRROR_PREFIX
import warlockfe.warlock3.compose.ui.game.OpenGameWindow
import warlockfe.warlock3.compose.ui.game.PanelSource
import warlockfe.warlock3.compose.ui.window.ComposePanelState
import warlockfe.warlock3.compose.ui.window.PanelWindowData
import warlockfe.warlock3.compose.ui.window.WindowUiState
import warlockfe.warlock3.core.client.PanelObject
import warlockfe.warlock3.core.client.WarlockAction
import warlockfe.warlock3.core.client.WarlockMenuData
import warlockfe.warlock3.core.text.StyleDefinition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private val OpenGameWindow.data get() = uiState.data

/** A panel source the test drives: its character name and each panel's objects are flows it holds. */
internal class FakePanelSource(
    name: String? = "Sibling",
) : PanelSource {
    override val characterName = MutableStateFlow<String?>(name)
    private val panels = mutableMapOf<String, MutableStateFlow<List<PanelObject>>>()

    fun panel(id: String): MutableStateFlow<List<PanelObject>> = panels.getOrPut(id) { MutableStateFlow(emptyList()) }

    override fun panelObjects(id: String): StateFlow<List<PanelObject>> = panel(id)

    val windows = MutableStateFlow<List<WindowUiState>>(emptyList())
    override val windowUiStates: StateFlow<List<WindowUiState>> get() = windows

    override val menuData: StateFlow<WarlockMenuData?> = MutableStateFlow(null)

    override fun onWindowAction(action: WarlockAction): Int? = null
}

/** A group whose tabs' sources come only from [sources]: a tab with no entry offers none. */
internal fun groupOf(
    vararg tabs: GameState,
    sources: MutableMap<GameState, FakePanelSource>,
): GameWindowGroup =
    GameWindowGroup(1, tabs.first(), panelSourceOf = { sources[it] }, defaultMirrorShown = { true }).apply {
        tabs.drop(1).forEach { addTab(it, select = false) }
    }

class GroupLeaderTest {
    @Test
    fun `no tab is leader until one is chosen`() {
        val a = GameState()
        val b = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        val group = groupOf(a, b, sources = sources)
        assertNull(group.leaderTab)
        assertNull(group.storedLeader)
    }

    @Test
    fun `a live member chosen as leader is the leader`() {
        val a = GameState()
        val b = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        val group = groupOf(a, b, sources = sources)
        group.setLeader(a)
        assertSame(a, group.leaderTab)
    }

    @Test
    fun `a tab outside the group is ignored as leader`() {
        val a = GameState()
        val b = GameState()
        val outsider = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        val group = groupOf(a, b, sources = sources)
        group.setLeader(a)
        group.setLeader(outsider)
        assertSame(a, group.leaderTab)
        assertSame(a, group.storedLeader)
    }

    @Test
    fun `setLeader ignores a closing tab and keeps the live leader`() {
        val a = GameState()
        val b = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        val group = groupOf(a, b, sources = sources)
        group.setLeader(a)
        b.beginClose()
        group.setLeader(b)
        assertSame(a, group.leaderTab)
        assertSame(a, group.storedLeader)
    }

    @Test
    fun `a leader that closes or loses its source is no longer the leader`() {
        // (i) Closing the leader makes it not leader, but storedLeader still names it.
        val a = GameState()
        val b = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        val group = groupOf(a, b, sources = sources)
        group.setLeader(a)
        a.beginClose()
        assertNull(group.leaderTab)
        // (ii) Removing the source also hides it from leaderTab.
        val group2 = groupOf(a, b, sources = sources)
        sources.remove(a)
        group2.setLeader(a)
        assertNull(group2.leaderTab)
    }

    @Test
    fun `closing the leader tab releases the stored leader`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B")
            val group = groupOf(a, b, sources = sources)
            group.setLeader(a)
            group.closeTab(a)
            assertNull(group.storedLeader)
            assertNull(group.leaderTab)
        }

    @Test
    fun `closing a sibling keeps the leader`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B")
            val group = groupOf(a, b, sources = sources)
            group.setLeader(a)
            group.closeTab(b)
            assertSame(a, group.storedLeader)
        }

    @Test
    fun `closeTabs releases the stored leader before the first close runs`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B")
            val group = groupOf(a, b, sources = sources)
            group.setLeader(a)
            var closes = 0
            group.closeTabs { tab ->
                assertNull(group.storedLeader)
                closes++
            }
            assertEquals(2, closes)
            assertNull(group.storedLeader)
        }

    @Test
    fun `no leader projects nothing`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val c = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B")
            sources[c] = FakePanelSource("C")
            val group = groupOf(a, b, c, sources = sources)
            assertEquals(emptyList(), group.siblingPanels())
        }

    @Test
    fun `the leader is excluded and siblings project in tab order`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val c = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            val sourceB = FakePanelSource("B")
            sources[b] = sourceB
            sources[c] = FakePanelSource("C")
            val group = groupOf(a, b, c, sources = sources)
            group.setLeader(b)
            assertEquals(listOf(a, c), group.siblingPanels().map { it.tab })
        }

    @Test
    fun `the projection reads the ids it is given, not a fixed list`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[b] = FakePanelSource("B")
            val group = groupOf(a, b, sources = sources)
            group.setLeader(a)
            assertEquals(
                setOf("custom"),
                group
                    .siblingPanels(listOf("custom"))
                    .first()
                    .panels.keys,
            )
        }

    @Test
    fun `the projection hands out the sibling's live flows`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            val sourceB = FakePanelSource("B")
            sourceB.panel("UberBar")
            sources[b] = sourceB
            val group = groupOf(a, b, sources = sources)
            group.setLeader(a)
            val p = group.siblingPanels().single { it.tab === b }
            assertSame(sourceB.characterName, p.characterName)
            assertSame(sourceB.panel("UberBar"), p.panels.getValue("UberBar"))
        }

    @Test
    fun `a closing sibling is not projected`() =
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
            b.beginClose()
            assertEquals(listOf(c), group.siblingPanels().map { it.tab })
        }

    @Test
    fun `a sibling with no panel source is not projected`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val c = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A")
            sources[c] = FakePanelSource("C")
            // no entry for b
            val group = groupOf(a, b, c, sources = sources)
            group.setLeader(a)
            assertEquals(listOf(c), group.siblingPanels().map { it.tab })
        }

    @Test
    fun `a sibling whose source disappears after the build is not projected`() =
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
            sources.remove(b)
            assertEquals(listOf(c), group.siblingPanels().map { it.tab })
        }

    @Test
    fun `closing a sibling through closeTab removes it from the projection`() {
        val a = GameState()
        val b = GameState()
        val c = GameState()
        val sources = mutableMapOf<GameState, FakePanelSource>()
        sources[a] = FakePanelSource("A")
        sources[b] = FakePanelSource("B")
        sources[c] = FakePanelSource("C")
        val group = groupOf(a, b, c, sources = sources)
        group.setLeader(a)
        group.closeTab(b)
        assertEquals(listOf(c), group.siblingPanels().map { it.tab })
    }

    @Test
    fun `the default group panel is UberBar and not minivitals`() {
        assertTrue("UberBar" in GROUP_PANEL_IDS)
        assertFalse("minivitals" in GROUP_PANEL_IDS)
    }

    @Test
    fun `a live sibling with an UberBar panel is mirrored under a mirror name`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] =
                FakePanelSource("A").apply {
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
            sources[b] =
                FakePanelSource("B").apply {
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
            val group = groupOf(a, b, sources = sources)
            group.setLeader(a)
            val mirrors = group.siblingUberBars()
            assertEquals(1, mirrors.size)
            val m = mirrors.single()
            assertTrue(m.name.startsWith(GROUP_MIRROR_PREFIX))
            assertFalse(m.name == "UberBar")
            assertTrue(m.data is PanelWindowData)
        }

    @Test
    fun `mirror names use the tab's position in the group`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val c = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] =
                FakePanelSource("A").apply {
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
            sources[b] =
                FakePanelSource("B").apply {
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
            sources[c] =
                FakePanelSource("C").apply {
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
            val group = groupOf(a, b, c, sources = sources)
            group.setLeader(a)
            val mirrors = group.siblingUberBars()
            assertEquals(2, mirrors.size)
            assertEquals(GROUP_MIRROR_PREFIX + 1, mirrors[0].name)
            assertEquals(GROUP_MIRROR_PREFIX + 2, mirrors[1].name)
        }

    @Test
    fun `a sibling with no UberBar window gets no mirror`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] =
                FakePanelSource("A").apply {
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
            sources[b] = FakePanelSource("B")
            val group = groupOf(a, b, sources = sources)
            group.setLeader(a)
            assertTrue(group.siblingUberBars().isEmpty())
        }

    @Test
    fun `the leader's own UberBar is not mirrored`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] =
                FakePanelSource("A").apply {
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
            sources[b] = FakePanelSource("B")
            val group = groupOf(a, b, sources = sources)
            group.setLeader(a)
            assertTrue(group.siblingUberBars().isEmpty())
        }

    @Test
    fun `a non-panel window named UberBar is not mirrored`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] =
                FakePanelSource("A").apply {
                    windows.value =
                        listOf(
                            WindowUiState("UberBar", mutableStateOf(null), StyleDefinition(), data = null),
                        )
                }
            sources[b] =
                FakePanelSource("B").apply {
                    windows.value =
                        listOf(
                            WindowUiState("UberBar", mutableStateOf(null), StyleDefinition(), data = null),
                        )
                }
            val group = groupOf(a, b, sources = sources)
            group.setLeader(a)
            assertTrue(group.siblingUberBars().isEmpty())
        }

    @Test
    fun `mirrors come out in tab order`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val c = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] =
                FakePanelSource("A").apply {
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
            sources[b] =
                FakePanelSource("B").apply {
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
            sources[c] =
                FakePanelSource("C").apply {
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
            val group = groupOf(a, b, c, sources = sources)
            group.setLeader(a)
            val mirrors = group.siblingUberBars()
            assertEquals(2, mirrors.size)
            assertEquals(GROUP_MIRROR_PREFIX + 1, mirrors[0].name)
            assertEquals(GROUP_MIRROR_PREFIX + 2, mirrors[1].name)
        }

    @Test
    fun `no leader, no mirrors`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] =
                FakePanelSource("A").apply {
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
            sources[b] =
                FakePanelSource("B").apply {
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
            val group = groupOf(a, b, sources = sources)
            // no setLeader
            assertTrue(group.siblingUberBars().isEmpty())
        }

    @Test
    fun `a closing sibling is not mirrored`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val c = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] =
                FakePanelSource("A").apply {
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
            sources[b] =
                FakePanelSource("B").apply {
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
            sources[c] =
                FakePanelSource("C").apply {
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
            val group = groupOf(a, b, c, sources = sources)
            group.setLeader(a)
            b.beginClose()
            val mirrors = group.siblingUberBars()
            assertEquals(1, mirrors.size)
            assertEquals(GROUP_MIRROR_PREFIX + 2, mirrors[0].name)
        }

    private fun panelWindow(name: String) =
        WindowUiState(
            name,
            mutableStateOf(null),
            StyleDefinition(),
            data = PanelWindowData(ComposePanelState(name)),
        )

    @Test
    fun `the mirrors are published only to the leader's dock host`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val c = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A").apply { windows.value = listOf(panelWindow("UberBar")) }
            sources[b] = FakePanelSource("B").apply { windows.value = listOf(panelWindow("UberBar")) }
            sources[c] = FakePanelSource("C").apply { windows.value = listOf(panelWindow("UberBar")) }
            val group = groupOf(a, b, c, sources = sources)
            group.setLeader(a)
            assertNotNull(group.dockHost(a).mirrors, "the leader's host carries the mirrors")
            assertNull(group.dockHost(b).mirrors, "a non-leader host must not carry the mirrors")
            assertNull(group.dockHost(c).mirrors, "a non-leader host must not carry the mirrors")
            group.setLeader(b)
            assertNull(group.dockHost(a).mirrors, "the old leader's host must be cleared")
            assertNotNull(group.dockHost(b).mirrors, "the new leader's host carries the mirrors")
            assertNull(group.dockHost(c).mirrors, "a non-leader host must not carry the mirrors")
            group.setLeader(null)
            assertNull(group.dockHost(a).mirrors)
            assertNull(group.dockHost(b).mirrors)
            assertNull(group.dockHost(c).mirrors)
        }

    @Test
    fun `a sibling's other panel windows are not mirrored`() =
        runBlocking {
            val a = GameState()
            val b = GameState()
            val c = GameState()
            val sources = mutableMapOf<GameState, FakePanelSource>()
            sources[a] = FakePanelSource("A").apply { windows.value = listOf(panelWindow("UberBar")) }
            sources[b] =
                FakePanelSource("B").apply {
                    windows.value = listOf(panelWindow("Buffs"), panelWindow("UberBar"))
                }
            sources[c] = FakePanelSource("C").apply { windows.value = listOf(panelWindow("Buffs")) }
            val group = groupOf(a, b, c, sources = sources)
            group.setLeader(a)
            val mirrors = group.siblingUberBars()
            assertEquals(1, mirrors.size, "only the sibling with an UberBar window is mirrored")
            assertEquals(GROUP_MIRROR_PREFIX + 1, mirrors[0].name, "the mirror belongs to the UberBar sibling")
            val data = mirrors[0].uiState.data
            assertTrue(data is PanelWindowData)
            assertEquals("UberBar", (data as PanelWindowData).panelData.id, "the mirror carries the UberBar, not the Buffs window")
        }
}
