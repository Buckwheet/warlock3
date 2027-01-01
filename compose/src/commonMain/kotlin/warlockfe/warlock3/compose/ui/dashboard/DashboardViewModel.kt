package warlockfe.warlock3.compose.ui.dashboard

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import warlockfe.warlock3.compose.ConnectToGameUseCase
import warlockfe.warlock3.compose.ConnectToTelnetUseCase
import warlockfe.warlock3.compose.GameConnectResult
import warlockfe.warlock3.compose.GameStarter
import warlockfe.warlock3.compose.LichVmConnectUseCase
import warlockfe.warlock3.compose.LichVmGroupConnectUseCase
import warlockfe.warlock3.compose.MudMobileConnectUseCase
import warlockfe.warlock3.compose.MudMobileDiscoverResult
import warlockfe.warlock3.compose.MudMobileDiscoverUseCase
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.model.StartupConnection
import warlockfe.warlock3.core.mudmobile.CharactersResult
import warlockfe.warlock3.core.mudmobile.ConflictResolution
import warlockfe.warlock3.core.mudmobile.MudMobileApi
import warlockfe.warlock3.core.mudmobile.WarlockSettingsSync
import warlockfe.warlock3.core.prefs.models.AccountEntity
import warlockfe.warlock3.core.prefs.repositories.AccountRepository
import warlockfe.warlock3.core.prefs.repositories.ClientSettingRepository
import warlockfe.warlock3.core.prefs.repositories.ConnectionRepository
import warlockfe.warlock3.core.prefs.repositories.ConnectionSettingsRepository
import warlockfe.warlock3.core.prefs.validateLichVmSettings
import warlockfe.warlock3.core.sge.AutoConnectResult
import warlockfe.warlock3.core.sge.ConnectionProtocol
import warlockfe.warlock3.core.sge.ConnectionProxySettings
import warlockfe.warlock3.core.sge.MicroVmGroup
import warlockfe.warlock3.core.sge.SgeClientFactory
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.core.sge.StoredConnection

/** How a login ended, as the dial reports it. Pure: [LoginResult.Started] is Connected; a failure keeps its text. */
internal fun DashboardViewModel.LoginResult.toLaunchOutcome(): LaunchOutcome =
    when (this) {
        DashboardViewModel.LoginResult.Started -> LaunchOutcome.Connected
        is DashboardViewModel.LoginResult.AutoConnectFailed -> LaunchOutcome.Failed(reason)
        is DashboardViewModel.LoginResult.GameFailed -> LaunchOutcome.Failed(message)
    }

