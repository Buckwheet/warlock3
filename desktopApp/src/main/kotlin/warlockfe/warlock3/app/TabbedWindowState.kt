package warlockfe.warlock3.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.ViewModelStoreProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import warlockfe.warlock3.compose.clearLeftDestinations
import warlockfe.warlock3.compose.desktop.ui.game.DesktopDockHost
import warlockfe.warlock3.compose.desktop.ui.game.LeaderItem
import warlockfe.warlock3.compose.desktop.ui.game.MirrorEntry
import warlockfe.warlock3.compose.model.CommandBroadcast
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.model.WindowBounds
import warlockfe.warlock3.compose.model.broadcastToConnected
import warlockfe.warlock3.compose.model.broadcastToConnectedExcept
import warlockfe.warlock3.compose.model.findConnectedCharacter
import warlockfe.warlock3.compose.model.sendToConnectedCharacter
import warlockfe.warlock3.compose.storeKeys
import warlockfe.warlock3.compose.ui.dashboard.MultiLaunchTabs
import warlockfe.warlock3.compose.ui.game.GROUP_MIRROR_PREFIX
import warlockfe.warlock3.compose.ui.game.MirrorOrder
import warlockfe.warlock3.compose.ui.game.OpenGameWindow
import warlockfe.warlock3.compose.ui.game.PanelSource
import warlockfe.warlock3.compose.ui.game.RememberedSpot
import warlockfe.warlock3.compose.ui.window.PanelWindowData
import warlockfe.warlock3.compose.ui.window.WindowUiState
import warlockfe.warlock3.core.prefs.repositories.MainWindowBounds
import warlockfe.warlock3.core.util.SharedDispatchers
import warlockfe.warlock3.core.util.runCatchingCancellable
import java.util.concurrent.atomic.AtomicInteger

/** One game window's view-model store, held outside the window, which has no host of its own. */
internal class GameWindowViewModelStoreOwner : ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()
}

/** Reports that its store was released, which for a destination is when that store's view models clear. */
private class StoreClearProbe : ViewModel() {
    val cleared = CompletableDeferred<Unit>()

    override fun onCleared() {
        cleared.complete(Unit)
    }
}

