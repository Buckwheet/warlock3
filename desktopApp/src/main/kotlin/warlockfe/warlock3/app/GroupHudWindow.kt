package warlockfe.warlock3.app

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowState
import dev.nucleusframework.application.DecoratedWindow
import org.jetbrains.jewel.ui.component.Text
import warlockfe.warlock3.compose.desktop.theme.WarlockTitleBar
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.ui.game.GroupHudColumn
import warlockfe.warlock3.compose.ui.game.GroupHudMember
import warlockfe.warlock3.compose.ui.game.GroupHudView
import warlockfe.warlock3.compose.ui.game.extractGroupHudMember
import warlockfe.warlock3.compose.ui.window.InteractionProfiling

/**
 * Floating single-window Group HUD for [group]: shows one compact row per connected tab with
 * everything UberBar offers enabled by default and individually toggleable.
 */
@Composable
internal fun GroupHudWindow(
    group: GameWindowGroup,
    appIcon: Painter,
    onCloseRequest: () -> Unit,
) {
    val windowState = remember { WindowState(width = 980.dp, height = 260.dp) }
    val currentOnCloseRequest = rememberUpdatedState(onCloseRequest)
    val controls =
        remember {
            GroupHudWindowControls(
                onMinimizeAction = { windowState.isMinimized = true },
                onCloseAction = { currentOnCloseRequest.value() },
            )
        }

    DecoratedWindow(
        title = "Warlock - Group HUD",
        state = windowState,
        icon = appIcon,
        onCloseRequest = onCloseRequest,
        minimumSize = DpSize(420.dp, 140.dp),
        alwaysOnTop = controls.alwaysOnTop,
    ) {
        WarlockTitleBar {
            Text(
                text = "Group HUD",
                modifier = Modifier.align(Alignment.Start).padding(start = 12.dp),
            )
        }

        GroupHudContent(group, controls)
    }
}

/** The HUD's content inside the window frame, kept separate so tests can mount it. */
@Composable
internal fun GroupHudContent(
    group: GameWindowGroup,
    controls: GroupHudWindowControls,
) {
    var visibleColumns by remember { mutableStateOf(GroupHudColumn.defaultSet) }
    val (members, tabById) = groupHudMembers(group)
    GroupHudView(
        members = members,
        visibleColumns = visibleColumns,
        onToggleColumn = { col ->
            visibleColumns =
                if (col in visibleColumns) {
                    visibleColumns - col
                } else {
                    visibleColumns + col
                }
        },
        onSelectMember = { id ->
            tabById[id]?.let { group.selectTab(it) }
        },
        alwaysOnTop = controls.alwaysOnTop,
        onToggleAlwaysOnTop = controls::toggleAlwaysOnTop,
        onMinimize = controls::minimize,
        onClose = controls::close,
    )
}

/** Extracts the HUD's members and the tab lookup its click handler needs, timing the recomposition. */
@Composable
internal fun groupHudMembers(group: GameWindowGroup): Pair<List<GroupHudMember>, Map<String, GameState>> {
    val activeTab = group.activeTab
    val leaderTab = group.leaderTab
    val connectedTabs = group.tabs.mapNotNull { tab -> group.panelSourceOf(tab)?.let { tab to it } }
    val tabById = mutableMapOf<String, GameState>()

    val members =
        InteractionProfiling.measure("group_hud_recompose", itemCount = connectedTabs.size) {
            connectedTabs.mapIndexed { index, (tab, source) ->
                key(tab) {
                    val id = "tab-${group.tabIdOf(tab)}"
                    tabById[id] = tab
                    val name by source.characterName.collectAsState()
                    val uberBar by remember(source) { source.panelObjects("UberBar") }.collectAsState()
                    val miniVitals by remember(source) { source.panelObjects("minivitals") }.collectAsState()
                    val injuriesPanel by remember(source) { source.panelObjects("injuries") }.collectAsState()
                    val exprPanel by remember(source) { source.panelObjects("expr") }.collectAsState()
                    val nativeRoomId by source.roomId.collectAsState()
                    val indicators by source.indicators.collectAsState()
                    extractGroupHudMember(
                        id = id,
                        name = name?.takeIf { it.isNotBlank() } ?: "Tab ${index + 1}",
                        uberBar = uberBar,
                        miniVitals = miniVitals,
                        injuriesPanel = injuriesPanel,
                        exprPanel = exprPanel,
                        nativeRoomId = nativeRoomId,
                        isLeader = tab === leaderTab,
                        isActive = tab === activeTab,
                        isDead = "dead" in indicators,
                    )
                }
            }
        }
    return members to tabById
}
