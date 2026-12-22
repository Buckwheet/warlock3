package warlockfe.warlock3.compose.ui.game

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import warlockfe.warlock3.compose.AppContainer
import warlockfe.warlock3.compose.GameConnectResult
import warlockfe.warlock3.compose.GameConnection
import warlockfe.warlock3.compose.GameStarter
import warlockfe.warlock3.compose.model.CommandBroadcast
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.core.client.WarlockClient
import warlockfe.warlock3.core.window.WindowRegistry
import warlockfe.warlock3.wrayth.network.WraythClient

/**
 * Builds a game's view model from [container]'s services and puts the game on a window's screen.
 */
class GameViewModelFactory(
    private val container: AppContainer,
) {
    /**
     * A [GameStarter] that puts its games on [gameState]'s screen, through [start]. A reconnect
     * that fails shows an error screen that goes back to [returnTo].
     */
    fun starter(
        gameState: GameState,
        returnTo: GameScreen = GameScreen.Dashboard,
    ): GameStarter = GameStarter { connection -> start(connection, gameState, returnTo) }

    /**
     * Builds the game screen for [connection]'s client, starts the client reading with its key, and
     * shows the game on [gameState]. The order is the point: the client's eventFlow has no replay,
     * and the server sends the first windows and the compass the moment it is connected, so the
     * view model has to be listening before the read loop starts or those events go nowhere. Every
     * connection path comes through here for that.
     *
     * The connection is ours from the moment this is called. If the client fails to start, or the
     * caller is cancelled before the game is on screen, its client and window registry are closed
     * here along with the view model, which nothing else would ever close: it is in no
     * ViewModelStore, and until it is on screen no one has it.
     *
     * A reconnect that fails puts its reason on [gameState]'s screen, which goes back to [returnTo].
     */
    suspend fun start(
        connection: GameConnection,
        gameState: GameState,
        returnTo: GameScreen = GameScreen.Dashboard,
    ): Boolean {
        // Register before building the view model: a tab closing during construction must wait for this login's cleanup.
        if (!gameState.beginConnect()) {
            connection.client.close()
            connection.windowRegistry.close()
            return false
        }
        var shown = false
        var discarded = false
        try {
            val reconnect: (suspend () -> Unit)? =
                connection.reconnect?.let { redial ->
                    {
                        val result = redial()
                        if (result is GameConnectResult.Failure) gameState.showError(result.message, returnTo)
                    }
                }
            val viewModel =
                create(
                    client = connection.client,
                    windowRegistry = connection.windowRegistry,
                    reconnect = reconnect,
                    remoteSession = connection.remote,
                    commandBroadcast = { gameState.commandBroadcast },
                ) { stoppedScripts ->
                    // By now the reconnect has put its game on screen, unless it failed to an error.
                    (gameState.screen as? GameScreen.ConnectedGameState)
                        ?.viewModel
                        ?.reportScriptsStoppedByReconnect(stoppedScripts)
                }
            try {
                if (connection.remote) {
                    val remoteClient =
                        connection.client as? WraythClient
                            ?: error("Remote connections require a WraythClient")
                    remoteClient.connectRemote()
                } else {
                    connection.client.connect(connection.key)
                }
                // Once the client is reading, the game goes on screen even if we are cancelled now:
                // showing it clears the dashboard's view model, which is what cancels most callers.
                // But a caller cancelled before this commit must not publish the game: the attempt
                // must see the cancellation so it can clean up what it still owns. Ownership goes
                // only when the screen accepted the game; a closing tab discarded it itself.
                val caller = currentCoroutineContext()
                withContext(NonCancellable) {
                    caller.ensureActive()
                    shown = gameState.setScreen(GameScreen.ConnectedGameState(viewModel))
                    discarded = !shown
                }
            } finally {
                if (!shown && !discarded) viewModel.discard()
            }
            return shown
        } finally {
            gameState.endConnect()
        }
    }

    private fun create(
        client: WarlockClient,
        windowRegistry: WindowRegistry,
        reconnect: (suspend () -> Unit)?,
        remoteSession: Boolean,
        commandBroadcast: () -> CommandBroadcast?,
        onReconnectStoppedScripts: suspend (names: List<String>) -> Unit,
    ): GameViewModel =
        with(container) {
            GameViewModel(
                client = client,
                windowSettingsRepository = windowSettingRepository,
                macroRepository = macroRepository,
                variableRepository = variableRepository,
                scriptManager = scriptManagerFactory.create(),
                presetRepository = presetRepository,
                characterSettingsRepository = characterSettingsRepository,
                aliasRepository = aliasRepository,
                actionRepository = actionRepository,
                windowRegistry = windowRegistry,
                progressBarSettingRepository = progressBarSettingRepository,
                clientSettingRepository = clientSettings,
                commandHistoryRepository = commandHistoryRepository,
                connectionRepository = connectionRepository,
                mudScriptStore = mudScriptStore,
                ioDispatcher = ioDispatcher,
                reconnectAction = reconnect,
                commandBroadcast = commandBroadcast,
                onReconnectStoppedScripts = onReconnectStoppedScripts,
                remoteSession = remoteSession,
            )
        }
}
