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
import warlockfe.warlock3.compose.ui.dashboard.MultiLaunchTabs
import warlockfe.warlock3.compose.ui.game.GameViewModel
import warlockfe.warlock3.core.client.WarlockSocket
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.core.sge.SimuGameCredentials
import warlockfe.warlock3.core.sge.StoredConnection

data class WindowBounds(
    val width: Int? = null,
    val height: Int? = null,
    val positionX: Int? = null,
    val positionY: Int? = null,
)

/**
 * One window's game: what it shows, and what it connects to when its dashboard first appears.
 *
 * @param startupConnection the connection to open on first showing the dashboard; null for a
 *   window that should just show the dashboard (a manually opened additional window).
 */
class GameState(
    startupConnection: StartupConnection? = StartupConnection.LastConnection,
) {
    var screen by mutableStateOf<GameScreen>(GameScreen.Dashboard)
        private set

    private var pendingStartupConnection: StartupConnection? = startupConnection

    /**
     * The connection to open on startup, handed out once: returning to the dashboard after a
     * disconnect must not connect again.
     */
    fun takeStartupConnection(): StartupConnection? = pendingStartupConnection.also { pendingStartupConnection = null }

    var initialBounds: WindowBounds? = null
    var exitOnDisconnect: Boolean = false

    /** The stored connection this tab last logged in to. A multi launch skips a connection whose tab is connected. */
    var launchedConnectionId: String? = null

    /** The tab group this tab is in, set by the group. Null for a window with no group. */
    var multiLaunchTabs: MultiLaunchTabs? = null

    /** The group this tab's `/all` commands reach, set by the group as [multiLaunchTabs] is. */
    var commandBroadcast: CommandBroadcast? = null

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

    // Replacements whose predecessor still tears its dock down, past the factory's connect count.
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

    /** Shows [screen]; false when the tab is closing, in which case a game is discarded here. */
    suspend fun setScreen(screen: GameScreen): Boolean {
        var shown = false
        withContext(Dispatchers.Main.immediate) {
            if (closing) {
                // Closed while this login was finishing: nothing will show it, so drop it here.
                (screen as? GameScreen.ConnectedGameState)?.viewModel?.discard()
                return@withContext
            }
            val previous = this@GameState.screen
            this@GameState.screen = screen
            // A reconnect publishes its replacement before the old model stops its dock, past the connect count: track it on the tab.
            val oldModel = (previous as? GameScreen.ConnectedGameState)?.viewModel
            val newModel = (screen as? GameScreen.ConnectedGameState)?.viewModel
            if (oldModel != null && oldModel !== newModel && oldModel.reconnecting.value) {
                beginRetire()
                oldModel.onRetired { endRetire() }
            }
            shown = true
        }
        return shown
    }

    /** Shows the error screen with [message]; leaving it goes back to [returnTo]. */
    suspend fun showError(
        message: String,
        returnTo: GameScreen,
    ) {
        setScreen(GameScreen.ErrorState(message, returnTo))
    }
}

/** The tabs of one window's group, which a `/all` command reaches. The desktop tab group implements it. */
interface CommandBroadcast {
    /** Runs [command] on every connected tab of the group, in tab order, the tab it was typed in included. */
    suspend fun broadcastCommand(command: String)

    /** Whether a connected tab of the group has [name] as its character, ignoring case. */
    fun hasConnectedCharacter(name: String): Boolean = false

    /** Runs [command] on the connected tab of the group whose character is [name], ignoring case; false if there is none. */
    suspend fun sendToCharacter(
        name: String,
        command: String,
    ): Boolean = false

    /** Runs [command] on every connected tab of the group except [name]'s, ignoring case; false if no connected tab has it. */
    suspend fun broadcastExceptCharacter(
        name: String,
        command: String,
    ): Boolean = false
}

/**
 * Runs [command] on each tab of [tabs] that is connected, not closing and not lost, in tab order. A dashboard
 * tab, a closing tab and a lost tab get nothing.
 */
suspend fun broadcastToConnected(
    tabs: List<GameState>,
    command: String,
) {
    tabs.toList().forEach { tab ->
        val model = (tab.screen as? GameScreen.ConnectedGameState)?.viewModel ?: return@forEach
        if (tab.closing || model.connectionLost) return@forEach
        model.runBroadcastCommand(command)
    }
}

/**
 * The first tab of [tabs], in tab order, whose connected character is [name], ignoring case. A dashboard,
 * closing or lost tab has no character to match.
 */
fun findConnectedCharacter(
    tabs: List<GameState>,
    name: String,
): GameViewModel? {
    tabs.forEach { tab ->
        val model = (tab.screen as? GameScreen.ConnectedGameState)?.viewModel ?: return@forEach
        if (tab.closing || model.connectionLost) return@forEach
        if (model.characterName.value?.equals(name, ignoreCase = true) == true) return model
    }
    return null
}

/** Runs [command] on the tab of [tabs] whose character is [name], ignoring case; false if there is none. */
suspend fun sendToConnectedCharacter(
    tabs: List<GameState>,
    name: String,
    command: String,
): Boolean {
    val model = findConnectedCharacter(tabs, name) ?: return false
    model.runBroadcastCommand(command)
    return true
}

/**
 * Runs [command] on each tab of [tabs] that is connected, not closing and not lost, in tab order, except the
 * tab whose character is [excludedName], ignoring case. False if no connected tab has that character.
 */
suspend fun broadcastToConnectedExcept(
    tabs: List<GameState>,
    excludedName: String,
    command: String,
): Boolean {
    if (findConnectedCharacter(tabs, excludedName) == null) return false
    tabs.toList().forEach { tab ->
        val model = (tab.screen as? GameScreen.ConnectedGameState)?.viewModel ?: return@forEach
        if (tab.closing || model.connectionLost) return@forEach
        if (model.characterName.value?.equals(excludedName, ignoreCase = true) == true) return@forEach
        model.runBroadcastCommand(command)
    }
    return true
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

/** What a window connects to when its dashboard first appears. */
sealed interface StartupConnection {
    /** The last launched connection, if the user turned auto-connect on. */
    data object LastConnection : StartupConnection

    /** A saved connection, named on the command line. */
    data class Stored(
        val connection: StoredConnection,
    ) : StartupConnection

    /** A game server and key given on the command line, skipping the login server. */
    data class Credentials(
        val credentials: SimuGameCredentials,
    ) : StartupConnection

    /** A game read from a stream (a log file being replayed, or stdin) instead of a server. */
    class Stream(
        val open: () -> WarlockSocket,
    ) : StartupConnection
}
