package warlockfe.warlock3.compose.ui.game

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import warlockfe.warlock3.compose.util.LatestValueWriter
import warlockfe.warlock3.core.prefs.repositories.CharacterSettingsRepository
import warlockfe.warlock3.core.window.WindowInfo

// The phone tab strip's own ordered window list, one blob per character. Deliberately separate from
// the WindowSettings "open" flag that feeds the docking layout: the phone picks its own tabs, and
// adding one must not rearrange a dock the user is not looking at.
const val PHONE_TAB_ORDER_KEY = "phoneTabOrder"

// The windows the user dismissed from the phone strip, so a game opening one again does not put
// the tab back. Kept apart from the order so a saved order predating a dismissal stays readable.
internal const val PHONE_TAB_DISMISSED_KEY = "phoneTabDismissed"

/** The phone tab strip: which windows have a tab, in what order, saved per character. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class PhoneTabs(
    private val characterId: StateFlow<String?>,
    private val characterSettingsRepository: CharacterSettingsRepository,
    tabbableWindows: Flow<List<WindowInfo>>,
    private val scope: CoroutineScope,
) {
    private val savedOrder = MutableStateFlow<PhoneTabOrder>(PhoneTabOrder.Loading)
    private val currentTabbable = MutableStateFlow<List<WindowInfo>>(emptyList())
    private val opened = MutableStateFlow<Set<String>>(emptySet())
    private val dismissed = MutableStateFlow<Set<String>?>(null)

    /**
     * The strip's window names, in order. Always holds the main window.
     *
     * Eagerly started because the mutators below read its value: an add or a drag in the first
     * frames of a session has to see the real list, not the initial one.
     */
    val tabs: StateFlow<List<String>> =
        combine(savedOrder, currentTabbable, opened, dismissed) { order, tabbable, openedSet, dismissedSet ->
            if (dismissedSet == null) {
                listOf(MAIN_WINDOW_NAME)
            } else {
                reconcilePhoneTabs(order, tabbable, openedSet, dismissedSet)
            }
        }.stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = listOf(MAIN_WINDOW_NAME),
        )

    // Reordering fires on every step of a drag, so two writes that finished out of order would leave
    // the older order stored with nothing to correct it.
    private val writer = LatestValueWriter(::write)
    private val dismissedWriter = LatestValueWriter(::writeDismissed)

    init {
        tabbableWindows
            .onEach { currentTabbable.value = it }
            .launchIn(scope)
        characterId
            .flatMapLatest { id ->
                if (id == null) {
                    flowOf(PhoneTabOrder.Loading)
                } else {
                    flow<PhoneTabOrder> {
                        emit(PhoneTabOrder.Loading)
                        emitAll(characterSettingsRepository.observe(id, PHONE_TAB_ORDER_KEY).map(::decodePhoneTabOrder))
                    }
                }
            }.onEach { savedOrder.value = it }
            .launchIn(scope)
        characterId
            .flatMapLatest { id ->
                if (id == null) {
                    flowOf(null)
                } else {
                    flow<Set<String>?> {
                        emit(null)
                        emitAll(characterSettingsRepository.observe(id, PHONE_TAB_DISMISSED_KEY).map(::decodeDismissedPhoneTabs))
                    }
                }
            }.onEach { dismissed.value = it }
            .launchIn(scope)
        combine(savedOrder, currentTabbable, opened, dismissed) { order, tabbable, openedSet, dismissedSet ->
            PendingOpenSnapshot(order, tabbable, openedSet, dismissedSet)
        }.onEach { (order, tabbable, openedSet, dismissedSet) ->
            if (dismissedSet == null) return@onEach
            if (openedSet.any { it in dismissedSet }) {
                opened.update { it - dismissedSet }
            }
            if (order !is PhoneTabOrder.Explicit) return@onEach
            val toAdd =
                tabbable
                    .filter { it.name in openedSet && it.name !in dismissedSet && it.name !in order.names }
                    .sortedBy { it.title }
                    .map { it.name }
            if (toAdd.isNotEmpty()) {
                edit { current -> current + toAdd.filter { it !in current } }
            }
        }.launchIn(scope)
    }

    /** Puts [name] in the strip. Does nothing if it is already there. */
    fun add(name: String) {
        if (savedOrder.value is PhoneTabOrder.Loading || dismissed.value == null) return
        edit { if (name in it) it else it + name }
        undismiss(name)
    }

    /** Takes [name] out of the strip. The main window cannot be removed. */
    fun remove(name: String) {
        if (name == MAIN_WINDOW_NAME) return
        if (savedOrder.value is PhoneTabOrder.Loading || dismissed.value == null) return
        opened.update { it - name }
        edit { it - name }
        dismiss(name)
    }

    /**
     * The game asked for [name] to open. Following a game open is not the same as discovering a
     * window through its description: it adds a tab even to an explicit strip, unless the user
     * has dismissed that window. Retained until tab metadata and saved dismissal state are ready.
     */
    fun open(name: String) {
        if (name == MAIN_WINDOW_NAME) return
        if (dismissed.value?.contains(name) == true) return
        opened.update { it + name }
    }

    /** Moves a tab, with [from] and [to] as positions in the strip the user can see. */
    fun move(
        from: Int,
        to: Int,
    ) {
        if (savedOrder.value is PhoneTabOrder.Loading || dismissed.value == null) return
        val shown = tabs.value
        if (from == to || from !in shown.indices || to !in shown.indices) return
        edit { saved ->
            moveInSavedOrder(saved, moved = shown[from], anchor = shown[to], forward = to > from)
        }
    }

    /** Writes the latest order and dismissals, waiting for any write already in flight, so none is lost on close. */
    suspend fun flush() {
        writer.flush()
        dismissedWriter.flush()
    }

    /**
     * The one way the tab list changes, and where an [PhoneTabOrder.Auto] list becomes the user's
     * own: the first edit freezes what is on screen, so nothing they could see silently drops out.
     *
     * [transform] is handed the *saved* order, not the displayed one. A window the game has not
     * announced this session is missing from the strip but must survive the edit.
     */
    private fun edit(transform: (List<String>) -> List<String>) {
        val order = savedOrder.value
        // Settings have not answered yet, so the strip is showing a placeholder. Editing against it
        // would write [main] over the order this character already has saved.
        if (order is PhoneTabOrder.Loading) return
        val current = (order as? PhoneTabOrder.Explicit)?.names ?: tabs.value
        val next = transform(current)
        if (next == current) return
        savedOrder.value = PhoneTabOrder.Explicit(next)
        writer.record(encodePhoneTabOrder(next))
        scope.launch { writer.flush() }
    }

    private fun dismiss(name: String) {
        val current = dismissed.value ?: return
        if (name in current) return
        val next = current + name
        dismissed.value = next
        dismissedWriter.record(next)
        scope.launch { dismissedWriter.flush() }
    }

    private fun undismiss(name: String) {
        val current = dismissed.value ?: return
        if (name !in current) return
        val next = current - name
        dismissed.value = next
        dismissedWriter.record(next)
        scope.launch { dismissedWriter.flush() }
    }

    private suspend fun write(order: String) {
        characterId.value?.let { characterId ->
            characterSettingsRepository.save(characterId, PHONE_TAB_ORDER_KEY, order)
        }
    }

    private suspend fun writeDismissed(names: Set<String>) {
        characterId.value?.let { characterId ->
            characterSettingsRepository.save(characterId, PHONE_TAB_DISMISSED_KEY, encodeDismissedPhoneTabs(names))
        }
    }

    private data class PendingOpenSnapshot(
        val order: PhoneTabOrder,
        val tabbable: List<WindowInfo>,
        val opened: Set<String>,
        val dismissed: Set<String>?,
    )
}