/** The games of one window as tabs, at most one active; each tab owns its view-model store. */
internal class GameWindowGroup(
    val id: Long,
    initialTab: GameState,
    val bounds: TabWindowBounds = TabWindowBounds { _, _ -> },
    internal val panelSourceOf: (GameState) -> PanelSource? = ::defaultPanelSource,
    // The choice for a sibling with no explicit one. False keeps a new tab's UberBar out of the leader.
    internal val defaultMirrorShown: () -> Boolean = { false },
) : MirrorOrder,
    MultiLaunchTabs,
    CommandBroadcast {
    // The arranged order of the sibling mirrors by character name. In memory only, as the show/hide overrides are (issue #22).
    private var arrangedMirrors: List<String> = emptyList()

    override fun recorded(): List<String> = arrangedMirrors

    override fun record(names: List<String>) {
        arrangedMirrors = names
    }

    // The spot each sibling's mirror was last left at, keyed by character name (see mirrorKey). In memory only, as the order is.
    private val mirrorSpots = mutableMapOf<String, RememberedSpot>()

    override fun spotOf(characterName: String): RememberedSpot? = mirrorSpots[characterName]

    override fun recordSpot(
        characterName: String,
        spot: RememberedSpot,
    ) {
        mirrorSpots[characterName] = spot
    }

    val tabs = mutableStateListOf(initialTab)

    // Stable per-tab ids: assigned once when a tab joins, never reused, so a mirror keeps its name while its tab stays.
    private val tabIds = mutableMapOf<GameState, Int>()
    private var nextTabId = 0

    private fun assignTabId(game: GameState) {
        tabIds.getOrPut(game) { nextTabId++ }
    }

    /** The stable id of [game], a tab of this group: the first tab is 0 and each later tab takes the next. */
    internal fun tabIdOf(game: GameState): Int = tabIds.getValue(game)

    /** The name a sibling is keyed under while its character name is blank or unknown: `Tab <n>` (1-based), from its stable id. */
    private fun placeholderNameOf(tab: GameState): String = "Tab ${tabIdOf(tab) + 1}"

    init {
        assignTabId(initialTab)
        initialTab.multiLaunchTabs = this
        initialTab.commandBroadcast = this
    }

    var activeTab by mutableStateOf(initialTab)
        private set
    var closing by mutableStateOf(false)
        private set

    // The live mirrors of every live sibling, published to the leader's dock host. Collected by
    // [mirrorsCollector], which must stop when the group empties (it captures the group).
    internal val mirrors = MutableStateFlow<List<OpenGameWindow>>(emptyList())
    internal val trackedSiblingCount = AtomicInteger(0)

    // Per-sibling show/hide choices keyed by mirror name (see mirrorNameOf). In memory only; reset on restart.
    private val mirrorOverrides = mutableStateMapOf<String, Boolean>()
    private var mirrorsCollector: Job? = null
    internal val mirrorScope = CoroutineScope(SupervisorJob() + SharedDispatchers.compute)

    internal fun clearMirrorsCollector() {
        mirrorsCollector?.cancel()
        mirrorsCollector = null
    }

    val launchBounds = initialTab.initialBounds
    private val stores = mutableMapOf<GameState, GameWindowViewModelStoreOwner>()
    private val navigationStores = mutableMapOf<GameState, ViewModelStoreProvider>()
    private val mountedKeys = mutableMapOf<GameState, MutableSet<Any>>()
    private val mountedTabs = mutableSetOf<GameState>()
    private val dockHosts = mutableMapOf<GameState, DesktopDockHost>()

    fun viewModelStoreOwner(game: GameState): ViewModelStoreOwner = stores.getOrPut(game) { GameWindowViewModelStoreOwner() }

    fun navigationProvider(game: GameState): ViewModelStoreProvider {
        val provider = navigationStores.getOrPut(game) { ViewModelStoreProvider(viewModelStoreOwner(game)) }
        // The whole back stack is mounted while this screen shows: a close awaits every one, even a destination Compose has not left.
        val keys = mountedKeys.getOrPut(game) { mutableSetOf() }
        game.screen.storeKeys().forEach { keys += it }
        return provider
    }

    fun dockHost(game: GameState): DesktopDockHost = dockHosts.getOrPut(game) { DesktopDockHost() }

    val activeDockHost: DesktopDockHost get() = dockHost(activeTab)

    /** Starts closing [game]; the returned signal fires when a mounted destination's store is released. */
    fun clearStore(game: GameState): List<CompletableDeferred<Unit>> {
        game.beginClose() // before the clear can let a cancelled login publish a game
        val provider = navigationStores.remove(game)
        val keys = mountedKeys.remove(game).orEmpty() + game.screen.storeKeys()
        val released = keys.mapNotNull { provider?.trackClear(it) }
        provider?.clearAllKeys()
        stores.remove(game)?.viewModelStore?.clear()
        return released
    }

    private fun ViewModelStoreProvider.trackClear(key: Any): CompletableDeferred<Unit> =
        StoreClearProbe().let { probe ->
            getOrCreate(key).put(probe, probe)
            probe.cleared
        }

    fun reconcileDestinations(
        tab: GameState,
        previous: GameScreen,
    ) {
        // Navigation 3 retires a mounted tab's left destinations as their exits end; clearing one here would arm its store for a
        // premature clear. Only an unmounted tab is reconciled, and its keys stay in the close wait set until it clears.
        if (tab !in mountedTabs) {
            navigationStores[tab]?.clearLeftDestinations(previous, tab.screen)
        }
        // A reconnect replaces the connection on the same tab: release its predecessor's panes first.
        val replaced = (previous as? GameScreen.ConnectedGameState)?.viewModel
        if (replaced != null && replaced !== (tab.screen as? GameScreen.ConnectedGameState)?.viewModel) {
            dockHosts[tab]?.release(replaced)
        }
    }

    /** Composition has taken [tab] on screen, where its own navigation retires the destinations it leaves. */
    fun tabMount(tab: GameState) {
        mountedTabs += tab
    }

    /** Composition has released [tab]; retire what it left now that no transition of its own can. */
    fun tabUnmount(tab: GameState) {
        if (mountedTabs.remove(tab)) retireDestinations(tab)
    }

    /** Retires a tab's left destinations once no exit transition can; their clears still have to finish. */
    private fun retireDestinations(tab: GameState) {
        if (tab in mountedTabs) return
        val provider = navigationStores[tab] ?: return
        val mounted = mountedKeys[tab] ?: return
        val kept = tab.screen.storeKeys().toSet()
        mounted.filterNot { it in kept }.forEach(provider::clearKey)
    }

    fun addTab(
        game: GameState,
        select: Boolean = true,
    ) {
        if (closing) return
        if (game !in tabs) {
            tabs.add(game)
            assignTabId(game)
        }
        game.multiLaunchTabs = this
        game.commandBroadcast = this
        if (select) activeTab = game
    }

    fun selectTab(game: GameState) {
        if (game in tabs && !game.closing) activeTab = game
    }

    /** Moves [tab] to [toIndex] in one snapshot, keeping its identity and stored state. False when refused or a no-op. */
    fun moveTab(
        tab: GameState,
        toIndex: Int,
    ): Boolean =
        Snapshot.withMutableSnapshot {
            if (closing) return@withMutableSnapshot false
            val fromIndex = tabs.indexOf(tab)
            if (fromIndex < 0 || toIndex !in tabs.indices || fromIndex == toIndex) return@withMutableSnapshot false
            tabs.removeAt(fromIndex)
            tabs.add(toIndex, tab)
            true
        }

    // MultiLaunchTabs
    override fun alreadyConnected(): Set<String> =
        tabs.filter { it.screen is GameScreen.ConnectedGameState }.mapNotNull { it.launchedConnectionId }.toSet()

    override fun openTab(): GameState = newTabGameState().also { addTab(it, select = false) }

    override fun select(tab: GameState) = selectTab(tab)

    override fun discardTab(tab: GameState) {
        closeTab(tab)
    }

    // CommandBroadcast
    override suspend fun broadcastCommand(command: String) = broadcastToConnected(tabs.toList(), command)

    override fun hasConnectedCharacter(name: String): Boolean = findConnectedCharacter(tabs.toList(), name) != null

    override suspend fun sendToCharacter(
        name: String,
        command: String,
    ): Boolean = sendToConnectedCharacter(tabs.toList(), name, command)

    override suspend fun broadcastExceptCharacter(
        name: String,
        command: String,
    ): Boolean = broadcastToConnectedExcept(tabs.toList(), name, command)

    // The group's leader, in memory only, as state so a derived read follows it. Read it through [leaderTab], which drops a stale choice.
    private var chosenLeader by mutableStateOf<GameState?>(null)

    /** The raw stored choice; it may name a tab that has since left the group. Tests read it to prove a close released it. */
    internal val storedLeader: GameState? get() = chosenLeader

    /** The leader while it is a live member: in [tabs], not closing, and offering a panel source. */
    val leaderTab: GameState?
        get() = chosenLeader?.takeIf { it in tabs && !it.closing && panelSourceOf(it) != null }

    /** Chooses [game] as leader. A tab not in [tabs], or closing, is ignored; null clears the choice. */
    fun setLeader(game: GameState?) {
        if (game == null) {
            chosenLeader = null
        } else if (game in tabs && !game.closing) {
            chosenLeader = game
        }
        publishMirrors()
    }

    // Counts a sibling only while the mirror collector holds its flow; the leak signal compares this with liveSiblings.
    private fun StateFlow<List<WindowUiState>>.tracked(): Flow<List<WindowUiState>> =
        onStart { trackedSiblingCount.incrementAndGet() }.onCompletion { trackedSiblingCount.decrementAndGet() }

    /** Every live tab but the leader, in tab order. Empty without a valid leader. */
    internal fun siblingPanels(panelIds: List<String> = GROUP_PANEL_IDS): List<SiblingPanels> {
        val leader = leaderTab ?: return emptyList()
        return tabs.filter { it !== leader && !it.closing }.mapNotNull { tab ->
            val source = panelSourceOf(tab) ?: return@mapNotNull null
            SiblingPanels(tab, source.characterName, panelIds.associateWith { source.panelObjects(it) })
        }
    }

    /** The name a sibling's mirror is shown and keyed under: its character name, or `Tab <n>` (1-based) when blank or null. */
    private fun mirrorNameOf(
        tab: GameState,
        source: PanelSource,
    ): String = source.characterName.value?.takeIf { it.isNotBlank() } ?: placeholderNameOf(tab)

    /**
     * The sibling's choice under its name; else the one made under its placeholder before the name arrived; else the default rule.
     * A choice under a real name wins over a stale one under the placeholder.
     */
    private fun mirrorShownOf(
        tab: GameState,
        source: PanelSource,
    ): Boolean = mirrorOverrides[mirrorNameOf(tab, source)] ?: mirrorOverrides[placeholderNameOf(tab)] ?: defaultMirrorShown()

    /** Drops the show/hide choice of the mirror name [game] shows, unless a remaining tab still carries that name. Computed before [game] leaves [tabs]: a blank name is index-based. */
    private fun dropOverrideOf(game: GameState) {
        val source = panelSourceOf(game) ?: return
        val name = mirrorNameOf(game, source)
        val shared = tabs.any { it !== game && panelSourceOf(it)?.let { s -> mirrorNameOf(it, s) == name } == true }
        if (!shared) mirrorOverrides.remove(name)
    }

    /** One entry per live sibling with a panel source, in tab order. Empty without a leader. Lists a sibling whether or not its UberBar is open. */
    internal fun mirrorEntries(): List<MirrorEntry> {
        val leader = leaderTab ?: return emptyList()
        return tabs.filter { it !== leader && !it.closing }.mapNotNull { tab ->
            val source = panelSourceOf(tab) ?: return@mapNotNull null
            val name = mirrorNameOf(tab, source)
            MirrorEntry(name, mirrorShownOf(tab, source))
        }
    }

    /** Shows or hides the mirror of the sibling named [characterName] and re-publishes. Touches no setting and opens or closes no window. */
    fun setMirrorShown(
        characterName: String,
        shown: Boolean,
    ) {
        mirrorOverrides[characterName] = shown
        publishMirrors()
    }

    /** Each live sibling's own UberBar window, copied under a mirror name keyed by its stable tab id, in tab order. Empty without a leader. */
    internal fun siblingUberBars(): List<OpenGameWindow> {
        val leader = leaderTab ?: return emptyList()
        return tabs.filter { it !== leader && !it.closing }.mapNotNull { tab ->
            val source = panelSourceOf(tab) ?: return@mapNotNull null
            if (!mirrorShownOf(tab, source)) return@mapNotNull null
            val bar =
                source.windowUiStates.value
                    .firstOrNull { it.name == "UberBar" && it.data is PanelWindowData }
                    ?: return@mapNotNull null
            OpenGameWindow(bar.copy(name = GROUP_MIRROR_PREFIX + tabIdOf(tab)), source)
        }
    }

    /** Live mirrors of every live sibling, in tab order; a disconnect or a close re-emits. */
    @OptIn(ExperimentalCoroutinesApi::class)
    internal fun mirrorsFlow(): Flow<List<OpenGameWindow>> =
        snapshotFlow {
            leaderTab to tabs.toList().map { Triple(it, it.closing, panelSourceOf(it)) }
        }.flatMapLatest { (leader, rows) ->
            val sources =
                rows.mapNotNull { (tab, closing, source) ->
                    source?.takeIf { leader != null && tab !== leader && !closing && mirrorShownOf(tab, it) }
                }
            if (sources.isEmpty()) {
                flowOf<List<OpenGameWindow>>(emptyList())
            } else {
                combine(sources.map { it.windowUiStates.tracked() }) { siblingUberBars() }
            }
        }

    /** Clears every host's mirrors; with a leader, starts the collector and publishes the live mirrors to its host. */
    internal fun publishMirrors() {
        dockHosts.values.forEach { it.clearMirrors() }
        clearMirrorsCollector()
        val leader = leaderTab
        if (leader == null) {
            mirrors.value = emptyList()
            return
        }
        mirrorsCollector =
            mirrorScope.launch {
                mirrorsFlow().collect { mirrors.value = it }
            }
        dockHost(leader).publishMirrors(mirrors, this)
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
        dropOverrideOf(game) // before removeAt: the name of a blank tab depends on its index
        tabs.removeAt(index)
        if (tabs.isEmpty()) clearMirrorsCollector()
        if (chosenLeader === game) chosenLeader = null
        clearStore(game)
        dockHosts.remove(game)
        if (game === activeTab) {
            activeTab =
                tabs.getOrNull(index)?.takeUnless { it.closing }
                    ?: tabs.take(index).lastOrNull { !it.closing }
                    ?: game
        }
        publishMirrors()
        return tabs.isEmpty()
    }

    suspend fun closeTabs(close: suspend (GameState) -> Unit) {
        closing = true
        chosenLeader = null
        publishMirrors()
        // closing is one-way (addTab and setLeader refuse), so nothing launches into the scope after this.
        mirrorScope.cancel()
        val toClose = tabs.toList()
        val released = toClose.flatMap { clearStore(it) }
        toClose.forEach { close(it) }
        toClose.forEach { it.closeLogins() }
        toClose.forEach { it.awaitConnects() }
        toClose.forEach { it.awaitRetirements() }
        released.forEach { it.await() }
        // Finalize every tab's bounds, waiting out a save a switch started: the app exits only once each character's record is written.
        toClose.forEach { bounds.forget(it) }
        tabs.toList().forEach { closeTab(it) }
    }
}

