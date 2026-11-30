package warlockfe.warlock3.compose.ui.game

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.unit.dp
import co.touchlab.kermit.Logger
import com.seanproctor.docking.layout.dockLayout
import com.seanproctor.docking.model.AnchorId
import com.seanproctor.docking.model.DockLayout
import com.seanproctor.docking.model.DockNode
import com.seanproctor.docking.model.DockRegion
import com.seanproctor.docking.model.DockWindow
import com.seanproctor.docking.model.DockableId
import com.seanproctor.docking.model.DockableOptions
import com.seanproctor.docking.model.SplitOrientation
import com.seanproctor.docking.model.TabPreference
import com.seanproctor.docking.model.WindowBounds
import com.seanproctor.docking.model.WindowId
import com.seanproctor.docking.persistence.DockingPersistence
import com.seanproctor.docking.persistence.PersistedApplicationLayout
import com.seanproctor.docking.persistence.PersistedNode
import com.seanproctor.docking.persistence.PersistedWindow
import com.seanproctor.docking.persistence.captureLayout
import com.seanproctor.docking.persistence.restoreLayout
import com.seanproctor.docking.state.DockState
import com.seanproctor.docking.state.DockTarget
import com.seanproctor.docking.state.DockableSpec
import com.seanproctor.docking.state.DockingEvent
import com.seanproctor.docking.state.DockingSettings
import com.seanproctor.docking.state.EmptyAnchorVisibility
import com.seanproctor.docking.ui.platformDockCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import org.jetbrains.compose.resources.painterResource
import warlockfe.warlock3.compose.generated.resources.Res
import warlockfe.warlock3.compose.generated.resources.circle_filled
import warlockfe.warlock3.compose.ui.window.PanelWindowData
import warlockfe.warlock3.compose.ui.window.StreamWindowData
import warlockfe.warlock3.compose.ui.window.WindowUiState
import warlockfe.warlock3.compose.ui.window.WindowView
import warlockfe.warlock3.compose.util.LocalBaseStyle
import warlockfe.warlock3.core.prefs.repositories.ConditionalWriteResult
import warlockfe.warlock3.core.text.toStyleDefinition
import warlockfe.warlock3.core.window.WindowLocation
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.seconds

const val MAIN_WINDOW_NAME = "main"

/** Main is fixed; a group mirror belongs to its sibling's UberBar, so it is not the user's to close. */
internal fun dockableIsClosable(name: String): Boolean = name != MAIN_WINDOW_NAME && !name.startsWith(GROUP_MIRROR_PREFIX)

private val NO_MIRRORS = MutableStateFlow<List<OpenGameWindow>>(emptyList())

// How the docking library spells a floating window in the persisted layout.
private const val FLOATING_WINDOW_KIND = "floating"

// A side column's share of the window when it opens at the root, and a top/bottom band's share of
// the main text area: rough ports of the old fixed-dp docks into split proportions. Only the
// default for a window with no saved dock spot; from then on the layout JSON remembers.
private const val SIDE_COLUMN_PROPORTION = 0.2f
private const val BAND_PROPORTION = 0.25f

// How wide an emptied dock area is while a drag is in flight. It is invisible the rest of the
// time, so this only has to be a comfortable target to drop on, not a small price to pay.
private val EMPTY_AREA_STRIP = 24.dp

// How long the first layout pass holds out for the saved dock layout before laying windows out
// anyway, matching the gates in GameViewModel that hold game-driven opens for the same reason.
// Only the initial wait is bounded: the restore itself (and the save loop behind it) waits for
// the character however long identification takes.
private val CHARACTER_WAIT = 10.seconds

// The three areas windows are arranged into, as compose-docking anchors. An anchor is a named slot:
// when the last window carrying it leaves, the library restores a placeholder in its place instead
// of collapsing the split, so an area the user empties is still there for the next window that
// wants it - which lands back in the same spot, at the same size. Since the placeholder is hidden
// until a drag (see the DockState settings below), an emptied area is invisible until the user
// picks something up, and only then offers itself as a strip to drop on.
//
// All three are declared in the initial layout, so a character who has never opened a side window
// still has somewhere to drop one: pick a window up and the empty areas offer themselves. That is
// only affordable because they are invisible until then - at full size it would mean two empty
// columns and a band on every game screen.
private val LEFT_ANCHOR = AnchorId("left")
private val CENTER_ANCHOR = AnchorId("center")
private val RIGHT_ANCHOR = AnchorId("right")

/** The area a window announced for [this] belongs to. */
internal val WindowLocation.anchor: AnchorId
    get() =
        when (this) {
            WindowLocation.LEFT -> LEFT_ANCHOR

            WindowLocation.RIGHT -> RIGHT_ANCHOR

            // The band above main takes everything that is not a side column: the centre, the
            // chrome locations that never reach the dock, and a detached window for whenever it is
            // docked rather than in a window of its own - on reattaching, or on a platform with no
            // windows to detach into. Where it opens is a separate question from which area it
            // belongs to once docked; see [opensDetached].
            WindowLocation.CENTER,
            WindowLocation.DETACHED,
            WindowLocation.STATBAR,
            WindowLocation.QUICKBAR,
            -> CENTER_ANCHOR
        }

/**
 * The empty game layout: the main text window with the three areas declared around it. Built
 * innermost outwards, so the band sits above main inside the centre column and the two side
 * columns wrap the whole thing and run the full height.
 *
 * Declaring the areas up front is what lets all three offer themselves during a drag on a layout
 * that has never used them, and it is only affordable because an empty one is invisible until then
 * - at full size it would mean two empty columns and a band on every game screen.
 */
internal fun gameDockLayout(): DockLayout =
    dockLayout {
        mainWindow {
            dock(MAIN_WINDOW_NAME)
            anchorAtRoot(CENTER_ANCHOR.value, DockRegion.North, BAND_PROPORTION)
            anchorAtRoot(LEFT_ANCHOR.value, DockRegion.West, SIDE_COLUMN_PROPORTION)
            anchorAtRoot(RIGHT_ANCHOR.value, DockRegion.East, SIDE_COLUMN_PROPORTION)
        }
    }

/**
 * The windows to reconcile against, keyed by name. Insertion-ordered: main first, then the view
 * model's restore/open order. A window the game put in the client's own chrome is drawn there and
 * never docked, so it is left out - which also undocks one an older build's saved layout still
 * names.
 */
internal fun openGameWindows(
    main: WindowUiState,
    windows: List<WindowUiState>,
    mirrors: List<OpenGameWindow> = emptyList(),
): Map<String, OpenGameWindow> =
    buildMap {
        put(main.name, OpenGameWindow(main))
        windows
            .map { OpenGameWindow(it) }
            .filterNot { it.location.isChrome }
            .forEach { put(it.name, it) }
        mirrors.forEach { put(it.name, it) }
    }

/**
 * One open game window as the docking bridge sees it. [location] is where the game's announcement
 * asks for, read live from the window info (announcements can arrive after the window opens); it
 * seeds the default spot for a window the saved layout does not know.
 *
 * A window the game did not place goes to [WindowLocation.CENTER], which is the fallback the real
 * client uses for the same three cases (no location, chrome bars we draw ourselves, a location it
 * rejects). The main text window is not placed from a location at all; it is the fixed point the
 * others are arranged around, so [isMain] answers for it instead.
 */
data class OpenGameWindow(
    val uiState: WindowUiState,
    val source: PanelSource? = null,
) {
    val name: String get() = uiState.name

    val isMain: Boolean get() = name == MAIN_WINDOW_NAME

    val location: WindowLocation
        get() =
            uiState.windowInfo.value
                ?.location
                ?: WindowLocation.CENTER
}

/** The pane opens and closes the user asked for, kept until [reconcile] handles the window: the change that follows is the user's. */
internal class DockUserIntent(
    private val onSpotChanged: () -> Unit,
) {
    private val opened = MutableStateFlow<Set<String>>(emptySet())
    private val closed = MutableStateFlow<Set<String>>(emptySet())

    fun noteOpened(name: String) {
        closed.update { it - name }
        opened.update { it + name }
    }

    fun noteClosed(name: String) {
        opened.update { it - name }
        closed.update { it + name }
    }

    /** The user's closes the dock has not reconciled yet: the panes are still in its tree. */
    fun pendingClosed(): Set<String> = closed.value

    /** [name]'s close has left the dock: if it recorded a spot, that spot is the user's. */
    fun consumeClosed(
        name: String,
        recorded: Boolean,
    ) = consume(closed, name, recorded)

    /** [name]'s reopen has spent its remembered spot: that removal is the user's. */
    fun consumeOpened(
        name: String,
        spent: Boolean,
    ) = consume(opened, name, spent)

    private fun consume(
        intent: MutableStateFlow<Set<String>>,
        name: String,
        changed: Boolean,
    ) {
        var claimed = false
        intent.update {
            claimed = name in it
            it - name
        }
        if (claimed && changed) onSpotChanged()
    }
}

/** One connection's dock state, held outside the composition so a tab switch keeps it and its save. */
internal class GameDockSession {
    var state: DockState? = null
    val spots = DockSpotMemory()
    val windowsByName = mutableStateMapOf<String, OpenGameWindow>()
    var trailingActions: @Composable (DockState, OpenGameWindow) -> Unit = { _, _ -> }
    var windowContent: @Composable (OpenGameWindow) -> Unit = { _ -> }
    var tabActions: @Composable (OpenGameWindow, Boolean) -> Unit = { _, _ -> }
    val restoreFinished = CompletableDeferred<Unit>()

    // The restore runs once per connection, not once per composition.
    var restoreStarted = false

    // True while the dock's UI is on screen, where its own reconcile collector runs; a close catches up when a tab switch disposed it.
    @Volatile
    var mounted = false

    var editObserverStarted = false

    // The arrangement a change made, captured before its debounced save: a tab can be moved, left and closed inside that second.
    @Volatile
    private var pendingSave: PendingArrangement? = null

    // The user's own pane opens and closes, for reconcile to tell their spot changes apart.
    internal val userIntent = DockUserIntent(::markUserSpotEdit)

    // Set when reconcile records or spends a user spot: the capture that consumes it replaces, while an automatic one stays conditional.
    @Volatile
    private var pendingUserSpotEdit = false

    fun noteUserWindowOpened(name: String) = userIntent.noteOpened(name)

    fun noteUserWindowClosed(name: String) = userIntent.noteClosed(name)

    fun markUserSpotEdit() {
        pendingUserSpotEdit = true
    }

    /** Records [name]'s spot and the user's close while the tree still holds it: a handler that removes the pane leaves no placement. */
    fun recordUserClose(
        state: DockState,
        name: String,
    ) {
        recordClosed(state, name)
        removeClosedPanes(state, listOf(name))
    }

    /** [recordUserClose] for every pane of a floating window that is about to disappear. */
    fun recordUserCloseOfWindow(
        state: DockState,
        windowId: WindowId,
    ) {
        val names = dockableNamesOf(state, windowId)
        names.forEach { recordClosed(state, it) }
        removeClosedPanes(state, names)
    }

    private fun recordClosed(
        state: DockState,
        name: String,
    ) {
        userIntent.noteClosed(name)
        userIntent.consumeClosed(name, spots.remember(name, rememberedSpotOf(state, name)))
    }

