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
 * One batch's dial. Launch 1 logs in on [home], the dashboard's own tab, through [loginHere]. Every
 * later launch opens a new tab and logs in there through [loginOn]. Each call returns once that
 * launch's login has finished. [finish] selects [home], once, when the batch is over.
 * A launch that does not connect closes its tab.
 */
internal class MultiLaunchDial(
    private val home: GameState,
    private val tabs: MultiLaunchTabs,
    private val loginHere: suspend (StoredConnection) -> LaunchOutcome,
    private val loginOn: suspend (StoredConnection, GameState) -> LaunchOutcome,
) {
    private var launches = 0

    suspend fun launch(connection: StoredConnection): LaunchOutcome {
        if (launches++ == 0) return loginHere(connection)
        val tab = tabs.openTab()
        val outcome =
            try {
                loginOn(connection, tab)
            } catch (e: Throwable) {
                // Cancelled or crashed: close the tab, unless the game got onto it.
                if (tab.screen !is GameScreen.ConnectedGameState) tabs.discardTab(tab)
                throw e
            }
        // A launch that did not connect leaves no tab behind. Its reason still goes to the summary.
        if (outcome != LaunchOutcome.Connected) tabs.discardTab(tab)
        return outcome
    }

    fun finish() = tabs.select(home)
}
