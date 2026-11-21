package warlockfe.warlock3.compose.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import warlockfe.warlock3.compose.ui.game.GameViewModel

/** Bounds requested for a window launched by another Warlock process. */
data class WindowBounds(
    val width: Int? = null,
    val height: Int? = null,
    val positionX: Int? = null,
    val positionY: Int? = null,
)

class GameState {
    var screen by mutableStateOf<GameScreen>(GameScreen.Dashboard)
        private set

    // Bounds a forwarded launch asked for; they win over the saved/command-line size.
    var initialBounds: WindowBounds? = null

    // Close this window when its connection drops, as `--exit-on-disconnect` does for the first one.
    var exitOnDisconnect: Boolean = false

    // A forwarded launch is still logging this window in; manual login waits so clients don't race.
    var loginInProgress by mutableStateOf(false)

    // Guards the once-per-window "auto-connect last connection on startup" attempt. Set true once the
    // attempt has been consumed (or pre-set true for windows that should never auto-connect, e.g. a
    // window already connected via the command line, or a manually opened additional window).
    var autoConnectAttempted: Boolean = false

    suspend fun setScreen(screen: GameScreen) {
        withContext(Dispatchers.Main.immediate) {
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
