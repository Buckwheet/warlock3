package warlockfe.warlock3.app

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowState
import dev.nucleusframework.application.DecoratedWindow
import dev.nucleusframework.window.DecoratedWindowScope
import org.jetbrains.jewel.ui.component.Text
import warlockfe.warlock3.compose.desktop.theme.WarlockTitleBar
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.ui.game.GroupHudColumn
import warlockfe.warlock3.compose.ui.game.GroupHudView
import warlockfe.warlock3.compose.ui.game.extractGroupHudMember
import warlockfe.warlock3.compose.ui.window.InteractionProfiling
import warlockfe.warlock3.compose.ui.window.WindowDragGapTracker

/**
 * Floating single-window Group HUD for [group]: shows one compact row per connected tab with
 * everything UberBar offers enabled by default and individually toggleable.
 */
@Composable
internal fun GroupHudWindow(
    group: GameWindowGroup,
    appIcon: Painter,
    onCloseRequest: () -> Unit,
    // Test renderers for the native window chrome, which needs a Tao window: the host supplies the
    // window scope, while the chrome/body wiring below is production's own.
    windowHost: (@Composable (content: @Composable DecoratedWindowScope.() -> Unit) -> Unit)? = null,
    titleBarContent: @Composable DecoratedWindowScope.(Modifier) -> Unit = { dragModifier ->
        WarlockTitleBar(modifier = dragModifier) { Text("Group HUD", modifier = Modifier.align(Alignment.Start).padding(start = 12.dp)) }
    },
    windowState: WindowState = remember { WindowState(width = 980.dp, height = 260.dp) },
    dragGap: WindowDragGapTracker = remember { WindowDragGapTracker() },
    onWindowContentCompose: () -> Unit = {},
    inlineBody: Boolean = false,
) {
    LaunchedEffect(windowState, dragGap) { snapshotFlow { windowState.position }.collect { dragGap.onDragUpdate() } }
    val currentOnCloseRequest = rememberUpdatedState(onCloseRequest)
    val controls =
        remember {
            GroupHudWindowControls(
                onMinimizeAction = { windowState.isMinimized = true },
                onCloseAction = { currentOnCloseRequest.value() },
            )
        }

    val windowContent: @Composable DecoratedWindowScope.() -> Unit = {
        onWindowContentCompose()
        titleBarContent(Modifier.windowDragGap(dragGap))
        if (inlineBody) GroupHudBodyContent(group, controls) else GroupHudBody(group, controls)
    }

    if (windowHost != null) {
        windowHost(windowContent)
    } else {
        DecoratedWindow(
            title = "Warlock - Group HUD",
            state = windowState,
            icon = appIcon,
            onCloseRequest = onCloseRequest,
            minimumSize = DpSize(420.dp, 140.dp),
            alwaysOnTop = controls.alwaysOnTop,
        ) {
            windowContent()
        }
    }
}

/**
 * Collects the per-tab member state and renders [GroupHudView]. Kept as its own composable so
 * vital/panel ticks only recompose this subtree, never the enclosing window chrome or title bar.
 */
@Composable
private fun GroupHudBody(
    group: GameWindowGroup,
    controls: GroupHudWindowControls,
) = GroupHudBodyContent(group, controls)

@Composable
@NonRestartableComposable
private fun GroupHudBodyContent(
    group: GameWindowGroup,
    controls: GroupHudWindowControls,
) {
    val activeTab = group.activeTab
    val leaderTab = group.leaderTab
    val connectedTabs = group.tabs.mapNotNull { tab -> group.panelSourceOf(tab)?.let { tab to it } }
    val tabById = mutableMapOf<String, GameState>()
    var visibleColumns by remember { mutableStateOf(GroupHudColumn.defaultSet) }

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

    GroupHudView(
        members = members,
        visibleColumns = visibleColumns,
        onToggleColumn = { col -> visibleColumns = if (col in visibleColumns) visibleColumns - col else visibleColumns + col },
        onSelectMember = { id -> tabById[id]?.let(group::selectTab) },
        alwaysOnTop = controls.alwaysOnTop,
        onToggleAlwaysOnTop = controls::toggleAlwaysOnTop,
        onMinimize = controls::minimize,
        onClose = controls::close,
    )
}

private fun Modifier.windowDragGap(tracker: WindowDragGapTracker): Modifier =
    pointerInput(tracker) {
        try {
            awaitPointerEventScope {
                while (true) tracker.onPointerEvent(awaitPointerEvent(PointerEventPass.Initial).type)
            }
        } finally {
            tracker.setActive(false)
        }
    }