    /** Removes the panes a close takes out of the tree as the new baseline, latching a prior move; one made afterwards is still an edit. */
    private fun removeClosedPanes(
        state: DockState,
        names: List<String>,
    ) {
        // Latched first, so a prior move stays the edit this close saves rather than being folded in.
        val live = state.captureLayout()
        if (hasUserEditSinceBaseline(live)) latchUserEdit(live)
        val windowsBefore = state.layout.windows.mapTo(mutableSetOf()) { it.id.value }
        names.forEach { state.undock(DockableId(it)) }
        closeEmptyDetachedWindows(state)
        setBaseline(state.captureLayout())
        // A floating window this close emptied no longer waits for the platform to place it.
        autoDetachedIds = autoDetachedIds - (windowsBefore - state.layout.windows.mapTo(mutableSetOf()) { it.id.value })
    }

    /** Applies the user's closes the dock has not reconciled: a close flushes the live tree before the mounted collector can. */
    fun applyPendingPaneCloses(state: DockState) {
        val pending = userIntent.pendingClosed().filter { state.isOpen(DockableId(it)) }
        // Read every spot before any pane leaves, as reconcile does: the second of a strip otherwise loses its sibling and tab index.
        val recorded = pending.associateWith { rememberedSpotOf(state, it) }
        pending.forEach { name ->
            userIntent.consumeClosed(name, spots.remember(name, recorded.getValue(name)))
            state.undock(DockableId(name))
        }
    }

    /** The game windows a floating window holds, so a close handler can hide them before removal. */
    fun dockableNamesOf(
        state: DockState,
        windowId: WindowId,
    ): List<String> =
        state.layout.windows
            .firstOrNull { it.id == windowId }
            ?.allTrees
            ?.flatMap { it.dockableIds() }
            ?.map { it.value }
            .orEmpty()

    // How long a change waits before its save. A test stretches it to prove which path wrote.
    internal var saveDebounce = 1.seconds

    // How long the restore waits for the character's saved windows. A test shortens it.
    internal var characterWait = CHARACTER_WAIT

    // The dock's own lifetime, not the connection's: a Disconnect leaves the tab editable, so its restore and save stop only on close.
    private val sessionJob = SupervisorJob()
    val scope: CoroutineScope by lazy { CoroutineScope(sessionJob + Dispatchers.Main.immediate) }

    // The arrangement programmatic work last produced. A live layout that differs is the user's move, which a close must save.
    @Volatile
    private var lastProgrammaticLayout: PersistedApplicationLayout? = null

    // The arrangement storage holds: the restore, then what this session wrote. A close writes only a difference, never a replay.
    @Volatile
    private var storedLayout: String? = null

    /** Records the arrangement storage returned as already stored, the exact value read: re-encoding it can differ from the record. */
    fun recordStoredLayout(stored: String) {
        storedLayout = stored
    }

    // The user's layout edits and the last one storage accepted: an unconfirmed edit is what makes a capture replace.
    @Volatile
    private var userEditVersion = 0L

    @Volatile
    private var confirmedUserEditVersion = 0L

    internal val hasUserEdit: Boolean get() = userEditVersion > confirmedUserEditVersion

    // The edit last numbered: an observer, a capture and a close seeing the same move number it once.
    @Volatile
    private var lastLatchedUserLayout: PersistedApplicationLayout? = null

    // Baseline changes: a write that saw none after its capture may fold that capture into the baseline.
    @Volatile
    private var programmaticSequence = 0L

    // The revision the last pass or close set the baseline at: a capture at or after it may fold in a later platform placement.
    @Volatile
    private var baselineSetSequence = 0L

    private fun latchUserEdit(current: PersistedApplicationLayout?) {
        if (current == null || (current == lastLatchedUserLayout && hasUserEdit)) return
        lastLatchedUserLayout = current
        userEditVersion++
    }

    // Detached windows programmatic work opened without bounds: their first placement is not an edit, though a structural change is.
    @Volatile
    private var autoDetachedIds: Set<String> = emptySet()

    // True for the whole pass, including its baseline: a test waits for this to clear, and an observer never sees a half-recorded pass.
    @Volatile
    var inProgrammaticLayout: Boolean = false
        private set

    /** Records the arrangement the dock is in as programmatic, for the builder's initial layout. */
    fun markProgrammaticLayout() {
        setBaseline(state?.captureLayout())
    }

    /** Sets [layout] as the baseline, so a write confirming a capture taken before it keeps the newer arrangement. */
    private fun setBaseline(layout: PersistedApplicationLayout?) {
        lastProgrammaticLayout = layout
        baselineSetSequence = ++programmaticSequence
    }

    /** Runs a layout pass and records its result, keeping any user edit made before it as an edit. */
    fun programmaticLayout(block: () -> Unit) {
        inProgrammaticLayout = true
        try {
            val before = state?.captureLayout()
            if (hasUserEditSinceBaseline(before)) latchUserEdit(before)
            block()
            val after = state?.captureLayout()
            val autoDetached = autoDetachedIds.toMutableSet()
            after?.windows?.forEach { window ->
                // A detached window without bounds waits for the platform's placement, even one an earlier fallback pass knew by id.
                if (window.kind == FLOATING_WINDOW_KIND && window.bounds == null) {
                    autoDetached += window.id
                } else {
                    // It has bounds now, so the platform has placed it: a later change is an edit.
                    autoDetached -= window.id
                }
            }
            if (after != null) autoDetached.retainAll(after.windows.map { it.id }.toSet())
            autoDetachedIds = autoDetached
            setBaseline(after)
        } finally {
            inProgrammaticLayout = false
        }
    }

