package warlockfe.warlock3.compose.desktop.ui.game

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.unit.dp
import com.seanproctor.docking.model.DockableId
import com.seanproctor.docking.state.DockState
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.jewel.ui.component.Text
import warlockfe.warlock3.compose.generated.resources.Res
import warlockfe.warlock3.compose.generated.resources.close
import warlockfe.warlock3.compose.ui.game.GROUP_MIRROR_PREFIX
import warlockfe.warlock3.compose.ui.game.GameViewModel
import warlockfe.warlock3.compose.ui.game.OpenGameWindow
import warlockfe.warlock3.compose.ui.game.detachWindow
import warlockfe.warlock3.compose.ui.game.isDetached
import warlockfe.warlock3.compose.ui.game.openGameWindows
import warlockfe.warlock3.compose.ui.game.redockIntoMainWindow
import warlockfe.warlock3.core.window.WindowType

/** The "Group leader" menu item's wiring, built by the caller where the group is in scope. */
data class LeaderItem(
    val checked: Boolean,
    val onToggle: () -> Unit,
    // The group's sibling mirrors for the Windows list; empty when there is no leader.
    val mirrors: List<MirrorEntry> = emptyList(),
    // Shows or hides one sibling's mirror by its name. Never opens or closes a window.
    val onSetMirrorShown: (String, Boolean) -> Unit = { _, _ -> },
)

/** One sibling's UberBar mirror in the Windows list: [name] is its character name (or `Tab <n>`), [shown] its current choice. */
data class MirrorEntry(
    val name: String,
    val shown: Boolean,
)

/** Whether [window] has its own settings to edit: mirror windows are siblings' copies, so they offer none. */
fun showsWindowSettings(window: OpenGameWindow): Boolean = !window.name.startsWith(GROUP_MIRROR_PREFIX)

/** Whether the menu offers the "Group leader" item: the main window only, and not in a title bar. */
fun showsGroupLeaderItem(
    window: OpenGameWindow,
    inTitleBar: Boolean,
): Boolean = window.isMain && !inTitleBar

/** The "Group leader" item's text: a check mark leads it while the tab is the leader, so the state shows even where the item's selected highlight does not. */
internal fun groupLeaderLabel(checked: Boolean): String = if (checked) "\u2713 Group leader" else "Group leader"

/**
 * The dock-header buttons for a game window: the "..." menu (settings, clear, maximize) and a close
 * button. The docking library draws no affordances of its own, so these are the only ones a window
 * gets.
 *
 * [inTitleBar] when drawn in a detached window's title bar instead of the header
 * ([DetachedGameWindows]): the bar has its own dock, maximize and close buttons, so the menu's
 * "Reattach window" and "Maximize" and the close button would only repeat them there.
 * [mirrors] the group mirrors open beside the window, so a reattach lands by them.
 */
@Suppress("ktlint:compose:vm-forwarding-check")
@Composable
internal fun DesktopDockWindowActions(
    state: DockState,
    viewModel: GameViewModel,
    window: OpenGameWindow,
    mirrors: List<OpenGameWindow>,
    inTitleBar: Boolean = false,
    leaderItem: LeaderItem? = null,
) {
    val scope = rememberCoroutineScope()
    val id = DockableId(window.name)
    Row(verticalAlignment = Alignment.CenterVertically) {
        WindowMenuButton(
            tint = gameChrome.textMuted,
            horizontalAlignment = Alignment.End,
        ) { dismiss ->
            if (showsGroupLeaderItem(window, inTitleBar) && leaderItem != null) {
                selectableItem(
                    selected = leaderItem.checked,
                    onClick = {
                        dismiss()
                        leaderItem.onToggle()
                    },
                ) {
                    Text(groupLeaderLabel(leaderItem.checked))
                }
            }
            if (showsWindowSettings(window)) {
                selectableItem(
                    selected = false,
                    onClick = {
                        dismiss()
                        viewModel.requestEditWindowSettings(window.name)
                    },
                ) {
                    Text("Window settings ...")
                }
            }
            // A panel is a fixed layout of widgets with no text stream behind it, so there is
            // nothing for "Clear window" to clear.
            if (window.uiState.windowInfo.value
                    ?.windowType == WindowType.STREAM
            ) {
                selectableItem(
                    selected = false,
                    onClick = {
                        dismiss()
                        viewModel.clearStream(window.name)
                    },
                ) {
                    Text("Clear window")
                }
            }
            // Maximizing fills the dock area with this pane, which in a detached window it already
            // fills: there the title bar's own maximize button grows the window instead.
            if (!inTitleBar) {
                selectableItem(
                    selected = false,
                    onClick = {
                        dismiss()
                        state.toggleMaximize(id)
                    },
                ) {
                    Text(if (state.isMaximized(id)) "Restore" else "Maximize")
                }
            }
            // The menu route to what dragging a window clear of the dock already does. Offered for
            // any window the dock will float, which is every one but main.
            if (state.canFloat(id) && !inTitleBar) {
                val detached = isDetached(state, window.name)
                selectableItem(
                    selected = false,
                    onClick = {
                        dismiss()
                        if (detached) {
                            redockIntoMainWindow(
                                state = state,
                                window = window,
                                openWindows =
                                    openGameWindows(
                                        viewModel.mainWindowUiState.value,
                                        viewModel.windowUiStates.value,
                                        mirrors,
                                    ),
                            )
                        } else {
                            detachWindow(state, window.name)
                        }
                    },
                ) {
                    Text(if (detached) "Reattach window" else "Detach window")
                }
            }
        }
        if (state.registry[id]?.options?.closable == true && !inTitleBar) {
            Image(
                modifier =
                    Modifier
                        .size(18.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .clickable {
                            // Defer pane close to the next frame so removing the node from
                            // DockArea.RenderSplit cannot detach a sibling LazyColumn node
                            // mid-measure inside TaoComposeSceneHostWindows.drawFrame().
                            scope.launch {
                                withFrameNanos { }
                                state.close(id)
                            }
                        }
                        .padding(2.dp),
                painter = painterResource(Res.drawable.close),
                colorFilter = ColorFilter.tint(gameChrome.textMuted),
                contentDescription = "Close window",
            )
        }
    }
}