class DashboardViewModel(
    private val gameState: GameState,
    private val sgeSettings: SgeSettings,
    private val connectionRepository: ConnectionRepository,
    private val connectionSettingsRepository: ConnectionSettingsRepository,
    private val sgeClientFactory: SgeClientFactory,
    private val connectToGame: ConnectToGameUseCase,
    // Puts the games the connect use cases dial on this window's screen.
    private val gameStarter: GameStarter,
    // A starter for a tab a later launch dials on.
    private val tabStarter: (GameState) -> GameStarter,
    private val clientSettingRepository: ClientSettingRepository,
    private val accountRepository: AccountRepository,
    private val mudMobileApi: MudMobileApi,
    private val mudMobileConnect: MudMobileConnectUseCase,
    private val mudMobileDiscover: MudMobileDiscoverUseCase,
    private val warlockSettingsSync: WarlockSettingsSync,
    private val connectToTelnet: ConnectToTelnetUseCase,
    private val lichVmConnectUseCase: LichVmConnectUseCase,
    private val lichVmGroupConnectUseCase: LichVmGroupConnectUseCase? = null,
) : ViewModel() {
    val connections = connectionRepository.observeAllConnections()

    /** Saved Lich MicroVM character groups, in creation order. */
    val microVmGroups = connectionRepository.observeMicroVmGroups()

    /** Saves a saved MicroVM group (a new one when [id] is null). */
    fun saveMicroVmGroup(
        id: String?,
        name: String,
        connectionIds: List<String>,
    ) {
        viewModelScope.launch {
            connectionRepository.saveMicroVmGroup(id, name, connectionIds)
        }
    }

    fun deleteMicroVmGroup(id: String) {
        viewModelScope.launch {
            connectionRepository.deleteMicroVmGroup(id)
        }
    }

    /** Launches [group]'s saved connections together in one Lich MicroVM session, one tab each. */
    fun launchMicroVmGroup(
        group: MicroVmGroup,
        connections: List<StoredConnection>,
    ) {
        if (busy || mudMobileConnecting) return
        val useCase = lichVmGroupConnectUseCase
        if (useCase == null) {
            connectError = "Lich MicroVM groups are not available."
            return
        }
        val tabs = gameState.multiLaunchTabs
        if (tabs == null) {
            connectError = "MicroVM groups need a tabbed window to open each character."
            return
        }
        val members = group.connectionIds.mapNotNull { id -> connections.firstOrNull { it.id == id } }
        if (members.isEmpty()) {
            connectError = "This MicroVM group has no saved characters."
            return
        }
        if (members.size > MAX_MICROVM_GROUP_SIZE) {
            connectError = "A MicroVM group can hold up to $MAX_MICROVM_GROUP_SIZE characters."
            return
        }
        val ineligible = members.firstOrNull { !canJoinMicroVmGroup(it) }
        if (ineligible != null) {
            connectError = "${ineligible.name} cannot run in a Lich MicroVM."
            return
        }
        val noPassword = members.firstOrNull { it.needsPasswordPrompt() }
        if (noPassword != null) {
            connectError =
                "No password is saved for account \"${noPassword.username}\". " +
                "Enter it before launching ${noPassword.name} in a MicroVM group."
            return
        }
        launchConnect("Starting Lich MicroVM group...") {
            val openedTabs = mutableListOf<GameState>()
            val starters = mutableListOf<GameStarter>()
            var handedOff = false
            try {
                members.forEach { connection ->
                    val tab = tabs.openTab()
                    tab.launchedConnectionId = connection.id
                    openedTabs += tab
                    starters += tabStarter(tab)
                }
                val attemptJob = currentCoroutineContext().job
                val result =
                    useCase(
                        sgeSettings = sgeSettings,
                        connections = members,
                        starters = starters,
                        onStatus = { status ->
                            if (attemptJob.isActive) message = status
                        },
                    )
                currentCoroutineContext().ensureActive()
                if (result is GameConnectResult.Failure) {
                    connectError = result.message
                } else {
                    handedOff = true
                    openedTabs.firstOrNull()?.let { tabs.select(it) }
                }
            } finally {
                if (!handedOff) {
                    openedTabs.forEach { tabs.discardTab(it) }
                }
            }
        }
    }

    /** Settings-sync status + any conflicts awaiting the user's decision. */
    val syncState = warlockSettingsSync.state

    private val logger = Logger.withTag("DashboardViewModel")

    var busy by mutableStateOf(false)
        private set

    var message: String? by mutableStateOf(null)
        private set

    // A connect attempt that finished by failing. Held until the user acknowledges it, because the
    // attempt can sit for many seconds against a service that is down or unreachable, and by the
    // time the connecting dialog closes on its own, a line of text on the dashboard behind it reads
    // as nothing having happened at all.
    var connectError: String? by mutableStateOf(null)
        private set

    private var connectJob: Job? = null

    // Held across the full connect lifecycle (including non-cancellable cleanup) so a third
    // connect cannot jump ahead while a superseded attempt is still deleting its session.
    private val connectMutex = Mutex()

    // Identifies the connect that owns the busy/message/connectError state, so a superseded
    // connect finishing later cannot clear the state of the one that replaced it.
    private var connectGeneration = 0

    // --- MUD Mobile state ---

    val mudMobileToken: Flow<String?> = clientSettingRepository.observeMudMobileToken()

    // Inline status for the MUD Mobile section (token validation / character loading), separate from
    // the heavy game-connect spinner that reuses [busy]/[message].
    var mudMobileBusy by mutableStateOf(false)
        private set

    var mudMobileMessage: String? by mutableStateOf(null)
        private set

    // Connect-in-progress state: drives the status dialog (with its Cancel button) shown while a
    // MUD Mobile session is being started and waited on.
    var mudMobileConnecting by mutableStateOf(false)
        private set

    var mudMobileConnectStatus: String? by mutableStateOf(null)
        private set

    private var mudMobileSessionId: String? = null

    private var mudMobileConnectJob: Job? = null

    // Saved play.net accounts, used to pre-fill passwords and offer an account dropdown in the
    // MUD Mobile dialogs.
    var savedAccounts: List<AccountEntity> by mutableStateOf(emptyList())
        private set

    init {
        viewModelScope.launch {
            reloadAccounts()
        }
        val startup = gameState.takeStartupConnection()
        // Load the saved characters if the user already connected their MUD Mobile account. Not for
        // a replayed log or stdin: that is no session of the user's, and only passes through here.
        if (startup !is StartupConnection.Stream) {
            viewModelScope.launch {
                if (clientSettingRepository.getMudMobileToken() != null) {
                    refreshMudMobileCharacters()
                    // Auto-sync settings whenever the dashboard appears (app start, and on return from a
                    // game after disconnect) so per-character settings follow the user between machines.
                    warlockSettingsSync.sync()
                }
            }
        }
        openStartupConnection(startup)
    }

    // --- Settings sync ---

    /** Manually trigger a settings sync (the "Sync now" action). */
    fun syncSettings() {
        viewModelScope.launch { warlockSettingsSync.sync() }
    }

    /** Resolve one conflicting file with the user's choice (keep local / take remote). */
    fun resolveSyncConflict(
        path: String,
        resolution: ConflictResolution,
    ) {
        viewModelScope.launch { warlockSettingsSync.resolveConflict(path, resolution) }
    }

    /** Defer the pending conflicts ("Later"); they resurface on the next sync. */
    fun deferSyncConflicts() {
        warlockSettingsSync.clearConflicts()
    }

    private suspend fun reloadAccounts() {
        savedAccounts = accountRepository.getAll()
    }

    /**
     * Opens the window's startup connection, the first time its dashboard appears: one named on the
     * command line, or the last launched connection if the user turned auto-connect on. Not again
     * when the dashboard comes back after a disconnect.
     *
     * Connecting here rather than before the window opens lets the window come up straight away,
     * with the same progress dialog, Cancel button and error reporting as a connect the user starts.
     */
    private fun openStartupConnection(startup: StartupConnection?) {
        when (startup) {
            null -> {}

            StartupConnection.LastConnection -> {
                viewModelScope.launch {
                    if (!clientSettingRepository.getAutoConnectLastConnection()) return@launch
                    val lastConnectionId = clientSettingRepository.getLastConnectionId() ?: return@launch
                    val connection = connectionRepository.getById(lastConnectionId) ?: return@launch
                    connect(connection)
                }
            }

            is StartupConnection.Stored -> {
                connect(startup.connection)
            }

            is StartupConnection.Credentials -> {
                val credentials = startup.credentials
                launchConnect("Connecting to ${credentials.host}:${credentials.port}...") {
                    val result = connectToGame(credentials, ConnectionProxySettings.NONE, gameStarter)
                    if (result is GameConnectResult.Failure) {
                        gameState.showError(result.message, returnTo = GameScreen.Dashboard)
                    }
                }
            }

            is StartupConnection.Stream -> {
                launchConnect("Loading...") {
                    val result = connectToGame.connectStream(startup.open, gameStarter)
                    if (result is GameConnectResult.Failure) connectError = result.message
                }
            }
        }
    }

    /**
     * Runs [block] as the dashboard's connect, with [status] in its progress dialog. The status
     * goes when the connect ends, however it ends: by then the game is on screen, or it failed and
     * says so in [connectError] or an error screen.
     */
    private fun launchConnect(
        status: String,
        block: suspend () -> Unit,
    ) {
        if (busy || mudMobileConnecting) return
        val generation = ++connectGeneration
        busy = true
        connectError = null
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    // A superseded attempt's cancellation cleanup runs before the replacement starts.
                    connectMutex.withLock {
                        if (generation != connectGeneration) return@launch
                        message = status
                        block()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.e(e) { "Error connecting" }
                    if (generation == connectGeneration) connectError = "Error: ${e.message}"
                }
            }
        connectJob = job
        // Completion handles a job cancelled before its body ever starts, where no `finally` runs.
        job.invokeOnCompletion {
            if (generation == connectGeneration) {
                if (connectJob === job) connectJob = null
                message = null
                busy = false
            }
        }
        job.start()
    }

    /** How a login to a stored connection ended. [Started]: the game is on its tab. */
    internal sealed interface LoginResult {
        data object Started : LoginResult

        data class AutoConnectFailed(
            val reason: String,
        ) : LoginResult

        data class GameFailed(
            val message: String,
        ) : LoginResult
    }

    /**
     * Logs [connection] in and starts its game on [tab]. Records the connection id on [tab] first.
     * Does not touch the last-connection id or any error state: the callers decide where a failure shows.
     */
    internal suspend fun loginOnto(
        connection: StoredConnection,
        tab: GameState,
    ): LoginResult {
        tab.launchedConnectionId = connection.id
        val sgeClient = sgeClientFactory.create()
        val result =
            try {
                sgeClient.autoConnect(sgeSettings, connection)
            } finally {
                sgeClient.close()
            }
        return when (result) {
            is AutoConnectResult.Failure -> {
                LoginResult.AutoConnectFailed(result.reason)
            }

            is AutoConnectResult.Success -> {
                when (val game = connectToGame(result.credentials, connection.proxySettings, tabStarter(tab))) {
                    is GameConnectResult.Failure -> LoginResult.GameFailed(game.message)
                    GameConnectResult.Started -> LoginResult.Started
                }
            }
        }
    }

    fun connect(connection: StoredConnection) {
        if (busy || mudMobileConnecting) return
        connectionModeConflict(connection)?.let {
            connectError = it
            return
        }
        // A telnet MUD is dialed directly: no login server, no password of ours.
        if (connection.protocol == ConnectionProtocol.TELNET) {
            connectTelnet(connection)
            return
        }
        // Lich VM connections use a local SGE login to obtain the SAL, then provision a cloud agent.
        if (connection.lichVm) {
            connectLichVm(connection)
            return
        }
        // MUD Mobile connections route through the hosted-Lich flow instead of a direct play.net login.
        if (connection.mudMobile) {
            connectMudMobile(connection, connection.password ?: "")
            return
        }
        launchConnect("Connecting...") {
            try {
                // Remember this as the last launched connection (for auto-connect-on-startup).
                clientSettingRepository.putLastConnectionId(connection.id)
                when (val outcome = loginOnto(connection, gameState)) {
                    is LoginResult.AutoConnectFailed -> {
                        connectError = outcome.reason
                    }

                    is LoginResult.GameFailed -> {
                        gameState.showError(outcome.message, returnTo = GameScreen.Dashboard)
                    }

                    LoginResult.Started -> {}
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.e(e) { "Error connecting to server" }
                gameState.showError("Error: ${e.message}", returnTo = GameScreen.Dashboard)
            }
        }
    }

    fun cancelConnect() {
        if (!busy) return
        connectJob?.cancel()
        connectJob = null
        message = null
    }

    /** The connections ticked for a multi launch. Held in memory only. */
    internal val multiLaunch = MultiLaunchSelection()

    /**
     * Runs [plan] one launch at a time as the dashboard's own connect, so the progress message and Cancel apply.
     * [dial] runs one launch and returns when that launch's login has finished. When the batch ends, however it
     * ends, [connectError] holds the summary. Not started while another connect is busy.
     */
    internal fun launchPlan(
        plan: MultiLaunchPlan,
        afterBatch: () -> Unit = {},
        dial: suspend (StoredConnection) -> LaunchOutcome,
    ) {
        val record = MultiLaunchRecord()
        var completed = false
        launchConnect("Launching ${plan.launches.size} connections...") {
            try {
                MultiLaunchRunner(launch = dial, pause = { delay(it) }).run(plan, record)
                completed = true
            } finally {
                connectError = multiLaunchSummary(plan, record, cancelled = !completed)
                // Only the launches that connected leave the selection; the rest keep their ticks to retry.
                record.connected.forEach { multiLaunch.remove(it.id) }
                afterBatch()
            }
        }
    }

    /** The tabs of this window's group, or null for a window in no group. */
    internal val multiLaunchTabs: MultiLaunchTabs? get() = gameState.multiLaunchTabs

    /**
     * Launches the ticked connections in [ordered] order (the list as shown). Does nothing while a connect is busy,
     * and keeps the ticks in that case. A connection that connects drops its tick when the batch ends; the rest keep theirs.
     */
    internal fun launchSelected(ordered: List<StoredConnection>) {
        if (busy || mudMobileConnecting) return
        val tabs = gameState.multiLaunchTabs ?: return
        val plan = planMultiLaunch(ordered, multiLaunch.selectedIds, tabs.alreadyConnected())
        val dial =
            MultiLaunchDial(
                tabs = tabs,
                loginOn = { connection, tab -> loginOnto(connection, tab).toLaunchOutcome() },
            )
        launchPlan(plan, afterBatch = { dial.finish() }, dial = { dial.launch(it) })
    }

    private fun connectLichVm(connection: StoredConnection) {
        // A billable session attempt owns the connect until its cleanup finishes; a repeated
        // click must not cancel it and start another.
        if (busy || mudMobileConnecting) return
        val settings =
            validateLichVmSettings(clientSettingRepository.getLichVmSettings())
                .getOrElse { error ->
                    connectError = error.message ?: "Lich MicroVM is not configured. Check Settings."
                    return
                }
        if (!settings.isConfigured) {
            connectError = "Configure the Lich MicroVM control-plane URL and API token in Settings."
            return
        }
        launchConnect("Connecting...") {
            // Remember this as the last launched connection (for auto-connect-on-startup).
            clientSettingRepository.putLastConnectionId(connection.id)
            val attemptJob = currentCoroutineContext().job
            val result =
                try {
                    lichVmConnectUseCase(
                        sgeSettings = sgeSettings,
                        connection = connection,
                        password = connection.password ?: "",
                        starter = gameStarter,
                        onStatus = { status ->
                            if (attemptJob.isActive) message = status
                        },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The use case maps its own failures; anything escaping it is unexpected and its
                    // message could carry a credential, so report only a generic sanitized failure.
                    logger.e { "Lich MicroVM connection failed unexpectedly" }
                    connectError = "Unable to connect to Lich MicroVM. Please try again."
                    return@launchConnect
                }
            currentCoroutineContext().ensureActive()
            if (result is GameConnectResult.Failure) {
                connectError = result.message
            }
        }
    }

    private fun connectTelnet(connection: StoredConnection) {
        val address = connection.telnetAddress
        val status = if (address != null) "Connecting to ${address.host}:${address.port}..." else "Connecting..."
        launchConnect(status) {
            // Remember this as the last launched connection (for auto-connect-on-startup).
            clientSettingRepository.putLastConnectionId(connection.id)
            val result = connectToTelnet(connection, gameStarter)
            if (result is GameConnectResult.Failure) {
                connectError = result.message
            }
        }
    }

    /** Save a new telnet connection and, when [connectNow], dial it straight away. */
    fun createTelnetConnection(
        form: TelnetConnectionForm,
        connectNow: Boolean,
    ) {
        viewModelScope.launch {
            val id = saveTelnetConnection(existingId = null, form = form)
            if (connectNow) {
                connectionRepository.getById(id)?.let { connect(it) }
            }
        }
    }

    fun updateTelnetConnection(
        id: String,
        form: TelnetConnectionForm,
    ) {
        viewModelScope.launch { saveTelnetConnection(existingId = id, form = form) }
    }

    private suspend fun saveTelnetConnection(
        existingId: String?,
        form: TelnetConnectionForm,
    ): String =
        connectionRepository.saveTelnetConnection(
            existingId = existingId,
            name = form.name,
            host = form.host,
            port = form.port,
            tls = form.tls,
            character = form.character,
            windowTitle = form.windowTitle,
            acceptScripts = form.acceptScripts,
        )

    /**
     * Save a freshly-entered password onto the connection's play.net account, then connect. Used when
     * a saved connection has no stored password (the account's password was never saved or was
     * cleared), so the doomed empty-password login is replaced by a prompt that also fixes the account.
     */
    fun updatePasswordAndConnect(
        connection: StoredConnection,
        password: String,
    ) {
        if (password.isEmpty()) return
        viewModelScope.launch {
            accountRepository.save(AccountEntity(connection.username, password))
            reloadAccounts()
            connect(connection.copy(password = password))
        }
    }

    // --- MUD Mobile actions ---

    /**
     * Validate and store a freshly-pasted device token, then load the user's characters. Returns
     * null on success, or an error message to show inline in the token dialog. Suspends so the
     * dialog can show its own "Validating..." state and keep itself open on failure.
     */
    suspend fun connectMudMobileToken(token: String): String? {
        val trimmed = token.trim()
        if (trimmed.isEmpty()) return "Paste a token first."
        return when (val result = mudMobileApi.getCharacters(trimmed)) {
            is CharactersResult.Success -> {
                clientSettingRepository.putMudMobileToken(trimmed)
                connectionRepository.syncMudMobileConnections(result.characters)
                mudMobileMessage = null
                // Pull/push settings now that the account is connected.
                viewModelScope.launch { warlockSettingsSync.sync() }
                null
            }

            CharactersResult.Unauthorized -> {
                "That token was rejected. Check it and paste it again."
            }

            is CharactersResult.Error -> {
                "Couldn't reach MUD Mobile: ${result.message}"
            }
        }
    }

    fun refreshMudMobileCharacters() {
        if (mudMobileBusy) return
        mudMobileBusy = true
        viewModelScope.launch {
            try {
                val token = clientSettingRepository.getMudMobileToken() ?: return@launch
                when (val result = mudMobileApi.getCharacters(token)) {
                    is CharactersResult.Success -> {
                        connectionRepository.syncMudMobileConnections(result.characters)
                        mudMobileMessage = null
                    }

                    CharactersResult.Unauthorized -> {
                        mudMobileMessage = "Your MUD Mobile token is no longer valid. Reconnect your account."
                    }

                    is CharactersResult.Error -> {
                        mudMobileMessage = "Couldn't reach MUD Mobile: ${result.message}"
                    }
                }
            } finally {
                mudMobileBusy = false
            }
        }
    }

    /**
     * Discover the user's characters for a game via a local SGE login and register them with MUD
     * Mobile, then reload the list. Used to populate an empty picker from Warlock.
     */
    fun discoverMudMobileCharacters(
        account: String,
        password: String,
        gameCode: String,
    ) {
        if (mudMobileBusy) return
        mudMobileBusy = true
        mudMobileMessage = "Discovering characters..."
        viewModelScope.launch {
            try {
                val token = clientSettingRepository.getMudMobileToken()
                if (token == null) {
                    mudMobileMessage = "Connect your MUD Mobile account first."
                    return@launch
                }
                // Remember the account so future logins can pre-fill its password.
                if (password.isNotEmpty()) {
                    accountRepository.save(AccountEntity(account.trim(), password))
                    reloadAccounts()
                }
                when (
                    val result =
                        mudMobileDiscover(
                            token = token,
                            sgeSettings = sgeSettings,
                            account = account.trim(),
                            password = password,
                            gameCode = gameCode,
                        )
                ) {
                    is MudMobileDiscoverResult.Success -> {
                        mudMobileMessage = "Added ${result.added} character(s)."
                    }

                    is MudMobileDiscoverResult.Failure -> {
                        mudMobileMessage = result.message
                    }
                }
            } finally {
                mudMobileBusy = false
            }
            // Reload the list to reflect whatever was registered.
            refreshMudMobileCharacters()
        }
    }

    /** Remove a MUD Mobile connection from MUD Mobile (and the local registry). */
    fun deleteMudMobileConnection(connection: StoredConnection) {
        viewModelScope.launch {
            val token = clientSettingRepository.getMudMobileToken()
            // The connection id is the MUD Mobile character id (see syncMudMobileConnections).
            if (token != null && !mudMobileApi.deleteCharacter(token, connection.id)) {
                mudMobileMessage = "Couldn't remove ${connection.character}."
                return@launch
            }
            multiLaunch.remove(connection.id)
            connectionRepository.deleteConnection(connection.id)
        }
    }

    /** Forget the stored token and drop the MUD Mobile connections from the list. */
    fun disconnectMudMobile() {
        viewModelScope.launch {
            clientSettingRepository.putMudMobileToken(null)
            connectionRepository.removeMudMobileConnections()
            mudMobileMessage = null
        }
    }

    fun connectMudMobile(
        connection: StoredConnection,
        password: String,
    ) {
        if (busy || mudMobileConnecting) return
        mudMobileConnecting = true
        mudMobileConnectStatus = "Starting..."
        mudMobileMessage = null
        connectError = null
        mudMobileSessionId = null
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    // Remember this as the last launched connection (for auto-connect-on-startup).
                    clientSettingRepository.putLastConnectionId(connection.id)
                    val token = clientSettingRepository.getMudMobileToken()
                    if (token == null) {
                        connectError = "Connect your MUD Mobile account first."
                        return@launch
                    }
                    // Remember the account password for next time.
                    if (password.isNotEmpty()) {
                        accountRepository.save(AccountEntity(connection.username, password))
                        reloadAccounts()
                    }
                    val result =
                        mudMobileConnect(
                            token = token,
                            sgeSettings = sgeSettings,
                            connection = connection,
                            password = password,
                            starter = gameStarter,
                            onStatus = { mudMobileConnectStatus = it },
                            onSessionCreated = { mudMobileSessionId = it },
                        )
                    if (result is GameConnectResult.Failure) {
                        connectError = result.message
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ensureActive()
                    logger.e(e) { "Error connecting to MUD Mobile" }
                    connectError = "Error: ${e.message}"
                }
            }
        mudMobileConnectJob = job
        job.invokeOnCompletion {
            if (mudMobileConnectJob === job) {
                mudMobileConnectJob = null
                mudMobileConnecting = false
                mudMobileConnectStatus = null
            }
        }
        job.start()
    }

    /** Acknowledge a failed connect attempt, closing its dialog. */
    fun dismissConnectError() {
        connectError = null
    }

    /** Cancel an in-progress MUD Mobile connect and tear down the half-created session. */
    fun cancelMudMobileConnect() {
        if (!mudMobileConnecting) return
        mudMobileConnectJob?.cancel()
        mudMobileConnectJob = null
        mudMobileConnecting = false
        mudMobileConnectStatus = null
        val sessionId = mudMobileSessionId
        mudMobileSessionId = null
        if (sessionId != null) {
            viewModelScope.launch {
                clientSettingRepository.getMudMobileToken()?.let { token ->
                    mudMobileApi.deleteSession(token, sessionId)
                }
            }
        }
    }

    fun updateProxySettings(
        characterId: String,
        proxySettings: ConnectionProxySettings,
    ) {
        viewModelScope.launch {
            connectionSettingsRepository.saveProxySettings(characterId, proxySettings)
        }
    }

    /** Persists the connection mode and proxy settings together, so conflicting saves settle in one order. */
    fun updateConnectionSettings(
        id: String,
        lichVm: Boolean,
        proxySettings: ConnectionProxySettings,
    ) {
        viewModelScope.launch {
            connectionRepository.saveLichVmMode(id, lichVm)
            connectionSettingsRepository.saveProxySettings(id, proxySettings)
        }
    }

    /** Sets whether a saved play.net connection connects through Lich MicroVM. */
    fun updateLichVmMode(
        id: String,
        lichVm: Boolean,
    ) {
        viewModelScope.launch {
            connectionRepository.saveLichVmMode(id, lichVm)
        }
    }

    fun renameConnection(
        id: String,
        newName: String,
    ) {
        viewModelScope.launch {
            connectionRepository.renameById(id, newName)
        }
    }

    fun updateWindowTitle(
        id: String,
        windowTitle: String?,
    ) {
        viewModelScope.launch {
            connectionRepository.saveWindowTitle(id, windowTitle)
        }
    }

    /** Persist a new ordering of the saved-connections list (after a drag-to-reorder). */
    fun reorderConnections(orderedIds: List<String>) {
        viewModelScope.launch {
            connectionRepository.reorderConnections(orderedIds)
        }
    }

    fun deleteConnection(id: String) {
        multiLaunch.remove(id)
        viewModelScope.launch {
            connectionRepository.deleteConnection(id)
        }
    }
}