    /**
     * Reads the character's saved arrangement and spots and applies them as this session's restore.
     *
     * A failed layout read costs the layout only; a failed spot read leaves the record unknown, so no save may replace it until a later
     * read succeeds. Cancellation propagates from both.
     *
     * [openWindows] is a lookup rather than a set: a window the view model opens while a read is suspended is open by the time the
     * restore runs, and reading it earlier would undock the pane from the arrangement storage just put it back in.
     */
    internal suspend fun restoreFromStorage(
        state: DockState,
        loadLayout: suspend () -> String?,
        loadSpots: suspend () -> String?,
        openWindows: () -> Map<String, OpenGameWindow>,
        registerWindow: (String, AnchorId?) -> Unit,
    ): Boolean {
        val saved =
            try {
                loadLayout()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
        // Spots first, so the restore can put a window closed in an earlier session back.
        var spotsLoaded = true
        val savedSpots =
            try {
                loadSpots()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                spotsLoaded = false
                null
            }
        return restoreArrangement(state, saved, openWindows(), registerWindow, savedSpots, spotsLoaded)
    }

    /**
     * Applies [saved] as the session's restore pass, recording storage's copy and the detached panes it opens without bounds, whose first
     * placement is the platform's. A test calls this without the bridge's fallback reconcile, so what it asserts is this pass's own.
     */
    internal fun restoreArrangement(
        state: DockState,
        saved: String?,
        openWindows: Map<String, OpenGameWindow>,
        registerWindow: (String, AnchorId?) -> Unit,
        savedSpots: String? = null,
        spotsLoaded: Boolean = true,
    ): Boolean {
        // Recorded before the restore, so an automatic write cannot replace a newer saved set.
        spots.restore(savedSpots)
        storedSpots = savedSpots
        // A failed read still completes the layout restore, but leaves the record unknown with [storedSpots] null.
        spotsRestored = spotsLoaded
        var restored = false
        // As a programmatic pass, so a detached pane the reconcile opens waits for the platform to place it; its bounds are not a move.
        programmaticLayout {
            restored = applyRestoredLayout(state, saved, openWindows, registerWindow, spots, userIntent)
        }
        // Only an arrangement storage actually returned is already saved; a first session's default is still this session's to write.
        if (restored && saved != null) recordStoredLayout(saved)
        return restored
    }

    /** Latches a user edit when the live arrangement shows one, unless a pass of ours made it. */
    fun noteLiveLayout(current: PersistedApplicationLayout?) {
        if (!inProgrammaticLayout && hasUserEditSinceBaseline(current)) latchUserEdit(current)
    }

    /** Whether [current] differs from the programmatic arrangement in a way only the user could cause. */
    internal fun hasUserEditSinceBaseline(current: PersistedApplicationLayout?): Boolean {
        absorbPlatformPlacement(current)
        val baseline = lastProgrammaticLayout ?: return false
        if (current == null || current.version != baseline.version) return current != null
        if (current.windows.size != baseline.windows.size) return true
        val previous = baseline.windows.associateBy { it.id }
        return current.windows.any { window ->
            val was = previous[window.id] ?: return@any true
            val moved =
                window.kind != was.kind ||
                    window.root != was.root ||
                    window.maximizedDockable != was.maximizedDockable ||
                    window.maximizedSavedRoot != was.maximizedSavedRoot
            moved || (window.bounds != was.bounds && window.id !in autoDetachedIds)
        }
    }

    /**
     * Consumes the exemption of detached panes the platform has now placed: folds their first bounds into the baseline so a later move or
     * resize is an edit, rather than still looking automatic and letting a conditional write drop the user's edit.
     */
    private fun absorbPlatformPlacement(current: PersistedApplicationLayout?) {
        val placed = current ?: return
        val baseline = lastProgrammaticLayout ?: return
        if (autoDetachedIds.isEmpty()) return
        val currentById = placed.windows.associateBy { it.id }
        val baselineById = baseline.windows.associateBy { it.id }
        val absorbed =
            autoDetachedIds.filter { id ->
                val now = currentById[id]
                now != null && now.kind == FLOATING_WINDOW_KIND && now.bounds != null && baselineById[id]?.bounds == null
            }
        if (absorbed.isEmpty()) return
        lastLatchedUserLayout = lastLatchedUserLayout?.withPlacedBounds(absorbed.associate { it to currentById[it]?.bounds })
        lastProgrammaticLayout = baseline.withPlacedBounds(absorbed.associate { it to currentById[it]?.bounds })
        autoDetachedIds = autoDetachedIds - absorbed
        // A write in flight captured the layout before this placement: its confirmation must not fold that capture back over it.
        programmaticSequence++
    }

    fun release() = sessionJob.cancel()

    suspend fun releaseAndJoin() = sessionJob.cancelAndJoin()

    // Serializes the debounced writer against the final write a close makes, so they cannot interleave.
    internal val saveMutex = Mutex() // Internal so a regression can hold it and cancel a waiting close.

    // Numbers the captures the debounced writer takes, so a close's number keeps an older capture from replaying over what it wrote.
    @Volatile
    private var observedChanges = 0L

    // The change whose layout storage holds: a spots failure leaves them owed, but must not free a queued capture to replay.
    private var flushedLayoutChanges = 0L

    // Numbers the spot sets this session encodes: a capture during a write can tell whether its set was already stored.
    @Volatile
    private var spotsVersion = 0L

    @Volatile
    private var confirmedSpotsVersion = 0L

    // The last set a capture spent while storage has not acknowledged it: a failed write keeps its payload and policy for the retry.
    @Volatile
    private var unconfirmedSpots: PendingSpots? = null

    // The set a capture carries and its policy: the user's close or reopen replaces, an automatic change only while storage holds ours.
    private data class PendingSpots(
        val payload: String,
        val version: Long,
        val policy: WritePolicy,
    )

    /**
     * What a written layout may replace. [Replace] is the user's move; [Conditional] only writes while storage still holds the record this
     * session last confirmed, so a default or game-opened pane cannot overwrite another tab's copy. The expected value is resolved at write.
     */
    private sealed interface WritePolicy {
        data object Replace : WritePolicy

        data object Conditional : WritePolicy
    }

    private data class PendingArrangement(
        val layout: String,
        val spots: PendingSpots?,
        val change: Long,
        // The policy it was captured with: a retry must not turn an untouched default into a replacing write after an observer's edit.
        val policy: WritePolicy,
        val edit: LayoutEdit,
    )

    /** The edit a capture shows: its version, the passes before it, and the capture a replacing write folds into the baseline. */
    private data class LayoutEdit(
        val version: Long,
        val baselineSeq: Long,
        val captured: PersistedApplicationLayout,
    )

    // The layout storage last accepted and its policy: a retry owed only its spots skips a layout write that already landed.
    private var confirmedLayout: ConfirmedLayout? = null

    private data class ConfirmedLayout(
        val layout: String,
        val policy: WritePolicy,
    )

    // The spots record storage held at restore and after every accepted write.
    @Volatile
    private var storedSpots: String? = null

    // Whether a read actually returned that record. A failed restore-time read leaves it unknown: no save may replace it until one succeeds.
    @Volatile
    private var spotsRestored = false

    /** The policy for a capture: a user move replaces, an automatic change stays conditional. */
    private fun policyFor(edited: Boolean): WritePolicy = if (edited) WritePolicy.Replace else WritePolicy.Conditional

    /** Whether storage already took [layout] under [policy], so only the spots beside it are owed. */
    private fun layoutStored(
        layout: String,
        policy: WritePolicy,
    ): Boolean =
        layout == storedLayout ||
            confirmedLayout?.let { it.layout == layout && it.policy == policy } == true

    /**
     * The spots a new capture carries: a dirty set is encoded at a fresh version, otherwise the unconfirmed set carries forward. A confirmed
     * one is dropped, so a capture taken during its write cannot replay it over a newer set.
     */
    private fun capturedSpots(): PendingSpots? {
        val carried = newerSpots(pendingSave?.spots, unconfirmedSpots)
        dockSpotsToSave(spots)?.let {
            // The user's close or reopen replaces; a set unconfirmed from one keeps replacing through later automatic changes.
            val replace = pendingUserSpotEdit || carried?.policy == WritePolicy.Replace
            pendingUserSpotEdit = false
            return PendingSpots(it, ++spotsVersion, policyFor(replace)).also { unconfirmedSpots = it }
        }
        return carried
    }

    /** Whether a captured set is still owed: the map may already be clean while its write has not landed. */
    private fun hasUnconfirmedSpots(): Boolean = unconfirmedSpots != null

    /** Records that [written] reached storage: its version, and any older set attached to a newer capture, are retired. */
    private fun confirmSpots(written: PendingSpots) {
        confirmedSpotsVersion = maxOf(confirmedSpotsVersion, written.version)
        // A newer capture still owes its set; only the version storage took is retired.
        unconfirmedSpots = unconfirmedSpots?.takeIf { it.version > written.version }
        pendingSave =
            pendingSave?.let { pending ->
                val spots = pending.spots
                if (spots != null && spots.version <= confirmedSpotsVersion) pending.copy(spots = null) else pending
            }
    }

    /** The higher-versioned of two spot sets, for a capture that raced the close's own capture. */
    private fun newerSpots(
        first: PendingSpots?,
        second: PendingSpots?,
    ): PendingSpots? {
        // Only sets storage does not hold yet: a confirmed one is not worth replaying, and its policy must not leak onto a newer set.
        val a = first?.takeIf { it.version > confirmedSpotsVersion }
        val b = second?.takeIf { it.version > confirmedSpotsVersion }
        val newer =
            when {
                a == null -> b
                b == null -> a
                b.version >= a.version -> b
                else -> a
            } ?: return null
        // encode() snapshots the whole map: the newer capture still carries the user's spot change.
        return if (a?.policy == WritePolicy.Replace || b?.policy == WritePolicy.Replace) {
            newer.copy(policy = WritePolicy.Replace)
        } else {
            newer
        }
    }

    /** Whether a change is waiting out its debounce; a close captures the live state anyway. */
    internal val hasPendingSave: Boolean get() = pendingSave != null

    @OptIn(FlowPreview::class)
    suspend fun saveArrangement(
        saveLayout: suspend (String) -> Boolean,
        saveSpots: suspend (String) -> Boolean,
        saveLayoutIfMatches: suspend (String?, String) -> ConditionalWriteResult,
        saveSpotsIfMatches: suspend (String?, String) -> ConditionalWriteResult =
            { _, spots -> if (saveSpots(spots)) ConditionalWriteResult.Applied else ConditionalWriteResult.Failed },
        loadSpots: suspend () -> String? = { null },
    ) {
        val state = state ?: return
        snapshotFlow { state.layout }
            .drop(1)
            .map {
                val captured = state.captureLayout()
                if (hasUserEditSinceBaseline(captured)) latchUserEdit(captured)
                PendingArrangement(
                    DockingPersistence.encode(captured.withoutMirrors()),
                    capturedSpots(),
                    ++observedChanges,
                    // The edit decision now, not what an observer latched: a move replaces, an automatic change stays conditional.
                    policyFor(hasUserEdit),
                    LayoutEdit(userEditVersion, programmaticSequence, captured),
                ).also { pendingSave = it }
            }.debounce(saveDebounce)
            .collect { arrangement ->
                saveMutex.withLock {
                    // Only what storage still lacks: a conflict leaves [storedLayout] unchanged, so ask [layoutStored].
                    val policy = policyAtWrite(arrangement.policy, arrangement.edit)
                    val storedAlready = layoutStored(arrangement.layout, policy)
                    val writeNeeded = arrangement.change > flushedLayoutChanges && !storedAlready
                    val retire = storedAlready && arrangement.change > flushedLayoutChanges
                    if (retire && policy == WritePolicy.Replace) confirmUserEdit(arrangement.edit)
                    // The newest set still owed, read now: a write that finished meanwhile, or a close, may hold a newer one.
                    var spotsToSave = newerSpots(pendingSave?.spots, arrangement.spots)?.takeIf { it.version > confirmedSpotsVersion }
                    if (!writeNeeded && spotsToSave == null) return@collect
                    // A failed save keeps the change pending, so closing retries it once storage recovers.
                    if (writeNeeded &&
                        !storeLayout(arrangement.layout, policy, arrangement.edit, saveLayout, saveLayoutIfMatches)
                    ) {
                        return@collect
                    }
                    // Recorded before the spots write, so a failed spots write leaves only them pending for the retry.
                    if (writeNeeded) flushedLayoutChanges = maxOf(flushedLayoutChanges, arrangement.change)
                    if (spotsToSave != null) {
                        // A record the restore never read must be read first; the capture predates the merge, so encode it again.
                        val unread = !spotsRestored
                        if (!mergeSavedSpotsBeforeFlush(loadSpots)) return@collect
                        spotsToSave = capturedSpotsAfterMerge(unread) ?: spotsToSave
                    }
                    if (spotsToSave != null && !storeSpots(spotsToSave, saveSpots, saveSpotsIfMatches)) return@collect
                    if (pendingSave === arrangement) pendingSave = null
                    // After the pending set is cleared, so confirmation only scrubs a newer capture.
                    if (spotsToSave != null) confirmSpots(spotsToSave)
                    // A closed session's capture stays pending only for the spots it still owes.
                    if (pendingSave?.spots == null && (pendingSave?.change ?: 0L) <= flushedLayoutChanges) pendingSave = null
                }
            }
    }

    /**
     * Writes [layout] with the policy it was captured under, then records the outcome. A user move replaces; anything automatic is written
     * only while storage still holds the record this session read or last wrote, so a restored default or a game-opened pane cannot replace
     * a newer arrangement another tab saved. A conflict is a completed write too: storage kept another tab's record, so this session owes
     * nothing for this layout. False only when storage could not be reached, leaving the change pending for the retry.
     */
    private suspend fun storeLayout(
        layout: String,
        policy: WritePolicy,
        edit: LayoutEdit,
        saveLayout: suspend (String) -> Boolean,
        saveLayoutIfMatches: suspend (String?, String) -> ConditionalWriteResult,
    ): Boolean {
        val outcome =
            when (policy) {
                WritePolicy.Replace -> {
                    if (saveLayout(layout)) ConditionalWriteResult.Applied else ConditionalWriteResult.Failed
                }

                WritePolicy.Conditional -> {
                    // Under the save lock, so a capture that waited behind an earlier save compares against the row that save advanced to.
                    saveLayoutIfMatches(storedLayout, layout)
                }
            }
        when (outcome) {
            ConditionalWriteResult.Failed -> {
                return false
            }

            ConditionalWriteResult.Applied -> {
                storedLayout = layout
                // The user's move is in storage, so it no longer authorises anything: the next automatic change compares instead.
                if (policy == WritePolicy.Replace) confirmUserEdit(edit)
            }

            ConditionalWriteResult.Conflicted -> {
                Unit
            }
        }
        confirmedLayout = ConfirmedLayout(layout, policy)
        return true
    }

    /** The policy a capture writes under now: an edit storage already accepted may not replace again, only compare. */
    private fun policyAtWrite(
        policy: WritePolicy,
        edit: LayoutEdit,
    ): WritePolicy = if (policy == WritePolicy.Replace && edit.version <= confirmedUserEditVersion) WritePolicy.Conditional else policy

    /**
     * Retires the edit a replacing write stored: its version, and - unless a pass or close reset the baseline, or a newer edit is
     * pending - the capture as the baseline, so a later game change compares against the user's move.
     */
    private fun confirmUserEdit(edit: LayoutEdit) {
        confirmedUserEditVersion = maxOf(confirmedUserEditVersion, edit.version)
        // A pass or close set the baseline after this capture: folding it back would undo what that set, and re-latch as an edit.
        if (hasUserEdit || edit.baselineSeq < baselineSetSequence) return
        lastProgrammaticLayout = edit.captured.withPlacedBounds(lastProgrammaticLayout?.windows.orEmpty().associate { it.id to it.bounds })
        lastLatchedUserLayout = null
    }

    private fun PersistedApplicationLayout.withPlacedBounds(placedById: Map<String, WindowBounds?>) =
        copy(windows = windows.map { it.placedAt(placedById[it.id]) })

    /** Mirror windows never reach the saved layout: a closed mirror must not come back as a placeholder after restart. */
    private fun PersistedApplicationLayout.withoutMirrors() = copy(windows = windows.mapNotNull { it.withoutMirrors() })

    private fun PersistedWindow.withoutMirrors(): PersistedWindow? {
        val newRoot = root?.withoutMirrors()
        if (root != null && newRoot == null) return null
        val newMaximizedRoot = maximizedSavedRoot?.withoutMirrors()
        val newMaximizedDockable = maximizedDockable?.takeIf { !it.startsWith(GROUP_MIRROR_PREFIX) }
        return copy(root = newRoot, maximizedSavedRoot = newMaximizedRoot, maximizedDockable = newMaximizedDockable)
    }

    private fun PersistedNode.withoutMirrors(): PersistedNode? =
        when (this) {
            is PersistedNode.Leaf -> {
                if (dockableId.startsWith(GROUP_MIRROR_PREFIX)) null else this
            }

            is PersistedNode.Anchor -> {
                this
            }

            is PersistedNode.Tabs -> {
                val kept = tabs.filterNot { it.dockableId.startsWith(GROUP_MIRROR_PREFIX) }
                if (kept.isEmpty()) {
                    null
                } else {
                    copy(tabs = kept, selectedIndex = selectedIndex.coerceIn(0, kept.size - 1))
                }
            }

            is PersistedNode.Split -> {
                val newFirst = first.withoutMirrors()
                val newSecond = second.withoutMirrors()
                when {
                    newFirst == null && newSecond == null -> null
                    newFirst == null -> newSecond
                    newSecond == null -> newFirst
                    else -> copy(first = newFirst, second = newSecond)
                }
            }
        }

    private fun PersistedWindow.placedAt(bounds: WindowBounds?) =
        if (this.bounds == null && kind == FLOATING_WINDOW_KIND) copy(bounds = bounds) else this

    /** Writes a spot set under its capture's policy; false means unreachable, so the set is still owed. */
    private suspend fun storeSpots(
        spots: PendingSpots,
        saveSpots: suspend (String) -> Boolean,
        saveSpotsIfMatches: suspend (String?, String) -> ConditionalWriteResult,
    ): Boolean {
        val outcome =
            when (spots.policy) {
                WritePolicy.Replace -> if (saveSpots(spots.payload)) ConditionalWriteResult.Applied else ConditionalWriteResult.Failed

                // Inside the save lock, so it compares against the record the previous write advanced to.
                WritePolicy.Conditional -> saveSpotsIfMatches(storedSpots, spots.payload)
            }
        if (outcome == ConditionalWriteResult.Failed) return false
        if (outcome == ConditionalWriteResult.Applied) storedSpots = spots.payload
        return true
    }

    /**
     * Merges the spots storage holds behind this tab's pending ones before a write encodes them, while the restore never read that
     * record - or failed to, which leaves it just as unknown: only a change the user made may replace it. Both write policies need the
     * read, so a conditional write never compares against an unread [storedSpots] and retires a change storage still holds. False when
     * the read failed, leaving the record and the change alone.
     */
    private suspend fun mergeSavedSpotsBeforeFlush(loadSpots: suspend () -> String?): Boolean {
        if (spotsRestored) return true
        val saved =
            try {
                loadSpots()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                return false
            }
        spots.restore(saved)
        storedSpots = saved
        spotsRestored = true
        return true
    }

    /** The set to write after [mergeSavedSpotsBeforeFlush] fetched a record this tab never read, encoded again over the merged map. */
    private fun capturedSpotsAfterMerge(unread: Boolean): PendingSpots? {
        if (unread && spotsRestored) spots.markDirty()
        return capturedSpots()
    }

    /**
     * Writes the arrangement a close would otherwise take with it: the live dock once the restore has finished or a move shows, else the
     * recorded change, so the fallback cannot replace the saved arrangement. Only what storage lacks is written; automatic changes compare.
     */
    suspend fun flushPendingArrangement(
        saveLayout: suspend (String) -> Boolean,
        saveSpots: suspend (String) -> Boolean,
        saveLayoutIfMatches: suspend (String?, String) -> ConditionalWriteResult,
        saveSpotsIfMatches: suspend (String?, String) -> ConditionalWriteResult =
            { _, spots -> if (saveSpots(spots)) ConditionalWriteResult.Applied else ConditionalWriteResult.Failed },
        loadSpots: suspend () -> String? = { null },
    ) {
        saveMutex.withLock {
            val dock = state
            // Compare live with programmatic, not what an observer recorded: a move can beat both, and the latch carries an earlier one.
            val live = dock?.captureLayout()
            if (hasUserEditSinceBaseline(live)) latchUserEdit(live)
            val edited = hasUserEdit
            // Numbered with the capture: a move made during the spot read below must stay a newer edit than this flush's.
            val editVersion = userEditVersion
            val baselineSeq = programmaticSequence
            // The phase this capture belongs to: a restore finishing during the spot read below must not promote its fallback layout.
            val restorePending = !restoreFinished.isCompleted
            // Numbered with the capture, before the read below can suspend: a capture queued while it does must outlive this flush.
            val written = observedChanges
            val spotsDue = spots.isDirty() || hasUnconfirmedSpots()
            val unreadSpots = !spotsRestored
            // Before either path captures spots: an unread record must be read before a write replaces it, and a failed read leaves both alone.
            val spotsReadable = !spotsDue || mergeSavedSpotsBeforeFlush(loadSpots)
            if (dock != null && live != null && (!restorePending || edited)) {
                // Inside the lock, so a started write cannot land after this one; a later change waits for the debounced writer.
                val layout = DockingPersistence.encode(live.withoutMirrors())
                val spotsToSave = if (spotsReadable) capturedSpotsAfterMerge(unreadSpots) else null
                val policy = policyFor(edited)
                val edit = LayoutEdit(editVersion, baselineSeq, live)
                // Retained before writing, so a failed write leaves both parts pending: encoding spends the spot change, and a newer
                // capture keeps its place carrying the higher-versioned set.
                pendingSave =
                    pendingSave
                        ?.takeIf { it.change > written }
                        ?.let { it.copy(spots = newerSpots(it.spots, spotsToSave)) }
                        ?: PendingArrangement(layout, spotsToSave ?: pendingSave?.spots, written, policy, edit)
                val storedAlready = layoutStored(layout, policy)
                if (!storedAlready && !storeLayout(layout, policy, edit, saveLayout, saveLayoutIfMatches)) return
                if (storedAlready && policy == WritePolicy.Replace) confirmUserEdit(edit)
                // Storage holds the layout now, whichever branch wrote it: say so before the spots, so a queued capture cannot replay.
                flushedLayoutChanges = maxOf(flushedLayoutChanges, written)
                if (spotsToSave != null && !storeSpots(spotsToSave, saveSpots, saveSpotsIfMatches)) return
                pendingSave = pendingSave?.takeIf { it.change > written }
                if (spotsToSave != null) confirmSpots(spotsToSave)
                return
            }
            // The restore has not read the saved spots, so its fallback arrangement must not be written.
            // The user's close is independent: write its spots alone, merged behind the saved record.
            if (dock != null && restorePending && !edited && spotsDue) {
                if (!spotsReadable) return
                val spotsToSave = capturedSpotsAfterMerge(unreadSpots) ?: return
                if (!storeSpots(spotsToSave, saveSpots, saveSpotsIfMatches)) {
                    spots.markDirty()
                    return
                }
                confirmSpots(spotsToSave)
                return
            }
            val arrangement = pendingSave ?: return
            val policy = policyAtWrite(arrangement.policy, arrangement.edit)
            val storedAlready = layoutStored(arrangement.layout, policy)
            if (!storedAlready && !storeLayout(arrangement.layout, policy, arrangement.edit, saveLayout, saveLayoutIfMatches)) return
            if (storedAlready && policy == WritePolicy.Replace) confirmUserEdit(arrangement.edit)
            // Recorded before the spots write, so a spots failure cannot let a later undo look already stored and be skipped.
            flushedLayoutChanges = maxOf(flushedLayoutChanges, arrangement.change)
            var spotsToSave = arrangement.spots
            if (spotsToSave != null && !spotsReadable) return
            if (spotsToSave != null && unreadSpots) spotsToSave = capturedSpotsAfterMerge(true) ?: spotsToSave
            if (spotsToSave != null && !storeSpots(spotsToSave, saveSpots, saveSpotsIfMatches)) return
            if (pendingSave === arrangement) pendingSave = null
            // After the pending set is cleared, so confirmation only scrubs a newer capture.
            if (spotsToSave != null) confirmSpots(spotsToSave)
        }
    }
}

/**
 * The docking layout for a game connection, bridging [GameViewModel]'s window state into a
 * compose-docking [DockState].
 *
 * The view model stays the authority on which windows are open (the game and the sidebar open and
 * close them); the dock state owns only their arrangement. The bridge reconciles the two: a window
 * appearing in the view model's open list is docked (at its spot in the saved layout JSON when it
 * has one, else at a default derived from its game-announced location), and one disappearing is
 * undocked.
 * Closing from the dock's own chrome routes through [GameViewModel.closeWindow], so the window is
 * remembered hidden exactly as the old header close button did.
 *
 * The arrangement persists per character as JSON under [DOCK_LAYOUT_KEY], restored once the
 * character is identified and saved debounced on every change.
 *
 * [trailingActions] renders the title-bar buttons for a docked window (the library draws none of
 * its own); [windowContent] renders the window body, headerless, with the platform's window view.
 */
@OptIn(FlowPreview::class)
@Suppress("ktlint:compose:content-slot-reused")
@Composable
internal fun rememberGameDockState(
    viewModel: GameViewModel,
    trailingActions: @Composable (state: DockState, window: OpenGameWindow) -> Unit,
    windowContent: @Composable (window: OpenGameWindow) -> Unit,
    tabActions: @Composable (window: OpenGameWindow, hasUnreadText: Boolean) -> Unit = { _, _ -> },
    mirrors: StateFlow<List<OpenGameWindow>> = NO_MIRRORS,
): DockState {
    val dock = viewModel.dockSession
    val main by viewModel.mainWindowUiState.collectAsState()
    val windows by viewModel.windowUiStates.collectAsState()
    val mirrorNow by mirrors.collectAsState()

    val openWindows: Map<String, OpenGameWindow> = openGameWindows(main, windows, mirrorNow)
    val currentOpenWindows: State<Map<String, OpenGameWindow>> = rememberUpdatedState(openWindows)

    // The open set now, not as last composed: reconciles can outpace recomposition, and a stale set undocks the restored arrangement.
    fun liveOpenWindows(): Map<String, OpenGameWindow> =
        openGameWindows(viewModel.mainWindowUiState.value, viewModel.windowUiStates.value, mirrors.value)

    // Snapshot-state mirror read by the dockable specs' lambdas (title, actions, content), so a
    // registered dockable keeps rendering the live ui state without re-registration.
    val windowsByName = dock.windowsByName

    // Where windows were when they were closed, so reopening puts them back. Held here rather than
    // inside reconcile so it outlives the pass that filled it.
    val spots = dock.spots
    SideEffect {
        windowsByName.keys.retainAll(openWindows.keys)
        openWindows.forEach { (name, window) ->
            if (windowsByName[name] != window) {
                windowsByName[name] = window
            }
        }
    }

    dock.trailingActions = trailingActions
    dock.windowContent = windowContent
    dock.tabActions = tabActions

    DisposableEffect(dock) {
        dock.mounted = true
        onDispose { dock.mounted = false }
    }

    val state =
        remember(dock) {
            dock.state ?: DockState(
                // An emptied area holds its slot open so the next window lands back in it, but a
                // game screen should not carry a visible reminder of a column the user just
                // cleared. Hidden until a drag, the area costs nothing at all; picking up any
                // window brings its strip back to aim at, and dropping there restores the column
                // at the size it was.
                settings =
                    DockingSettings(
                        collapsedAnchorThickness = EMPTY_AREA_STRIP,
                        emptyAnchorVisibility = EmptyAnchorVisibility.WhileDragging,
                        // Tabbed windows put their tabs along the top, in place of the title bar
                        // rather than under the window: with the strip there, each tab already
                        // names its window, and a title bar above it would say the same thing
                        // twice. Top rather than TopAlways, so a window on its own keeps an
                        // ordinary title bar and only a group of them shows tabs at all.
                        defaultTabPreference = TabPreference.Top,
                    ),
                initialLayout = gameDockLayout(),
            ).also {
                // The builder's layout is programmatic: a close while the restore is pending must not save it over the character's.
                dock.state = it
                dock.markProgrammaticLayout()
            }
        }

    // Re-registers when the anchor changes, which is how a window that moved between areas takes its
    // new one: the registry is where the library reads a dockable's anchor from, so overwriting the
    // spec is the whole update. Registration is otherwise idempotent.
    fun registerWindow(
        name: String,
        anchor: AnchorId?,
    ) {
        val id = DockableId(name)
        if (state.registry[id]?.options?.anchor == anchor && state.registry.isRegistered(id)) return
        state.registry.register(
            DockableSpec(
                id = id,
                options =
                    DockableOptions(
                        closable = dockableIsClosable(name),
                        // Any window but main can be torn off into its own OS window, on a platform
                        // that has OS windows to tear it into - mobile does not, and the library
                        // gates its own drag-out gesture on the same capability flag.
                        //
                        // Main is excluded because it is the fixed point the areas are measured
                        // against: currentAnchorOf reads a window's area from which side of main it
                        // sits on, so floating main away would leave every other window reading as
                        // the centre and scramble the arrangement on the next reconcile.
                        floatable = name != MAIN_WINDOW_NAME && platformDockCapabilities.floatingWindows,
                        anchor = anchor,
                    ),
                title = {
                    val info =
                        windowsByName[name]
                            ?.uiState
                            ?.windowInfo
                            ?.value
                    // A subtitle arrives from the protocol with its separator baked in (" - [...]"),
                    // so plain concatenation renders the title bar the real client shows.
                    (info?.title ?: name) + (info?.subtitle ?: "")
                },
                canClose = {
                    // The dock close button is the old header close button: remember the window
                    // hidden so the game cannot reopen it unasked. The library removes the pane as
                    // soon as this returns, so record its spot while the tree still holds it.
                    viewModel.closeWindow(name)
                    dock.recordUserClose(state, name)
                    true
                },
                trailingActions = {
                    windowsByName[name]?.let { dock.trailingActions(state, it) }
                },
                // A tabbed window has no title bar to carry them (the strip replaces it), so the
                // strip carries the same buttons instead - drawn at its trailing edge for whichever
                // tab is selected, which is the window they would have acted on anyway.
                tabStripActions = {
                    windowsByName[name]?.let { dock.trailingActions(state, it) }
                },
                // Drawn inside the tab itself, for every tab rather than just the selected one:
                // this is where a window that is out of sight says it has something to show.
                tabActions = {
                    windowsByName[name]?.let { window ->
                        dock.tabActions(window, rememberHasUnreadText(state, window))
                    }
                },
                content = {
                    windowsByName[name]?.let { dock.windowContent(it) }
                },
            ),
        )
    }

    DisposableEffect(state) {
        // Main carries no anchor: it belongs to no area, and a carrier would stop the center's
        // placeholder from ever being restored.
        registerWindow(MAIN_WINDOW_NAME, anchor = null)
        onDispose {
            state.registry.unregister(DockableId(MAIN_WINDOW_NAME))
        }
    }

    // The dock's focus follows into the view model's selected window (scroll macros and find act
    // on it), alongside the in-content press handler that was already there.
    LaunchedEffect(state, viewModel) {
        snapshotFlow { state.activeDockable }
            .filterNotNull()
            .collect { viewModel.selectWindow(it.value) }
    }

    // The dock's own layout observer, on the dock's scope: a user change is latched so a later reconcile keeps it out of its baseline.
    LaunchedEffect(state) {
        launch(dock.scope.coroutineContext) {
            if (dock.editObserverStarted) return@launch
            dock.editObserverStarted = true
            snapshotFlow { state.layout }.collect {
                dock.noteLiveLayout(state.captureLayout())
            }
        }
    }

    LaunchedEffect(state, viewModel) {
        val restoreFinished = dock.restoreFinished
        coroutineScope {
            // On the dock's own scope: a switch must not reload an old arrangement or drop a save, nor a Disconnect cancel the restore.
            launch(dock.scope.coroutineContext) {
                if (dock.restoreStarted) return@launch
                dock.restoreStarted = true
                viewModel.connectedCharacterId.filterNotNull().first()
                // The view model restores the character's open windows off that same emission, and
                // nothing orders the two. Wait for its list before reconciling: the reconcile below
                // undocks every window the saved arrangement names that is not open, so running it
                // against a list that has not been filled in yet throws the arrangement away and
                // then saves the wreckage over it a second later. Bounded like the gate below.
                if (withTimeoutOrNull(dock.characterWait) { viewModel.awaitWindowsRestored() } == null) {
                    Logger.w { "Window restore still running after ${dock.characterWait}; docking against it" }
                }
                // A failed read costs the layout only; a failed spot read leaves the record unknown, so no save may replace it.
                // As a programmatic pass, so a detached pane the reconcile opens waits for the platform's placement, not a user move.
                // Only an arrangement storage actually returned is already saved.
                dock.restoreFromStorage(state, viewModel::loadDockLayout, viewModel::loadDockSpots, { liveOpenWindows() }, ::registerWindow)
                restoreFinished.complete(Unit)
                dock.saveArrangement(
                    viewModel::saveDockLayout,
                    viewModel::saveDockSpots,
                    viewModel::saveDockLayoutIfMatches,
                    viewModel::saveDockSpotsIfMatches,
                    viewModel::loadDockSpots,
                )
            }
            // Hold the first layout pass for the restore, so early windows do not flash into
            // default spots only to be replaced - but only for a bounded moment, so a session
            // whose character is identified slowly (or never) still lays out.
            launch {
                withTimeoutOrNull(dock.characterWait) { restoreFinished.await() }
                // A pass here only rearranges what the programmatic code owns; a layout that differs
                // from it afterwards is the user's own move.
                dock.programmaticLayout { reconcile(state, liveOpenWindows(), ::registerWindow, spots, dock.userIntent) }
                merge(
                    snapshotFlow { currentOpenWindows.value }.map { },
                    // A drop can re-dock a window the game closed mid-drag; a Docked event is the
                    // only signal (the open set did not change), so reconcile on those too.
                    state.events
                        .filterIsInstance<DockingEvent.Docked>()
                        .filter { !it.isTemporary }
                        .map { },
                ).collect {
                    dock.programmaticLayout { reconcile(state, liveOpenWindows(), ::registerWindow, spots, dock.userIntent) }
                }
            }
            // A detached window's own close button is the OS one, which drops the window's contents
            // from the layout without going through the close veto the dock header's button does.
            // The view model would still have them open, and the next reconcile pass would dock them
            // straight back into the main window - closing a detached window would look like it
            // jumped back into the dock. Route them through the view model instead, so it hides them
            // exactly as closing a docked window does.
            //
            // A floating window also disappears when its last window is dragged back into the dock,
            // which is indistinguishable from here. The still-docked check tells the two apart: a
            // dragged-out window is somewhere else in the layout by the time it settles, a closed one
            // is nowhere at all.
            launch {
                var detached = emptyMap<WindowId, List<DockableId>>()
                snapshotFlow { state.layout }.collect { layout ->
                    val current =
                        layout.floatingWindows.associate { window ->
                            window.id to
                                window.allTrees.flatMap { it.dockableIds() }
                        }
                    (detached.keys - current.keys).forEach { closed ->
                        detached[closed]
                            ?.filterNot { state.isOpen(it) }
                            ?.forEach { viewModel.closeWindow(it.value) }
                    }
                    detached = current
                }
            }
        }
    }

    return state
}

@Composable
internal fun MirroredWindowContent(
    source: PanelSource,
    window: OpenGameWindow,
) {
    val defaultStyle = LocalBaseStyle.current.toStyleDefinition()
    val menuData by source.menuData.collectAsState()
    SideEffect { GroupMirrorProfiling.recomposed() }
    val panel = (window.uiState.data as? PanelWindowData)?.panelData
    LaunchedEffect(window) { GroupMirrorProfiling.watchPanel(panel?.objects) { source.characterName.value } }
    WindowView(
        modifier = Modifier.fillMaxSize(),
        uiState = window.uiState,
        canHide = false,
        defaultStyle = defaultStyle,
        isSelected = false,
        openWindows = emptyList(),
        menuData = menuData,
        onActionClick = source::onWindowAction,
        onCloseClick = {},
        onOpenWindowSettings = {},
        onSelect = {},
        scrollEvents = emptyList(),
        handledScrollEvent = {},
        showHeader = false,
        clearStream = {},
    )
}

/**
 * A game window's body inside the dock area. Headerless: the dock header carries the title, the
 * drag handle, and the platform's window actions. Reads its inputs from the view model here (rather
 * than capturing them at the call site) so the content lambda registered with the dock state stays
 * one stable instance.
 */
@Suppress("ktlint:compose:vm-forwarding-check")
@Composable
internal fun DockedWindow(
    viewModel: GameViewModel,
    window: OpenGameWindow,
) {
    if (window.source != null) {
        MirroredWindowContent(window.source, window)
        return
    }
    val defaultStyle = LocalBaseStyle.current.toStyleDefinition()
    val menuData by viewModel.menuData.collectAsState()
    val openWindows by viewModel.openWindows.collectAsState(emptyList())
    val selectedWindow by viewModel.selectedWindow.collectAsState()
    val scrollEvents by viewModel.scrollEvents.collectAsState()
    WindowView(
        modifier = Modifier.fillMaxSize(),
        uiState = window.uiState,
        canHide = !window.isMain,
        defaultStyle = defaultStyle,
        isSelected = selectedWindow == window.name,
        openWindows = openWindows,
        menuData = menuData,
        onActionClick = viewModel::onWindowAction,
        onCloseClick = { viewModel.closeWindow(window.name) },
        onOpenWindowSettings = { viewModel.requestEditWindowSettings(window.name) },
        onSelect = { viewModel.selectWindow(window.name) },
        scrollEvents = scrollEvents,
        handledScrollEvent = viewModel::handledScrollEvent,
        showHeader = false,
        clearStream = { viewModel.clearStream(window.name) },
    )
}

/**
 * Puts the character's saved arrangement back: decodes [saved] over the layout, restores any area
 * it does not carry, and reconciles the result against [openWindows].
 *
 * [openWindows] must be the character's restored window list, not an empty or partial one.
 * [reconcile] cannot tell a window the user closed from one that has not been restored yet, so it
 * undocks everything the arrangement names that is not in the set - and the debounced save then
 * writes the wreckage over the arrangement a second later. That is why the caller waits on
 * [GameViewModel.awaitWindowsRestored] before getting here.
 *
 * Returns whether [saved] named an arrangement that was read back, which is when storage already
 * holds the result; a session with no saved layout (or an unreadable one) still owes its default.
 */
internal fun applyRestoredLayout(
    state: DockState,
    saved: String?,
    openWindows: Map<String, OpenGameWindow>,
    registerWindow: (String, AnchorId?) -> Unit,
    spots: DockSpotMemory,
    userIntent: DockUserIntent = DockUserIntent {},
): Boolean {
    var restored = false
    if (saved != null) {
        runCatching { DockingPersistence.decode(saved) }
            .onSuccess {
                state.restoreLayout(
                    it,
                    // Detached windows come back detached, at the size and screen position they
                    // were left at - the layout JSON carries both. On a platform with no OS windows
                    // to put them back in, their contents are grafted into the main window instead,
                    // which is also how a layout detached on the desktop opens on a phone.
                    mergeFloatingWindows = !platformDockCapabilities.floatingWindows,
                )
                restored = true
            }.onFailure { Logger.w(it) { "Discarding unreadable dock layout" } }
    }
    // A restore replaces the layout the builder made, so a character whose JSON was saved before
    // the areas were declared comes back without them - and would have nowhere to drop a window.
    // Put back whichever are missing; each call is a no-op when the area is already there, whether
    // as a placeholder or as windows the character has in it.
    state.ensureAnchor(LEFT_ANCHOR, DockRegion.West, SIDE_COLUMN_PROPORTION)
    state.ensureAnchor(RIGHT_ANCHOR, DockRegion.East, SIDE_COLUMN_PROPORTION)
    state.ensureAnchor(CENTER_ANCHOR, DockRegion.North, BAND_PROPORTION)
    // A restored layout retains a leaf for every window it remembers, including ones that are
    // closed right now; reconcile immediately so they never render as placeholders. This also
    // re-docks anything a late restore displaced, when the bounded wait in the bridge gave up and
    // laid windows out first.
    reconcile(state, openWindows, registerWindow, spots, userIntent)
    return restored
}

/**
 * Brings the dock state in line with the view model's open windows: registers and docks the ones
 * that opened, undocks the ones that closed. Never touches a window that is both open and docked,
 * so a user arrangement is left alone.
 *
 * Registration also keeps each window's anchor pointed at the area it is in right now, which is why
 * this runs on every drop as well as on every open and close: the anchor a docked window carries is
 * the area it sits in, and only a window that is not docked yet falls back to the one its
 * announcement asked for. That is what makes the placeholder the library restores land where the
 * user last had the window, rather than where the game first put it.
 */
internal fun reconcile(
    state: DockState,
    openWindows: Map<String, OpenGameWindow>,
    registerWindow: (String, AnchorId?) -> Unit,
    spots: DockSpotMemory,
    userIntent: DockUserIntent = DockUserIntent {},
) {
    val leaving = dockedIds(state.layout).filter { it.value != MAIN_WINDOW_NAME && it.value !in openWindows }
    // Every spot is read off the tree as it stands before any of them leaves it. Undocking as we
    // went had the second window of a pair record its neighbours from a tree the first had already
    // been taken out of, so both ended up describing an arrangement that never existed.
    leaving.associate { it.value to rememberedSpotOf(state, it.value) }.forEach { (name, spot) ->
        // A pane the user closed is their own spot change, so its set replaces; one the game closed stays conditional.
        userIntent.consumeClosed(name, spots.remember(name, spot))
    }
    leaving.forEach { state.undock(it) }

    val mainWindow = state.layout.mainWindow
    val tree = mainWindow.arrangement
    openWindows.forEach { (name, window) ->
        val anchor =
            when {
                name == MAIN_WINDOW_NAME -> null

                // A detached window is alone in a window of its own, where the area it came from
                // means nothing. Carrying the anchor there would have the library hold the area's
                // slot open inside the detached window when the window leaves it - a placeholder
                // for a column that is not there, keeping an empty OS window on screen. It takes
                // its area back from the tree the moment it is docked in the main window again.
                isDetached(state, name) -> null

                else -> tree?.let { currentAnchorOf(it, name) } ?: window.location.anchor
            }
        registerWindow(name, anchor)
    }

    val pending = openWindows.filterKeys { !state.isOpen(DockableId(it)) }.toMutableMap()
    // Windows are put back by their remembered spots first, and in whatever order those become
    // usable: closing a pair and reopening it leaves each of them waiting on the other, and the one
    // that can be placed goes first so the other has something to be placed against. A spot is only
    // spent when it is used, so a window that never gets its chance this pass keeps it for the next.
    while (true) {
        val placeable =
            pending.keys.firstNotNullOfOrNull { name ->
                spots.peek(name)?.let { spot ->
                    when {
                        // Company it can rejoin comes first; a new window is for one that was alone.
                        placementFromMemory(spot, state.layout) != null -> name to placementFromMemory(spot, state.layout)

                        spot.detached && platformDockCapabilities.floatingWindows -> name to null

                        else -> null
                    }
                }
            } ?: break
        val (name, placement) = placeable
        val spot = spots.spend(name)
        userIntent.consumeOpened(name, spot != null)
        if (placement == null) {
            detachWindow(state, name, spot?.bounds)
        } else {
            state.dock(DockableId(name), placement.target, placement.region, placement.proportion)
            // Docking Center appends to the strip, so a window that was not last has to be moved
            // back to its own place in it.
            spot?.tabIndex?.let { restoreTabIndex(state, name, it) }
        }
        pending.remove(name)
    }

    pending.forEach { (name, window) ->
        if (opensDetached(window)) {
            detachWindow(state, name)
        } else {
            val placement =
                defaultPlacement(
                    name = name,
                    location = window.location,
                    layout = state.layout,
                    openWindows = openWindows,
                )
            state.dock(DockableId(name), placement.target, placement.region, placement.proportion)
        }
        // Reconcile even when the open spends no spot: a pending intent would let a later game close and reopen spend another tab's.
        userIntent.consumeOpened(name, false)
    }
    // Nothing left to place: an open intent still held names a pane already docked, so retire it before a game close spends it.
    openWindows.keys.forEach { userIntent.consumeOpened(it, false) }
    closeEmptyDetachedWindows(state)
}

/**
 * Closes detached windows with no game window left in them.
 *
 * A window still carries its area anchor at the moment it is torn off, so the first window to leave
 * a detached window can leave an area placeholder behind in it, and a window holding nothing but a
 * placeholder is an empty frame on screen that the user cannot get anything back into. [reconcile]
 * stops the anchor being carried once a window is detached, which heads this off for everything
 * afterwards; this covers the gap before that pass has run - reattaching a window the instant it was
 * detached, in particular.
 */
internal fun closeEmptyDetachedWindows(state: DockState) {
    state.layout.floatingWindows
        .filter { window -> window.root?.dockableIds().isNullOrEmpty() }
        .forEach { state.closeWindow(it.id) }
}

/**
 * Whether [window] has had text arrive while it was hidden behind another tab.
 *
 * The flag latches: it goes true on the first line that lands while the tab is in the background and
 * stays true until the tab is shown again. That is what keeps a busy stream off the tab strip - the
 * collector runs in a coroutine rather than as a composition read, so a window taking a hundred
 * lines a second recomposes the strip once, when the flag first flips, rather than once a line.
 *
 * A window that is on screen is never unread, whether it is a lone pane, one of several in a split,
 * or the selected tab of a group: the user can see it, so there is nothing to announce. Only a
 * stream can be unread; a panel is a fixed layout of widgets with no text arriving behind it.
 */
@Composable
internal fun rememberHasUnreadText(
    state: DockState,
    window: OpenGameWindow,
): Boolean {
    val stream = (window.uiState.data as? StreamWindowData)?.stream ?: return false
    val hidden = isHiddenTab(state, window.name)
    var unread by remember(stream) { mutableStateOf(false) }
    LaunchedEffect(stream, hidden) {
        if (!hidden) {
            // On screen: anything that arrived while it was hidden has now been seen.
            unread = false
            return@LaunchedEffect
        }
        stream.lines
            .map { lines -> lines.lastOrNull()?.serialNumber }
            .distinctUntilChanged()
            // The buffer as it stands when the tab goes into the background is not news; only what
            // arrives after that is.
            .drop(1)
            .collect { unread = true }
    }
    return unread
}

/**
 * The dot on a tab whose window has taken text since it was last on screen.
 *
 * Drawn inside the tab, beside its title, and only while the window is hidden behind another tab -
 * a window you can see needs no telling. Small and dim on purpose: it marks a window as worth a
 * look, and several of them at once should still read as a tab strip rather than an alarm, which is
 * what [tint] should be chosen for.
 */
@Composable
internal fun TabActivityDot(
    hasUnreadText: Boolean,
    tint: Color,
) {
    // The slot is held open whether or not the dot is in it. A tab that grew when its window took
    // text would shove the rest of the strip sideways, and the tab someone was reaching for would
    // slide out from under the pointer exactly when a window started being busy.
    Box(Modifier.padding(start = 6.dp).size(7.dp)) {
        if (hasUnreadText) {
            Image(
                modifier = Modifier.fillMaxSize(),
                painter = painterResource(Res.drawable.circle_filled),
                colorFilter = ColorFilter.tint(tint),
                contentDescription = "New text",
            )
        }
    }
}

/**
 * Whether [name] is a tab with another tab in front of it - open, but with nothing of it on screen.
 *
 * Only a tab group can hide a window. A window sharing a split has neighbours but is still visible,
 * and a lone one plainly is, so neither counts.
 */
internal fun isHiddenTab(
    state: DockState,
    name: String,
): Boolean {
    val id = DockableId(name)
    val root =
        state.layout.windows
            .firstNotNullOfOrNull { window ->
                window.arrangement?.takeIf { it.containsDockable(id) }
            } ?: return false
    val tabs = root.tabsContaining(id) ?: return false
    return tabs.selectedTab.dockableId != id
}

/** The tab group [id] is in, or null when it is not tabbed with anything. */
private fun DockNode.tabsContaining(id: DockableId): DockNode.Tabs? =
    when (this) {
        is DockNode.Tabs -> takeIf { tabs.any { tab -> tab.dockableId == id } }
        is DockNode.Split -> first.tabsContaining(id) ?: second.tabsContaining(id)
        is DockNode.Leaf, is DockNode.Anchor -> null
    }

/**
 * Tears [name] off into its own OS window. A no-op where the platform has no floating windows, or
 * for a window that is not floatable (main).
 *
 * The library sizes and places the new window itself when it is not told where to put one, which is
 * what this wants: a window detached from a menu has no drag to take a position from, unlike one
 * dragged out of the dock.
 */
internal fun detachWindow(
    state: DockState,
    name: String,
    bounds: WindowBounds? = null,
) {
    state.moveToNewWindow(DockableId(name), bounds)
}

/**
 * Puts a detached window back into the main window, in the spot a window of its kind would open in.
 *
 * That is [defaultPlacement], the same rule [reconcile] uses for a window with no saved dock spot,
 * so reattaching lands the window back in its announced area - filling the area's empty slot if the
 * user left one, or stacking onto whatever is already there. A detached window sits in no area (it
 * is not in the main window's tree to be measured against main at all), so there is no arrangement
 * to preserve and the announced spot is the best answer available.
 */
internal fun redockIntoMainWindow(
    state: DockState,
    window: OpenGameWindow,
    openWindows: Map<String, OpenGameWindow>,
) {
    val placement =
        defaultPlacement(
            name = window.name,
            location = window.location,
            layout = state.layout,
            openWindows = openWindows,
        )
    state.dock(DockableId(window.name), placement.target, placement.region, placement.proportion)
    closeEmptyDetachedWindows(state)
}

/**
 * Puts a window that has just rejoined a tab strip back at the index it had. Docking appends, so
 * without this a window that was first of four comes back fourth.
 */
private fun restoreTabIndex(
    state: DockState,
    name: String,
    index: Int,
) {
    val id = DockableId(name)
    val window = state.layout.windows.firstOrNull { it.containsDockable(id) } ?: return
    val tabs = window.arrangement?.tabsContaining(id) ?: return
    val from = tabs.tabs.indexOfFirst { it.dockableId == id }
    val to = index.coerceIn(0, tabs.tabs.lastIndex)
    if (from >= 0 && from != to) state.moveTab(tabs.id, from, to)
}

/** Whether [name] is currently in a detached window rather than the main one. */
internal fun isDetached(
    state: DockState,
    name: String,
): Boolean {
    val window = state.windowOf(DockableId(name))
    return window != null && window != WindowId.MAIN
}

/**
 * Whether a window with no saved spot opens in a window of its own rather than docked.
 *
 * The game asks for this with `location='detach'`, and the real client honours it - its saved
 * settings carry a detached window as `frame='float'` with its own size. We could not, until
 * windows could be detached at all, so a detached window was docked into the band above main with
 * everything else; now that it can have the window it asked for, it gets one.
 *
 * Only where the platform has OS windows to open, and never for main, which is the fixed point the
 * areas are measured against. Everywhere else the announcement falls back to what it did before, the
 * band above main, rather than being dropped.
 *
 * This is only the default. A character whose saved layout already knows the window is left where
 * they put it - [reconcile] places nothing that is already in the layout - so detaching is what the
 * game asks for on a window nobody has arranged yet, not something re-imposed on every connect.
 */
internal fun opensDetached(window: OpenGameWindow): Boolean =
    window.location == WindowLocation.DETACHED &&
        !window.isMain &&
        platformDockCapabilities.floatingWindows

/**
 * Where a window sat when it was closed, so that reopening can put it back there.
 *
 * The spot is described by its *neighbours* rather than by coordinates, because coordinates do not
 * survive the rest of the layout moving underneath them. What is remembered is which windows it was
 * split away from (or tabbed with), which side of them it was on, and how much of them it had. Reopen
 * it while those neighbours are all still docked and it goes back between the same windows at the
 * same size, wherever they have since been dragged to.
 *
 * Best effort, and one place it falls short: the size is a share of the neighbours that are still
 * there, so a window reopened next to fewer of them than it left is the size it would have been had
 * it never gone - which is right, but is not the same as the size it was when it closed.
 *
 * [siblings] empty with [detached] set is the other case: it was alone in a window of its own, and
 * reopens in one, at [bounds].
 */
internal data class RememberedSpot(
    val siblings: List<String>,
    val region: DockRegion,
    val proportion: Float,
    val detached: Boolean = false,
    val bounds: WindowBounds? = null,
    // Which tab it was, when it was one, so it rejoins the strip in its own place rather than at the end.
    val tabIndex: Int? = null,
)

/**
 * What the debounced save should write for the spots, or null when nothing has moved.
 *
 * Spots only ever change as part of a close or a reopen, and both of those move the layout, so the
 * same beat that saves the arrangement catches every change to them. Most layout changes are drags
 * and resizes, which change no spot at all, and the writer does not de-duplicate, so an unchanged
 * set is not worth a write.
 *
 * It takes the memory and nothing else on purpose. An earlier version bounded the map here against
 * the windows that were open or docked - which are precisely the two things a window that has just
 * been closed is not, so it deleted the spot of the window whose close the user was most likely to
 * undo, one second after they closed it. There is no set of live windows to be tempted by here.
 */
internal fun dockSpotsToSave(spots: DockSpotMemory): String? = if (spots.isDirty()) spots.encode() else null

/**
 * Where closed windows were, saved alongside the character's arrangement.
 *
 * Stored apart from the arrangement rather than folded into it, so an unreadable set of spots costs
 * only the memory, and every layout already saved still reads. The arrangement records where the
 * *open* windows are; this records the rest, so a window closed a fortnight ago still comes back
 * where its owner left it rather than where the game first put it.
 */
internal class DockSpotMemory {
    private val spots = mutableMapOf<String, RememberedSpot>()

