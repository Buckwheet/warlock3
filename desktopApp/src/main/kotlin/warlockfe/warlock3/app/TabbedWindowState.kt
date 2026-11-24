package warlockfe.warlock3.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.ViewModelStoreProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import warlockfe.warlock3.compose.desktop.ui.game.DesktopDockHost
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.model.WindowBounds
import warlockfe.warlock3.core.prefs.repositories.MainWindowBounds

/** One game window's view-model store, held outside the window, which has no host of its own. */
internal class GameWindowViewModelStoreOwner : ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()
}

/** The games of one window as tabs, at most one active; each tab owns its view-model store. */
internal class GameWindowGroup(
    val id: Long,
    initialTab: GameState,
    val bounds: TabWindowBounds = TabWindowBounds { _, _ -> },
) {
    val tabs = mutableStateListOf(initialTab)
    var activeTab by mutableStateOf(initialTab)
        private set
    var closing by mutableStateOf(false)
        private set
    val launchBounds = initialTab.initialBounds
    private val stores = mutableMapOf<GameState, GameWindowViewModelStoreOwner>()
    private val navigationStores = mutableMapOf<GameState, ViewModelStoreProvider>()
    private val dockHosts = mutableMapOf<GameState, DesktopDockHost>()

    fun viewModelStoreOwner(game: GameState): ViewModelStoreOwner = stores.getOrPut(game) { GameWindowViewModelStoreOwner() }

    /** The navigation destination stores of [game], held here so they survive its UI leaving composition. */
    fun navigationProvider(game: GameState): ViewModelStoreProvider =
        navigationStores.getOrPut(game) { ViewModelStoreProvider(viewModelStoreOwner(game)) }

    fun dockHost(game: GameState): DesktopDockHost = dockHosts.getOrPut(game) { DesktopDockHost() }

    val activeDockHost: DesktopDockHost get() = dockHost(activeTab)

    fun clearStore(game: GameState) {
        game.beginClose() // before the clear can let a cancelled login publish a game
        navigationStores.remove(game)?.clearAllKeys()
        stores.remove(game)?.viewModelStore?.clear()
    }

    fun addTab(
        game: GameState,
        select: Boolean = true,
    ) {
        if (closing) return
        if (game !in tabs) tabs.add(game)
        if (select) activeTab = game
    }

    fun selectTab(game: GameState) {
        if (game in tabs && !game.closing) activeTab = game
    }

    /** Selects the neighbour a close of [game] leaves active, before [game] leaves composition. */
    fun selectNeighbourOf(game: GameState) {
        val index = tabs.indexOf(game)
        if (game !== activeTab || index < 0) return
        activeTab =
            tabs.drop(index + 1).firstOrNull { !it.closing }
                ?: tabs.take(index).lastOrNull { !it.closing }
                ?: game
    }

    /** Removes [game]'s tab and clears its store; its neighbour takes over. True when the group is empty. */
    fun closeTab(game: GameState): Boolean {
        val index = tabs.indexOf(game)
        if (index < 0) return tabs.isEmpty()
        tabs.removeAt(index)
        clearStore(game)
        dockHosts.remove(game)
        if (game === activeTab) {
            activeTab =
                tabs.getOrNull(index)?.takeUnless { it.closing }
                    ?: tabs.take(index).lastOrNull { !it.closing }
                    ?: game
        }
        return tabs.isEmpty()
    }

    // Closes the tabs held when closing began; one added while close suspends is refused.
    suspend fun closeTabs(close: suspend (GameState) -> Unit) {
        closing = true
        val toClose = tabs.toList()
        toClose.forEach { clearStore(it) }
        toClose.forEach { close(it) }
        toClose.forEach { it.closeLogins() }
        toClose.forEach { it.awaitConnects() }
        tabs.toList().forEach { closeTab(it) }
    }
}

