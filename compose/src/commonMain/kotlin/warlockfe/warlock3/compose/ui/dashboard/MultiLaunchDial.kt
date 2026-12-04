package warlockfe.warlock3.compose.ui.dashboard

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
}

/**
 * One batch's dial. Every launch opens a new tab, without selecting it, and logs in there through [loginOn].
 * Each call returns once that launch's login has finished. [finish] selects the first tab the batch opened, once.
 */
internal class MultiLaunchDial(
    private val tabs: MultiLaunchTabs,
    private val loginOn: suspend (StoredConnection, GameState) -> LaunchOutcome,
) {
    private var firstTab: GameState? = null

    suspend fun launch(connection: StoredConnection): LaunchOutcome {
        val tab = tabs.openTab()
        if (firstTab == null) firstTab = tab
        return loginOn(connection, tab)
    }

    fun finish() {
        firstTab?.let { tabs.select(it) }
    }
}