    // Spots this session spent or forgot before the restore: a live removal, which the saved copy must not put back underneath it.
    private val removed = mutableSetOf<String>()
    private var dirty = false

    /**
     * Records where [name] was. A null [spot] means "nothing worth recording", which is not the same
     * as "forget what we knew": a window undocked from somewhere unrecognisable - or one the restore
     * pass sweeps up before it has been placed - keeps the spot it already had rather than losing it.
     */
    fun remember(
        name: String,
        spot: RememberedSpot?,
    ): Boolean {
        if (spot == null) return false
        removed.remove(name)
        val changed = spots[name] != spot
        if (changed) dirty = true
        // Re-inserted rather than replaced, so the map runs least- to most-recently recorded and
        // [trim] drops whichever nobody has touched in longest.
        spots.remove(name)
        spots[name] = spot
        trim()
        return changed
    }

    /** Drops [name]'s spot outright, for a window that is not coming back. */
    fun forget(name: String) {
        removed += name
        if (spots.remove(name) != null) dirty = true
    }

    /** Whether anything has changed since the last [encode]. */
    fun isDirty(): Boolean = dirty

    /**
     * Marks the recorded spots as worth writing again, for a caller whose [encode] was handed to a save that did not land: [encode] spent
     * the change, storage never took it.
     */
    fun markDirty() {
        dirty = true
    }

