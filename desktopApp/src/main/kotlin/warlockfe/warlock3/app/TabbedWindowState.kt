package warlockfe.warlock3.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import warlockfe.warlock3.compose.model.GameState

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
     * Removes [game]'s tab and clears its store; closing the active tab selects the neighbour at
     * its position, or the preceding one when it was last. True when the group is empty.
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
