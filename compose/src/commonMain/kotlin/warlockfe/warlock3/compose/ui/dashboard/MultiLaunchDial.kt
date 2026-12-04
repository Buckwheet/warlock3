package warlockfe.warlock3.compose.ui.dashboard

import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.core.sge.StoredConnection

/** The tab group a multi launch opens its tabs in. The desktop tab group implements it. */
interface MultiLaunchTabs {
    /** Ids of the stored connections that have a connected tab in this group. */
    fun alreadyConnected(): Set<String>

    /** Adds a new tab without selecting it, and returns it. */
    fun openTab(): GameState

    /** Makes [tab], a tab of this group, the active one. */
    fun select(tab: GameState)

    /** Removes [tab], a tab of this group that a launch opened and did not connect. The default keeps it. */
    fun discardTab(tab: GameState) {}
}

/**
 * One batch's dial. Every launch opens a new tab, without selecting it, and logs in there through [loginOn].
 * Each call returns once that launch's login has finished. [finish] selects the first tab the batch opened, once.
 * A launch that does not connect closes its tab.
 */
internal class MultiLaunchDial(
    private val tabs: MultiLaunchTabs,
    private val loginOn: suspend (StoredConnection, GameState) -> LaunchOutcome,
) {
    private val kept = mutableListOf<GameState>()

    suspend fun launch(connection: StoredConnection): LaunchOutcome {
        val tab = tabs.openTab()
        kept += tab
        val outcome =
            try {
                loginOn(connection, tab)
            } catch (e: Throwable) {
                // Cancelled or crashed: close the tab, unless the game got onto it.
                if (tab.screen !is GameScreen.ConnectedGameState) discard(tab)
                throw e
            }
        // A launch that did not connect leaves no tab behind. Its reason still goes to the summary.
        if (outcome != LaunchOutcome.Connected) discard(tab)
        return outcome
    }

    private fun discard(tab: GameState) {
        kept -= tab
        tabs.discardTab(tab)
    }

    /** Selects the first tab that is still open, so a failed first launch does not leave a closed tab selected. */
    fun finish() {
        kept.firstOrNull()?.let { tabs.select(it) }
    }
}