    /** Looks without spending. A spot survives a pass that could not use it. */
    fun peek(name: String): RememberedSpot? = spots[name]

    /** Spends a spot: it is good for the reopen that follows the close it came from, and no more. */
    fun spend(name: String): RememberedSpot? =
        spots.remove(name)?.also {
            removed += name
            dirty = true
        }

    fun encode(): String {
        dirty = false
        return json.encodeToString(spots.mapValues { it.value.toStored() })
    }

    /**
     * Reads [saved] in, keeping anything already recorded this session - a window closed while the
     * character was still being identified would otherwise have its spot wiped by the restore that
     * follows. Read entry by entry, so one unreadable spot costs only itself.
     *
     * What storage already holds is not a change to write: marking it dirty would make an untouched
     * tab rewrite its restored spots on close, over newer ones another tab saved for the same
     * character. A spot recorded before the restore keeps the dirty flag [remember] gave it.
     *
     * The saved copy goes behind this session's entries rather than beside them: [trim] drops from
     * the front, so a full saved record must not evict a spot this session has just recorded, nor
     * put back one it has already spent.
     */
    fun restore(saved: String?) {
        if (saved.isNullOrBlank()) return
        val entries =
            runCatching { json.decodeFromString<Map<String, JsonElement>>(saved) }
                .onFailure { Logger.w(it) { "Discarding unreadable dock spots" } }
                .getOrNull() ?: return
        val live = spots.toMap()
        spots.clear()
        entries.forEach { (name, element) ->
            if (name in live || name in removed) return@forEach
            runCatching { json.decodeFromJsonElement<StoredSpot>(element).toSpot() }
                .onSuccess { spot -> spot?.let { spots[name] = it } }
                .onFailure { Logger.w(it) { "Discarding unreadable dock spot for $name" } }
        }
        spots.putAll(live)
        trim(markDirty = false)
    }

