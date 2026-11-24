package warlockfe.warlock3.compose.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import warlockfe.warlock3.compose.ui.game.GameViewModel
import warlockfe.warlock3.core.sge.SgeSettings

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

    var closing by mutableStateOf(false)
        private set

    // Admitted logins, or -(pending + 1) once closing: registration and close share this value, so
    // teardown cannot see an idle tab between a login's check and its increment, nor reopen it later.
    private val connects = MutableStateFlow(0)

    fun beginClose() {
        closing = true
        connects.update { if (it < 0) it else -(it + 1) }
    }

    fun beginConnect(): Boolean {
        while (true) {
            val current = connects.value
            if (current < 0) return false
            if (connects.compareAndSet(current, current + 1)) return true
        }
    }

    fun endConnect() = connects.update { if (it >= 0) (it - 1).coerceAtLeast(0) else (it + 1).coerceAtMost(-1) }

    /** Runs a login registered before it acquires resources, so teardown waits for its cleanup. */
    suspend fun runLogin(block: suspend () -> Unit) {
        if (!beginConnect()) return
        try {
            block()
        } finally {
            endConnect()
        }
    }

    suspend fun awaitConnects() = connects.first { it == -1 }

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