/** The toggle's state for [tab]: checked exactly when it is the leader. */
internal fun GameWindowGroup.isLeaderChecked(tab: GameState): Boolean = leaderTab === tab

/** Choosing the item: makes [tab] the leader, or clears the leader when it already is. */
internal fun GameWindowGroup.toggleLeader(tab: GameState) = setLeader(if (isLeaderChecked(tab)) null else tab)

/** The Windows-list wiring for [tab]'s "Group leader" item and the group's sibling mirrors. Built where the group is in scope. */
internal fun GameWindowGroup.leaderItemFor(tab: GameState): LeaderItem =
    LeaderItem(
        checked = isLeaderChecked(tab),
        onToggle = { toggleLeader(tab) },
        mirrors = mirrorEntries(),
        onSetMirrorShown = { name, shown -> setMirrorShown(name, shown) },
    )

internal class WindowGroupCloser(
    private val groups: MutableList<GameWindowGroup>,
    private val lock: Any,
    private val refuseAdmission: () -> Unit,
    private val exitApplication: () -> Unit,
) {
    /** Leaves a connected game for the dashboard on the group's close path, not the tab's composition. */
    suspend fun goToDashboard(
        tab: GameState,
        closeConnection: suspend (GameState) -> Unit,
    ) {
        if (tab.closing) return // a close owns it already; do not close its connection twice
        val screen = tab.screen as? GameScreen.ConnectedGameState ?: return
        closeConnection(tab)
        // Closed, or moved on, while the close suspended: leave the newer state alone.
        if (!tab.closing && tab.screen === screen) tab.setScreen(GameScreen.Dashboard)
    }

    /** The File menu's Disconnect: closes the connection on the group's close path, not the tab's. */
    suspend fun disconnect(
        tab: GameState,
        closeConnection: suspend (GameState) -> Unit,
    ) {
        if (tab.closing || tab.screen !is GameScreen.ConnectedGameState) return
        closeConnection(tab)
    }

    suspend fun closeTab(
        tab: GameState,
        closeConnection: suspend (GameState) -> Unit,
    ) {
        val group = groups.firstOrNull { tab in it.tabs } ?: return
        group.bounds.capture(tab) // freeze its geometry before the neighbour's restore takes the window
        group.selectNeighbourOf(tab) // before the closing tab takes the active content with it
        val released = group.clearStore(tab) // stop a wizard before deciding what connection it left
        closeConnection(tab) // cancel any login job and close what it published
        tab.closeLogins() // and let a destination's login release the socket it still holds
        tab.awaitConnects() // and let an admitted login finish discarding its client
        tab.awaitRetirements() // and let a reconnect's replaced model finish stopping its dock
        group.bounds.forget(tab) // save its last geometry, then stop retaining the closed tab
        released.forEach { it.await() } // its mounted destination's store clears once composition lets go
        finish { if (group.closeTab(tab)) groups.remove(group) }
    }

    suspend fun closeGroup(
        group: GameWindowGroup,
        closeConnection: suspend (GameState) -> Unit,
    ) {
        // The window may leave before the observer samples its resize, and a switch lands before the new tab's restore: capture `owner`.
        group.bounds.capture(group.bounds.owner?.first ?: group.activeTab)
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

internal class WindowGroupActions(
    groups: MutableList<GameWindowGroup>,
    admissionLock: Any,
    private val scope: CoroutineScope,
    refuseAdmission: () -> Unit,
    exitApplication: () -> Unit,
) {
    private val closeMutex = Mutex()
    private val loginJobs = mutableMapOf<GameState, Job>()
    private val closer = WindowGroupCloser(groups, admissionLock, refuseAdmission, exitApplication)

    fun trackLogin(
        tab: GameState,
        job: Job,
    ) {
        loginJobs[tab] = job
    }

    private suspend fun closeConnection(
        tab: GameState,
        keepDockSession: Boolean = false,
    ) {
        loginJobs.remove(tab)?.cancelAndJoin()
        (tab.screen as? GameScreen.ConnectedGameState)?.let { runCatchingCancellable { it.viewModel.close(keepDockSession) } }
    }

    fun closeTab(tab: GameState) = scope.launch { closeMutex.withLock { closer.closeTab(tab, ::closeConnection) } }

    fun disconnect(tab: GameState) =
        scope.launch { closeMutex.withLock { closer.disconnect(tab) { closeConnection(it, keepDockSession = true) } } }

    fun goToDashboard(tab: GameState) = scope.launch { closeMutex.withLock { closer.goToDashboard(tab, ::closeConnection) } }

    fun closeGroup(group: GameWindowGroup) = scope.launch { closeMutex.withLock { closer.closeGroup(group, ::closeConnection) } }
}

internal fun newTabGameState(): GameState = GameState(startupConnection = null)

/** A window's geometry belongs to one tab of one character: two tabs on the same character are distinct. */
internal typealias BoundsOwner = Pair<GameState, String>

/**
 * A restore's outcome and claim on the window: geometry is applied only while [token] is the latest, so a switch or close supersedes an
 * older restore, even one suspended in the outgoing save.
 */
internal class RestoredTabBounds internal constructor(
    val bounds: MainWindowBounds?,
    internal val token: Long,
    /** The launch overrides this restore offers; null once its tab has taken the window. */
    val launchBounds: WindowBounds?,
    /** Launch axes already on screen: the first character restore keeps their live values. */
    val pinnedBounds: WindowBounds? = null,
    /** The geometry [tab] itself last showed, before another tab took the shared window. */
    val liveBounds: WindowBounds? = null,
)

internal class TabWindowBounds(
    private val save: suspend (String, MainWindowBounds) -> Unit,
) {
    private var sequence = 0L
    private var restoring = 0L
    private var restoringTab: GameState? = null
    private val latest = mutableMapOf<BoundsOwner, Pair<MainWindowBounds, Long>>()

    /** The newest geometry any tab of this group showed: one window has one geometry, so a tab takes it over its own record. */
    private fun sharedLatest(): MainWindowBounds? = latest.values.maxByOrNull { it.second }?.first

    private val saveLocks = mutableMapOf<String, Mutex>()
    private val lastSaved = mutableMapOf<String, Long>()

    // Each tab whose character this window has restored or resumed: the group's geometry is saved under every one of them.
    private val members = mutableMapOf<GameState, String>()

    private val placed = mutableSetOf<GameState>()

    // A lone CLI axis is applied after the platform places the window; keep it until that write lands.
    private val pendingAxes = mutableMapOf<GameState, WindowBounds>()

    // Explicit launch axes already on screen: a character's saved record fills only the axes left alone.
    private val appliedLaunch = mutableMapOf<GameState, WindowBounds>()

    // What each tab last showed, captured when another tab takes the window: it returns to this.
    private val liveBounds = mutableMapOf<GameState, WindowBounds>()
    private var displaying: GameState? = null

    // The window's live geometry, read synchronously by a close before the tab switch can move it.
    private var geometry: (() -> MainWindowBounds?)? = null

    /** The tab and character the geometry on screen belongs to; null while restoring, or on the dashboard. */
    var owner: BoundsOwner? by mutableStateOf<BoundsOwner?>(null)
        private set

    fun observe(geometry: () -> MainWindowBounds?): Flow<Pair<BoundsOwner, MainWindowBounds>?> =
        snapshotFlow { owner?.let { owner -> geometry()?.let { owner to it } } }

    fun launchBoundsFor(tab: GameState): WindowBounds? =
        pendingAxes[tab] ?: tab.initialBounds.takeUnless { tab in placed || hasGeometry(tab) }

    private fun hasGeometry(tab: GameState): Boolean = latest.keys.any { it.first === tab }

    /** Whether bounds tracking still holds anything of [tab]; a forgotten tab must leave none. */
    fun retains(tab: GameState): Boolean =
        tab === restoringTab ||
            tab in placed ||
            tab in pendingAxes ||
            tab in appliedLaunch ||
            tab in liveBounds ||
            displaying === tab ||
            owner?.first === tab ||
            latest.keys.any { it.first === tab }

    /** Where a close reads the window's geometry when the observer has not sampled it yet. */
    fun bind(geometry: () -> MainWindowBounds?) {
        this.geometry = geometry
    }

    /** Freezes [tab]'s on-screen geometry before its close selects a neighbour, which could overwrite it. */
    fun capture(tab: GameState) {
        // Teardown owns the tab: a restore it still owes must not reclaim the window.
        if (tab === restoringTab) restoring++
        val current = owner
        if (current != null && current.first === tab) {
            geometry?.invoke()?.let { sampled ->
                liveBounds[tab] = WindowBounds(sampled.width, sampled.height, sampled.x, sampled.y)
                if (latest[current]?.first != sampled) latest[current] = sampled to ++sequence
            }
        }
        if (owner?.first === tab) owner = null // stop sampling: the window no longer shows this tab
    }

    suspend fun forget(tab: GameState) {
        if (tab === restoringTab) {
            restoring++ // a close supersedes its own restore that has not taken the window
            restoringTab = null // and bounds tracking must not retain the closed tab
        }
        latest.keys.filter { it.first === tab }.forEach { saveLatest(it) }
        members.remove(tab) // a closed tab's character is no longer written with the group's geometry
        latest.keys.removeAll { it.first === tab }
        placed.remove(tab)
        pendingAxes.remove(tab)
        appliedLaunch.remove(tab)
        liveBounds.remove(tab)
        if (displaying === tab) displaying = null
        owner = owner?.takeUnless { it.first === tab }
    }

    /**
     * Gives the window to [tab], saving what the outgoing tab last showed. The caller checks [isCurrent] before applying anything: a later
     * switch supersedes this restore.
     */
    suspend fun restore(
        tab: GameState,
        characterId: String?,
        geometry: () -> WindowBounds? = { null },
        load: suspend (String) -> MainWindowBounds?,
    ): RestoredTabBounds {
        if (tab.closing) return RestoredTabBounds(null, restoring, null)
        characterId?.let { members[tab] = it }
        val token = ++restoring
        restoringTab = tab
        val outgoing = owner
        // Capture the outgoing tab's live values before this tab's commit overwrites the shared window.
        displaying?.let { shown ->
            geometry()?.let { live ->
                liveBounds[shown] = live
                // The observer may not have sampled this resize; the outgoing record must keep it.
                if (outgoing != null && outgoing.first === shown) {
                    live.asSavedBounds()?.let { sampled ->
                        if (latest[outgoing]?.first != sampled) latest[outgoing] = sampled to ++sequence
                    }
                }
            }
        }
        owner = null // stop sampling before the write can suspend
        outgoing?.let { withContext(NonCancellable) { saveLatest(it) } }
        currentCoroutineContext().ensureActive()
        if (token != restoring) return RestoredTabBounds(null, token, null) // a later restore claimed the window
        // A retired tab's save may still be writing this character's record; read behind that lock.
        val restored =
            characterId?.let { id ->
                sharedLatest() ?: saveLock(id).withLock {
                    flushCharacterLocked(id)
                    load(id)
                }
            }
        currentCoroutineContext().ensureActive()
        if (token != restoring) return RestoredTabBounds(null, token, null)
        // Its launch geometry is offered with the restore; only the caller's commit consumes it.
        return RestoredTabBounds(
            restored,
            token,
            launchBoundsFor(tab),
            characterId?.let { appliedLaunch[tab] },
            displaying?.let { liveBounds[it] },
        )
    }

    /** True while [restored] is the restore the window is still waiting for, and its tab still may take it. */
    fun isCurrent(restored: RestoredTabBounds): Boolean = restored.token == restoring && restoringTab?.closing != true

    /** The record a placed window's capture can form: both position axes known. */
    private fun WindowBounds.asSavedBounds(): MainWindowBounds? {
        val x = positionX ?: return null
        val y = positionY ?: return null
        val width = width ?: return null
        val height = height ?: return null
        return MainWindowBounds(x, y, width, height)
    }

    fun resume(
        tab: GameState,
        characterId: String?,
        restored: RestoredTabBounds? = null,
    ) {
        if (tab.closing) return // teardown owns the tab, and sampling must not restart for it
        if (restored != null && !isCurrent(restored)) return // a later switch already owns the window
        characterId?.let { members[tab] = it }
        owner = characterId?.let { tab to it }
    }

    /**
     * Applies [change] to the window only while [tab] still owns it. A tab switch can land between a restore's wait and its write, before
     * recomposition cancels the effect, so [isActive] is checked here as part of the same decision rather than left to the caller.
     */
    fun commit(
        tab: GameState,
        restored: RestoredTabBounds,
        isActive: () -> Boolean,
        characterId: String? = null,
        pendingAxis: WindowBounds? = null,
        change: () -> Unit,
    ): Boolean {
        if (!isActive() || tab.closing || !isCurrent(restored) || restoringTab !== tab) return false
        change()
        // A lone CLI axis is not on screen yet: keep it until the platform's placement write lands.
        val unfinished = pendingAxis != null
        if (pendingAxis != null) {
            pendingAxes[tab] = pendingAxis.copy(width = null, height = null)
        } else {
            pendingAxes.remove(tab)
            placed += tab
        }
        if (unfinished || characterId == null) {
            restored.launchBounds?.let { appliedLaunch.putIfAbsent(tab, it) }
        } else {
            // The saved record has been reconciled against the window; later restores keep live geometry.
            appliedLaunch.remove(tab)
        }
        displaying = tab
        return true
    }

    fun sample(sampled: Pair<BoundsOwner, MainWindowBounds>?) {
        if (sampled == null || sampled.first != owner) return
        latest[sampled.first] = sampled.second to ++sequence
    }

    suspend fun flush(sampled: Pair<BoundsOwner, MainWindowBounds>?) {
        if (sampled != null && latest[sampled.first]?.first == sampled.second) {
            saveLatest(sampled.first)
        }
    }

    private fun saveLock(characterId: String): Mutex = synchronized(saveLocks) { saveLocks.getOrPut(characterId) { Mutex() } }

    /** Serializes saves per character and drops a sample another tab has superseded. */
    private suspend fun saveLatest(owner: BoundsOwner) {
        // One character lock at a time, in character order: never hold two, so a cold read cannot deadlock against a save.
        (members.values + owner.second).distinct().sorted().forEach { id ->
            saveLock(id).withLock { saveLatestLocked(owner, id) }
        }
    }

    /** Writes [owner]'s sample with its character's save lock already held. */
    private suspend fun saveLatestLocked(
        owner: BoundsOwner,
        id: String,
    ) {
        val (bounds, seq) = latest[owner] ?: return
        if (seq <= (lastSaved[id] ?: 0L)) return
        if (bounds.width >= 240 && bounds.height >= 240) {
            save(id, bounds)
            lastSaved[id] = seq
        }
    }

    /**
     * Writes any sample still owed to [characterId] before a cold read of its record: a neighbour on the same character must see a closing
     * tab's captured resize, not the record it predates.
     */
    internal suspend fun flushCharacterLocked(characterId: String) {
        latest.keys.filter { it.second == characterId }.forEach { saveLatestLocked(it, characterId) }
    }
}