    /**
     * Forgets the least recently recorded spots once there are more than [MAX_SPOTS] of them.
     *
     * Bounded by count rather than by which windows still exist, because a window that has just been
     * closed exists nowhere: it is gone from the view model's open list and undocked from the layout
     * in the same breath. Pruning against "open or docked" therefore deleted the spot of the very
     * window that had just been closed, on the debounced save a second later - which is every close
     * a user is likely to undo.
     */
    private fun trim(markDirty: Boolean = true) {
        while (spots.size > MAX_SPOTS) {
            val oldest = spots.keys.firstOrNull() ?: break
            spots.remove(oldest)
            if (markDirty) dirty = true
        }
    }

    private companion object {
        // Lenient on the way in: a field added by a later build must cost that one spot at worst,
        // and preferably nothing at all. The library's own persistence reads its layouts the same way.
        val json = Json { ignoreUnknownKeys = true }

        // Far more than the windows a character has, so nothing is dropped in practice; this only
        // stops a client that runs for years growing the saved blob without limit.
        const val MAX_SPOTS = 128
    }
}

/**
 * [RememberedSpot] as it is written to disk. A shape of our own rather than the library's types
 * annotated, so a rename there cannot quietly invalidate what characters have saved; [DockRegion] is
 * stored by name and anything unrecognised reads back as no spot at all.
 */
@Serializable
internal data class StoredSpot(
    val siblings: List<String> = emptyList(),
    val region: String,
    val proportion: Float,
    val detached: Boolean = false,
    val x: Float? = null,
    val y: Float? = null,
    val width: Float? = null,
    val height: Float? = null,
    val tabIndex: Int? = null,
) {
    fun toSpot(): RememberedSpot? {
        val dockRegion = DockRegion.entries.firstOrNull { it.name == region } ?: return null
        val bounds =
            if (x != null && y != null && width != null && height != null) {
                WindowBounds(x, y, width, height)
            } else {
                null
            }
        return RememberedSpot(siblings, dockRegion, proportion, detached, bounds, tabIndex)
    }
}

private fun RememberedSpot.toStored(): StoredSpot =
    StoredSpot(
        siblings = siblings,
        region = region.name,
        proportion = proportion,
        detached = detached,
        x = bounds?.x,
        y = bounds?.y,
        width = bounds?.width,
        height = bounds?.height,
        tabIndex = tabIndex,
    )

/**
 * Where [name] is sitting right now, in the terms [RememberedSpot] keeps, or null when there is
 * nothing worth remembering - it is alone in the layout, or not docked at all.
 */
internal fun rememberedSpotOf(
    state: DockState,
    name: String,
): RememberedSpot? {
    val id = DockableId(name)
    // Whichever window it is in, not just the main one: a window torn off with company remembers
    // that company, so reopening puts it back beside them in the same torn-off window rather than
    // opening a second one on top of the first.
    val window = state.layout.windows.firstOrNull { it.containsDockable(id) } ?: return null
    val detached = window.id != WindowId.MAIN
    val tree = window.arrangement
    val neighbours =
        tree?.let {
            // Tabbed with others: back into the same strip beats any split it happens to sit in.
            it.tabsContaining(id)?.let { tabs ->
                val others = tabs.tabs.map { tab -> tab.dockableId.value }.filter { other -> other != name }
                if (others.isNotEmpty()) {
                    RememberedSpot(
                        siblings = others,
                        region = DockRegion.Center,
                        proportion = 0.5f,
                        tabIndex = tabs.tabs.indexOfFirst { tab -> tab.dockableId == id }.takeIf { index -> index >= 0 },
                    )
                } else {
                    null
                }
            } ?: it.splitSpotOf(id)
        }
    return when {
        neighbours != null -> neighbours.copy(detached = detached, bounds = window.bounds.takeIf { detached })

        // Alone in a window of its own: the window itself is the thing to remember.
        detached -> RememberedSpot(emptyList(), DockRegion.Center, 0.5f, detached = true, bounds = window.bounds)

        else -> null
    }
}

/** The split this leaf is a direct child of, described from the leaf's side of it. */
private fun DockNode.splitSpotOf(id: DockableId): RememberedSpot? {
    if (this !is DockNode.Split) return null
    val firstIsIt = first.let { it is DockNode.Leaf && it.dockableId == id }
    val secondIsIt = second.let { it is DockNode.Leaf && it.dockableId == id }
    return when {
        firstIsIt -> {
            RememberedSpot(
                siblings = second.dockableIds().map { it.value },
                region = if (orientation == SplitOrientation.Horizontal) DockRegion.West else DockRegion.North,
                proportion = proportion,
            )
        }

        secondIsIt -> {
            RememberedSpot(
                siblings = first.dockableIds().map { it.value },
                region = if (orientation == SplitOrientation.Horizontal) DockRegion.East else DockRegion.South,
                proportion = 1f - proportion,
            )
        }

        else -> {
            first.splitSpotOf(id) ?: second.splitSpotOf(id)
        }
    }
}

/**
 * Turns a remembered spot back into a placement, or null when it cannot be honoured right now -
 * every neighbour has since been closed, or none of them is in a live tree yet, so there is nothing
 * to sit beside. The caller keeps the spot in that case and tries again, which is what lets a pair
 * of windows closed together be reopened together.
 */
internal fun placementFromMemory(
    spot: RememberedSpot,
    layout: DockLayout,
): DockPlacement? {
    if (spot.siblings.isEmpty()) return null
    // The live tree only. A target naming something that is only in a window's pre-maximize tree
    // cannot be resolved when the dock comes to apply it, and an unresolvable target is dropped
    // silently - the window would simply not appear.
    val window =
        layout.windows.firstOrNull { candidate ->
            candidate.root?.let { root -> spot.siblings.any { root.containsDockable(DockableId(it)) } } == true
        } ?: return null
    val tree = window.root ?: return null
    val surviving = spot.siblings.map { DockableId(it) }.filter { tree.containsDockable(it) }
    if (surviving.isEmpty()) return null
    // Back into the tab strip: docking Center onto a member is what appends a tab.
    if (spot.region == DockRegion.Center) {
        return DockPlacement(DockTarget.OnDockable(surviving.first()), DockRegion.Center, spot.proportion)
    }
    val node = tree.smallestNodeHolding(surviving.toSet()) ?: return null
    // The proportion goes back unscaled even when only some of the siblings are left, which looks
    // wrong and is not: the space a closed window had was already given to the ones that remain, so
    // what survives fills the same extent the whole group did. Taking the old share of it puts the
    // window back at the size it had. Scaling it to the survivors was tried and made the window grow.
    return DockPlacement(DockTarget.OnNode(window.id, node.id), spot.region, spot.proportion)
}

/**
 * The window's arrangement: the tree it would show if nothing were maximized. Maximizing swaps the
 * real tree out for the maximized dockable alone and keeps the arrangement in `savedRoot`, so this is
 * what to read when the question is where windows sit relative to one another.
 */
internal val DockWindow.arrangement: DockNode?
    get() = maximized?.savedRoot ?: root

/**
 * Every tree the window holds - the live one and, while maximized, the arrangement underneath it.
 * What to read when the question is merely whether a window is in here somewhere.
 */
internal val DockWindow.allTrees: List<DockNode>
    get() = listOfNotNull(root, maximized?.savedRoot)

/** Whether this window holds [id] in any of its trees. */
internal fun DockWindow.containsDockable(id: DockableId): Boolean = allTrees.any { it.containsDockable(id) }

/** Where [reconcile] puts a window with no saved dock spot. */
internal data class DockPlacement(
    val target: DockTarget,
    val region: DockRegion,
    val proportion: Float,
)

/**
 * The default spot for a window, derived from the area its announcement asks for. Three cases, in
 * order:
 *
 * 1. The area is holding a placeholder, because the user emptied it earlier. [DockTarget.Anchor]
 *    drops the window straight into that slot, so the area reopens exactly where it was.
 * 2. The area has windows in it. The new one stacks onto the last of them (columns stack downward,
 *    the band above main extends rightward), which is how the real client fills its panel columns.
 * 3. The area is missing from the tree altogether, which now only happens to a layout saved before
 *    the areas were declared up front. It opens with a fresh split: side columns at the window
 *    root, outside everything, and the band directly off the main window.
 *
 * Which windows are "in" an area is read from where they sit in the tree right now, not from the
 * location they were seeded with: drag a window out of the left column and it stops attracting its
 * old dock-mates there, while one dragged in starts attracting them. [reconcile] keeps each
 * window's registered anchor in step with that, so the placeholder the library restores is the one
 * for the area the user last had the window in. The main window belongs to no area; it is the fixed
 * point the areas are measured against, so it takes the center and ignores [location] entirely.
 */
internal fun defaultPlacement(
    name: String,
    location: WindowLocation,
    layout: DockLayout,
    openWindows: Map<String, OpenGameWindow>,
): DockPlacement {
    if (name == MAIN_WINDOW_NAME) {
        return DockPlacement(DockTarget.Root(), DockRegion.Center, BAND_PROPORTION)
    }
    val mainWindow = layout.mainWindow
    val tree = mainWindow.arrangement
    val mainId = DockableId(MAIN_WINDOW_NAME)
    val anchor = location.anchor
    if (tree != null && tree.holdsAnchor(anchor)) {
        // Region and proportion are ignored for an anchor target: the placeholder names the slot.
        return DockPlacement(DockTarget.Anchor(anchor), DockRegion.Center, BAND_PROPORTION)
    }
    val neighbors =
        if (tree != null) {
            openWindows.keys.filter { other ->
                other != name && other != MAIN_WINDOW_NAME && currentAnchorOf(tree, other) == anchor
            }
        } else {
            emptyList()
        }
    if (tree != null && neighbors.isNotEmpty()) {
        val region =
            when (anchor) {
                LEFT_ANCHOR, RIGHT_ANCHOR -> DockRegion.South
                else -> DockRegion.East
            }
        // One of N, where N counts the area's windows once this one has joined them. The library
        // reads a proportion as the newcomer's share, so splitting the area as a whole hands it
        // exactly that and leaves the rest of the area to divide what remains in the ratio it
        // already had - which is what makes a column of windows opened this way come out even, and
        // what keeps a column the user has since adjusted in the proportions they chose.
        //
        // Splitting the area's *last window* instead is what made the first window twice the size
        // of the second, four times the third, and so on: each newcomer halved whatever it landed
        // on rather than taking a share of the whole.
        val share = 1f / (neighbors.size + 1)
        val areaNode = tree.smallestNodeHolding(neighbors.map { DockableId(it) }.toSet())
        if (areaNode != null) {
            return DockPlacement(DockTarget.OnNode(mainWindow.id, areaNode.id), region, share)
        }
        // The area is scattered rather than sitting in a subtree of its own, so there is nothing to
        // split as a whole. Stack on the last of them, still at the newcomer's proper share.
        return DockPlacement(DockTarget.OnDockable(DockableId(neighbors.last())), region, share)
    }
    // Nothing in the area yet: open it with a split directly off the main text window (or the
    // window root when main is somehow absent, which the next reconcile pass heals).
    val mainTarget =
        if (tree?.containsDockable(mainId) == true) {
            DockTarget.OnDockable(mainId)
        } else {
            DockTarget.Root()
        }
    return when (anchor) {
        // Side columns open at the window root, outside everything else, running the full height
        // rather than sitting inside the center column.
        LEFT_ANCHOR -> DockPlacement(DockTarget.Root(), DockRegion.West, SIDE_COLUMN_PROPORTION)

        RIGHT_ANCHOR -> DockPlacement(DockTarget.Root(), DockRegion.East, SIDE_COLUMN_PROPORTION)

        else -> DockPlacement(mainTarget, DockRegion.North, BAND_PROPORTION)
    }
}

/**
 * The area [name] currently sits in, read from its position relative to the main window, or null
 * when it is not docked. This is what makes an area the user's arrangement rather than the game's:
 * a window dragged from one column to the other changes areas by being moved, with no announcement
 * involved.
 */
internal fun currentAnchorOf(
    tree: DockNode,
    name: String,
): AnchorId? {
    val id = DockableId(name)
    if (!tree.containsDockable(id)) return null
    return when (relativeRegion(tree, id, DockableId(MAIN_WINDOW_NAME))) {
        DockRegion.West -> LEFT_ANCHOR

        DockRegion.East -> RIGHT_ANCHOR

        // North, South and tabbed-with-main (no direction between tabs) all read as the center.
        else -> CENTER_ANCHOR
    }
}

/** Whether [anchor]'s placeholder is holding a slot open in this tree. */
internal fun DockNode.holdsAnchor(anchor: AnchorId): Boolean =
    when (this) {
        is DockNode.Anchor -> anchorId == anchor
        is DockNode.Split -> first.holdsAnchor(anchor) || second.holdsAnchor(anchor)
        is DockNode.Leaf, is DockNode.Tabs -> false
    }

/**
 * The side of [b] that [a] currently sits on in [root]: the orientation of their lowest common
 * ancestor split, read from whichever child holds [a] (a horizontal split's first child is west,
 * a vertical split's first child is north). Null when either is absent from the tree or they share
 * a tab group (no direction between tabs).
 */
internal fun relativeRegion(
    root: DockNode,
    a: DockableId,
    b: DockableId,
): DockRegion? =
    when (root) {
        is DockNode.Leaf, is DockNode.Anchor -> {
            null
        }

        is DockNode.Tabs -> {
            null
        }

        is DockNode.Split -> {
            val aInFirst = root.first.containsDockable(a)
            val bInFirst = root.first.containsDockable(b)
            val aInSecond = !aInFirst && root.second.containsDockable(a)
            val bInSecond = !bInFirst && root.second.containsDockable(b)
            when {
                aInFirst && bInSecond -> {
                    if (root.orientation == SplitOrientation.Horizontal) DockRegion.West else DockRegion.North
                }

                aInSecond && bInFirst -> {
                    if (root.orientation == SplitOrientation.Horizontal) DockRegion.East else DockRegion.South
                }

                aInFirst && bInFirst -> {
                    relativeRegion(root.first, a, b)
                }

                aInSecond && bInSecond -> {
                    relativeRegion(root.second, a, b)
                }

                else -> {
                    null
                }
            }
        }
    }

/** Every dockable present in [layout], including those parked behind a maximized sibling. */
private fun dockedIds(layout: DockLayout): List<DockableId> =
    layout.windows
        .flatMap { window ->
            window.allTrees.flatMap { it.dockableIds() }
        }.distinct()

private fun DockNode.dockableIds(): List<DockableId> =
    when (this) {
        is DockNode.Leaf -> listOf(dockableId)
        is DockNode.Split -> first.dockableIds() + second.dockableIds()
        is DockNode.Tabs -> tabs.map { it.dockableId }
        is DockNode.Anchor -> emptyList()
    }

internal fun DockNode.containsDockable(id: DockableId): Boolean = id in dockableIds()

/**
 * The smallest subtree holding exactly [ids] and nothing else, or null when no such subtree exists.
 *
 * This is how an area is addressed as a unit. The windows of an area normally sit together in one
 * subtree - the left column is a subtree, the band above main is a subtree - so the newcomer can
 * split that, take its share of the whole, and leave the windows already there dividing the rest
 * between them as before.
 *
 * Exactly, because a subtree holding the area *and* something else is not the area: splitting the
 * node that holds both a side column and the main text window would put the newcomer alongside the
 * whole screen rather than in the column it asked for. A layout dragged into that shape has no area
 * to split and the caller stacks instead.
 */
private fun DockNode.smallestNodeHolding(ids: Set<DockableId>): DockNode? {
    if (ids.isEmpty() || !ids.all { containsDockable(it) }) return null
    if (this is DockNode.Split) {
        first.smallestNodeHolding(ids)?.let { return it }
        second.smallestNodeHolding(ids)?.let { return it }
    }
    return takeIf { dockableIds().toSet() == ids }
}