/** Closes a tab: stop its login, close what it published, and only then remove it, exiting last. */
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
        group.selectNeighbourOf(tab) // before the closing tab takes the active content with it
        group.clearStore(tab) // stop a wizard before deciding what connection it left
        closeConnection(tab) // cancel any login job and close what it published
        tab.closeLogins() // and let a destination's login release the socket it still holds
        tab.awaitConnects() // and let an admitted login finish discarding its client
        group.bounds.forget(tab) // save its last geometry, then stop retaining the closed tab
        finish { if (group.closeTab(tab)) groups.remove(group) }
    }

    suspend fun closeGroup(
        group: GameWindowGroup,
        closeConnection: suspend (GameState) -> Unit,
    ) {
        group.closeTabs(closeConnection)
        finish { groups.remove(group) }
    }

    private fun finish(remove: () -> Unit) {
        val empty =
            synchronized(lock) {
                remove()
                groups.isEmpty().also { if (it) refuseAdmission() }
            }
        if (empty) exitApplication()
    }
}

internal fun newTabGameState(): GameState = GameState().apply { autoConnectAttempted = true }

/** A window's geometry belongs to one tab of one character: two tabs on the same character are distinct. */
internal typealias BoundsOwner = Pair<GameState, String>

internal class TabWindowBounds(
    private val save: suspend (String, MainWindowBounds) -> Unit,
) {
    private val latest = mutableMapOf<BoundsOwner, MainWindowBounds>()
    private val saveLocks = mutableMapOf<String, Mutex>()

    /** Tabs that have already taken the window once; their launch geometry must not be applied again. */
    private val placed = mutableSetOf<GameState>()

    /** The tab and character the geometry on screen belongs to; null while restoring, or on the dashboard. */
    var owner: BoundsOwner? by mutableStateOf<BoundsOwner?>(null)
        private set

    fun observe(geometry: () -> MainWindowBounds): Flow<Pair<BoundsOwner, MainWindowBounds>?> =
        snapshotFlow { owner?.let { it to geometry() } }

    /** The CLI geometry [tab] applies when it first takes the window; later switches keep its live geometry. */
    fun launchBoundsFor(tab: GameState): WindowBounds? = tab.initialBounds.takeUnless { tab in placed || hasGeometry(tab) }

    private fun hasGeometry(tab: GameState): Boolean = latest.keys.any { it.first === tab }

    /** Writes any geometry still pending for [tab], then forgets it so the closed tab is not retained. */
    suspend fun forget(tab: GameState) {
        latest.keys.filter { it.first === tab }.forEach { saveLatest(it) }
        latest.keys.removeAll { it.first === tab }
        placed.remove(tab)
        owner = owner?.takeUnless { it.first === tab }
    }

    /** Writes the outgoing tab's last geometry and returns [tab]'s remembered bounds for [characterId]. */
    suspend fun restore(
        tab: GameState,
        characterId: String?,
        load: suspend (String) -> MainWindowBounds?,
    ): MainWindowBounds? {
        owner?.let { saveLatest(it) }
        owner = null
        // Its launch geometry is applied now, even if no character can name the window yet.
        placed += tab
        val id = characterId ?: return null
        return latest[tab to id] ?: load(id)
    }

    fun resume(
        tab: GameState,
        characterId: String?,
    ) {
        owner = characterId?.let { tab to it }
    }

    fun sample(sampled: Pair<BoundsOwner, MainWindowBounds>?) {
        if (sampled != null && sampled.first == owner) latest[sampled.first] = sampled.second
    }

    suspend fun flush(sampled: Pair<BoundsOwner, MainWindowBounds>?) {
        if (sampled != null && latest[sampled.first] == sampled.second) saveLatest(sampled.first)
    }

    /**
     * Saves [owner]'s newest sample, serialized per character: the repository writes one field at a
     * time, so a save that started earlier must not commit after - and overwrite - a newer one. The
     * sample is re-read under the lock, since a switch can store a newer one while a save waits.
     */
    private suspend fun saveLatest(owner: BoundsOwner) {
        val lock = synchronized(saveLocks) { saveLocks.getOrPut(owner.second) { Mutex() } }
        lock.withLock {
            val bounds = latest[owner] ?: return
            if (bounds.width >= 240 && bounds.height >= 240) save(owner.second, bounds)
        }
    }
}
