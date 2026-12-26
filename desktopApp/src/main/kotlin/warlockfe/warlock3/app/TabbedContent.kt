package warlockfe.warlock3.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import warlockfe.warlock3.compose.desktop.ui.game.DesktopDockHost
import warlockfe.warlock3.compose.desktop.ui.game.DetachedWindowsForTab
import warlockfe.warlock3.compose.desktop.ui.game.LocalDesktopDockHost
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.ui.game.GameViewModel
import warlockfe.warlock3.compose.ui.window.InteractionProfiling
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.TimeSource

/** Draws only the selected tab; its stores, connection and dock host stay with the owning group. */
@Composable
internal fun TabbedContent(
    activeTab: GameState,
    storeOf: (GameState) -> ViewModelStoreOwner,
    dockHostOf: (GameState) -> DesktopDockHost? = { null },
    onTabMount: (GameState) -> Unit = {},
    onTabUnmount: (GameState) -> Unit = {},
    performanceMonitor: PerformanceMonitor? = null,
    frameTimingEnabled: Boolean = false,
    awaitFrameNanos: suspend () -> Long = { withFrameNanos { it } },
    stallClockNanos: () -> Long = System::nanoTime,
    tabCount: Int = 1,
    content: @Composable (GameState) -> Unit,
) {
    // Frame timing belongs to the window, outside the keyed tab: a collector inside the tab would
    // restart on every switch, and not run at all while a closing tab is selected.
    if (performanceMonitor != null) FrameTimingEffect(performanceMonitor, frameTimingEnabled, awaitFrameNanos, stallClockNanos)
    if (activeTab.closing) return // its store is already cleared; composing it would start it again
    // Composition retires a selected tab's destinations, so the group needs the tab it actually released, not the one selected.
    val mount = rememberUpdatedState(onTabMount)
    val unmount = rememberUpdatedState(onTabUnmount)
    // The tab whose content last committed: a switch is timed from the newly selected tab's first
    // composition and reported only once that composition commits.
    val committedTab = remember { AtomicReference<GameState?>(null) }
    key(activeTab) {
        DisposableEffect(activeTab) {
            mount.value(activeTab)
            onDispose { unmount.value(activeTab) }
        }
        val previous = committedTab.get()
        val switchStart = remember { if (previous != null && previous !== activeTab) TimeSource.Monotonic.markNow() else null }
        val reported = remember { AtomicBoolean(false) }
        CompositionLocalProvider(
            LocalViewModelStoreOwner provides storeOf(activeTab),
            LocalDesktopDockHost provides dockHostOf(activeTab),
        ) { content(activeTab) }
        SideEffect {
            val started = switchStart
            if (started != null && reported.compareAndSet(false, true)) {
                InteractionProfiling.record(
                    InteractionProfiling.TAB_SWITCH,
                    started.elapsedNow().inWholeNanoseconds / 1_000_000.0,
                    tabCount,
                )
            }
            committedTab.set(activeTab)
        }
    }
}

/**
 * Draws the panes [activeTab] has torn off [group]'s dock, and nothing once either it or the window starts closing. A close suspends in its
 * teardown; a pane still mounted could be moved after the close has already flushed the layout it belongs to.
 */
@Composable
internal fun GroupDetachedWindows(
    group: GameWindowGroup,
    activeTab: GameState,
    viewModel: GameViewModel?,
    content: @Composable (GameViewModel, DesktopDockHost) -> Unit,
) {
    if (group.closing || activeTab.closing) return
    val dockHost = group.dockHost(activeTab)
    if (viewModel != null && dockHost.hasStateFrom(viewModel)) {
        DetachedWindowsForTab(activeTab, viewModel) { content(viewModel, dockHost) }
    }
}

@Composable
internal fun TrackTabDestinations(group: GameWindowGroup) {
    LaunchedEffect(group) {
        val screens = mutableMapOf<GameState, GameScreen>()
        snapshotFlow { group.tabs.map { it to it.screen } }.collect { tabs ->
            screens.keys.retainAll(tabs.map { it.first }.toSet())
            tabs.filterNot { it.first.closing }.forEach { (tab, screen) ->
                screens.put(tab, screen)?.let { group.reconcileDestinations(tab, it) }
            }
        }
    }
}
