package warlockfe.warlock3.compose.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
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

    // Admitted logins, or -(pending + 1) once closing: one value, so a close cannot miss a login.
    private val connects = MutableStateFlow(0)

    fun beginClose() {
        closing = true
        connects.update { if (it < 0) it else -(it + 1) }
    }

    fun beginConnect(): Boolean = connects.updateAndGet { if (it < 0) it else it + 1 } >= 0

    fun endConnect() = connects.update { if (it >= 0) (it - 1).coerceAtLeast(0) else (it + 1).coerceAtMost(-1) }

    // Replacements this tab published whose predecessor is still tearing its dock down. The factory
    // has already ended its connect count, so a close waiting only on [connects] could exit early.
    private val retirements = MutableStateFlow(0)

    fun beginRetire() = retirements.update { it + 1 }

    fun endRetire() = retirements.update { (it - 1).coerceAtLeast(0) }

    suspend fun awaitRetirements() = retirements.first { it == 0 }

    private val logins = mutableSetOf<Job>()

    fun trackLogin(scope: CoroutineScope) {
        val job = scope.coroutineContext[Job] ?: return
        logins.removeAll { it.isCompleted }
        logins += job
    }

    suspend fun closeLogins() = logins.toList().forEach { it.cancelAndJoin() }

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
                // Closed while this login was finishing: nothing will show it, so drop it here.
                (screen as? GameScreen.ConnectedGameState)?.viewModel?.discard()
                return@withContext
            }
            val previous = this@GameState.screen
            this@GameState.screen = screen
            // A reconnect publishes its replacement before the old model stops its dock, and the
            // factory's connect count has already dropped that model. Track it on the tab.
            val oldModel = (previous as? GameScreen.ConnectedGameState)?.viewModel
            val newModel = (screen as? GameScreen.ConnectedGameState)?.viewModel
            if (oldModel != null && oldModel !== newModel && oldModel.reconnecting.value) {
                beginRetire()
                oldModel.onRetired { endRetire() }
            }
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
