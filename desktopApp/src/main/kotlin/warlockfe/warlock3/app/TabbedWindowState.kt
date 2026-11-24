package warlockfe.warlock3.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import warlockfe.warlock3.compose.model.GameState

/**
 * One game window's view-model store. Held by the application composition, outside the window,
 * which has no host to take a store from, so it is a plain store rather than one remembered from a
 * parent.
 */
internal class GameWindowViewModelStoreOwner : ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()
}

/**
 * The tabs of one window: the games it shows, at most one of them active.
 *
 * Each tab owns its view-model store, so switching tabs keeps the view models of the tab being left
 * alone and only closing a tab clears its store.
 */
internal class GameWindowGroup(
    val id: Long,
    initialTab: GameState,
) {
    val tabs = mutableStateListOf(initialTab)
    var activeTab by mutableStateOf(initialTab)
        private set
    private val stores = mutableMapOf<GameState, GameWindowViewModelStoreOwner>()

    /** The store of [game]'s tab, created the first time the tab's content asks for it. */
    fun viewModelStoreOwner(game: GameState): ViewModelStoreOwner = stores.getOrPut(game) { GameWindowViewModelStoreOwner() }

    fun addTab(
        game: GameState,
        select: Boolean = true,
    ) {
        if (game !in tabs) tabs.add(game)
        if (select) activeTab = game
    }

    fun selectTab(game: GameState) {
        if (game in tabs) activeTab = game
    }

    /**
     * Removes [game]'s tab and clears its view-model store. Closing the active tab selects the
     * neighbouring tab at the same position, or the preceding one when it was last.
     *
     * @return true when the group is empty, i.e. the last tab was closed.
     */
    fun closeTab(game: GameState): Boolean {
        val index = tabs.indexOf(game)
        if (index < 0) return tabs.isEmpty()
        tabs.removeAt(index)
        stores.remove(game)?.viewModelStore?.clear()
        if (game === activeTab && tabs.isNotEmpty()) {
            activeTab = tabs[index.coerceAtMost(tabs.lastIndex)]
        }
        return tabs.isEmpty()
    }
}
