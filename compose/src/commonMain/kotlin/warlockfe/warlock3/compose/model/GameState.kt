package warlockfe.warlock3.compose.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import warlockfe.warlock3.compose.ui.game.GameViewModel
import warlockfe.warlock3.core.sge.SgeSettings
import kotlin.time.Duration.Companion.seconds

data class WindowBounds(
    val width: Int? = null,
    val height: Int? = null,
    val positionX: Int? = null,
    val positionY: Int? = null,
)

class GameState {
    var screen by mutableStateOf<GameScreen>(GameScreen.Dashboard)
        private set

    var initialBounds: WindowBounds? = null
    var exitOnDisconnect: Boolean = false
    var loginInProgress by mutableStateOf(false)

    /** Set while this tab is closing; a game that connects after that is torn down, not shown. */
    var closing: Boolean = false
        private set

    fun beginClose() {
        closing = true
    }

    private val pendingConnects = MutableStateFlow(0)

    /** Registers a login that is still connecting; false once the tab is closing. */
    fun beginConnect(): Boolean = if (closing) false else true.also { pendingConnects.value++ }

    fun endConnect() {
        pendingConnects.value--
    }

    /** Waits for connections registered by [beginConnect] to publish or be refused before teardown. */
    suspend fun awaitConnects() = withTimeoutOrNull(2.seconds) { pendingConnects.first { it == 0 } }

    /** This window's SGE settings, including any overrides forwarded with its launch. */
    var sgeSettings: SgeSettings? = null

    // Guards the once-per-window "auto-connect last connection on startup" attempt. Set true once the
    // attempt has been consumed (or pre-set true for windows that should never auto-connect, e.g. a
    // window already connected via the command line, or a manually opened additional window).
    var autoConnectAttempted: Boolean = false

    suspend fun setScreen(screen: GameScreen) {
        withContext(Dispatchers.Main.immediate) {
            if (closing) {
                // The window closed this tab while the login was still finishing. Nothing will show
                // this game, so drop it here instead of publishing it for nobody to close.
                (screen as? GameScreen.ConnectedGameState)?.viewModel?.discard()
                return@withContext
            }
            this@GameState.screen = screen
        }
    }
}

sealed interface GameScreen {
    data object Dashboard : GameScreen

    data object NewGameState : GameScreen

    data class ConnectedGameState(
        val viewModel: GameViewModel,
    ) : GameScreen

    data class ErrorState(
        val message: String,
        val returnTo: GameScreen,
    ) : GameScreen
}
