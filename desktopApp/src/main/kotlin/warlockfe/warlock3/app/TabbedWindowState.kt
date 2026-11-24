package warlockfe.warlock3.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import warlockfe.warlock3.compose.desktop.ui.game.DesktopDockHost
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.core.prefs.repositories.MainWindowBounds

/** One game window's view-model store, held outside the window, which has no host of its own. */
internal class GameWindowViewModelStoreOwner : ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()
}

/** The games of one window as tabs, at most one active; each tab owns its view-model store. */
internal class GameWindowGroup(
    val id: Long,
    initialTab: GameState,
) {
    val tabs = mutableStateListOf(initialTab)
    var activeTab by mutableStateOf(initialTab)
        private set
    var closing by mutableStateOf(false)
        private set

    /** Bounds the window opened at: the first tab's launch overrides, fixed for the group's life. */
    val launchBounds = initialTab.initialBounds

    private val stores = mutableMapOf<GameState, GameWindowViewModelStoreOwner>()
    private val dockHosts = mutableMapOf<GameState, DesktopDockHost>()

    /** The store of [game]'s tab, created the first time the tab's content asks for it. */
    fun viewModelStoreOwner(game: GameState): ViewModelStoreOwner = stores.getOrPut(game) { GameWindowViewModelStoreOwner() }

    /** [game]'s dock host, so one tab's detached panes never mix with another's. */
    fun dockHost(game: GameState): DesktopDockHost = dockHosts.getOrPut(game) { DesktopDockHost() }

    /** The host of the tab on screen, for detached windows and drag cancellation. */
    val activeDockHost: DesktopDockHost get() = dockHost(activeTab)

    /** Clears [game]'s store, stopping any login it runs, and keeps the tab. */
    fun clearStore(game: GameState) {
        game.beginClose() // before the clear can let a cancelled login publish a game
        stores.remove(game)?.viewModelStore?.clear()
    }

    /** Adds a tab unless the window is closing, when a tab nobody will tear down must not appear. */
    fun addTab(
        game: GameState,
        select: Boolean = true,
    ) {
        if (closing) return
        if (game !in tabs) tabs.add(game)
        if (select) activeTab = game
    }

    fun selectTab(game: GameState) {
        if (game in tabs) activeTab = game
    }

    /** Removes [game]'s tab and clears its store; its neighbour takes over. True when the group is empty. */
    fun closeTab(game: GameState): Boolean {
        val index = tabs.indexOf(game)
        if (index < 0) return tabs.isEmpty()
        tabs.removeAt(index)
        clearStore(game)
        dockHosts.remove(game)
        if (game === activeTab && tabs.isNotEmpty()) {
            activeTab = tabs[index.coerceAtMost(tabs.lastIndex)]
        }
        return tabs.isEmpty()
    }

    /** Closes every tab and clears each tab's store, as closing the window does. */
    fun closeAll() = tabs.toList().forEach { closeTab(it) }

    // Closes the tabs held when closing began; one added while close suspends is refused. Stores are
    // cleared before any connection closes, then each connection closes, then admitted logins finish.
    suspend fun closeTabs(close: suspend (GameState) -> Unit) {
        closing = true
        val toClose = tabs.toList()
        toClose.forEach { clearStore(it) }
        toClose.forEach { close(it) }
        toClose.forEach { it.awaitConnects() }
        closeAll()
    }
}

/**
 * Closes a tab or window: stop its login, wait for any connection it is already publishing, close
 * that connection, and only then remove it — exiting when nothing is left.
 */
internal class WindowGroupCloser(
    private val groups: MutableList<GameWindowGroup>,
    private val lock: Any,
    private val refuseAdmission: () -> Unit,
    private val exitApplication: () -> Unit,
) {
    suspend fun closeTab(
        tab: GameState,
        closeConnection: suspend (GameState) -> Unit,
    ) {
        val group = groups.firstOrNull { tab in it.tabs } ?: return
        group.clearStore(tab) // stop a wizard before deciding what connection it left
        closeConnection(tab) // cancel any login job and close what it published
        tab.awaitConnects() // and let an admitted login finish discarding its client
        val empty =
            synchronized(lock) {
                if (group.closeTab(tab)) groups.remove(group)
                groups.isEmpty().also { if (it) refuseAdmission() }
            }
        if (empty) exitApplication()
    }

    /** Closing a window closes every tab it holds, background ones too, before its stores go. */
    suspend fun closeGroup(
        group: GameWindowGroup,
        closeConnection: suspend (GameState) -> Unit,
    ) {
        group.closeTabs(closeConnection)
        val empty =
            synchronized(lock) {
                groups.remove(group)
                groups.isEmpty().also { if (it) refuseAdmission() }
            }
        if (empty) exitApplication()
    }
}

/** A tab that opens on the dashboard and never auto-connects, for "New tab" and "New window". */
internal fun newTabGameState(): GameState = GameState().apply { autoConnectAttempted = true }

/** Each character's last geometry; [restore] saves the outgoing one and [resume] starts sampling. */
internal class TabWindowBounds(
    private val save: suspend (String, MainWindowBounds) -> Unit,
) {
    private val latest = mutableMapOf<String, MainWindowBounds>()

    /** The character the geometry on screen belongs to; null while restoring, or on the dashboard. */
    var owner: String? = null
        private set

    /** Writes the outgoing character's last geometry and returns [characterId]'s remembered bounds. */
    suspend fun restore(
        characterId: String?,
        load: suspend (String) -> MainWindowBounds?,
    ): MainWindowBounds? {
        owner?.let { id -> latest[id]?.let { write(id, it) } }
        owner = null
        return characterId?.let { latest[it] ?: load(it) }
    }

    /** Attributes later samples to [characterId], once the geometry on screen has been applied. */
    fun resume(characterId: String?) {
        owner = characterId
    }

    fun sample(sampled: Pair<String, MainWindowBounds>?) {
        if (sampled != null && sampled.first == owner) latest[sampled.first] = sampled.second
    }

    suspend fun flush(sampled: Pair<String, MainWindowBounds>?) {
        if (sampled != null && latest[sampled.first] == sampled.second) write(sampled.first, sampled.second)
    }

    private suspend fun write(
        characterId: String,
        bounds: MainWindowBounds,
    ) {
        if (bounds.width >= 240 && bounds.height >= 240) save(characterId, bounds)
    }
}
