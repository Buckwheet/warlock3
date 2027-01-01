package warlockfe.warlock3.compose

import androidx.room3.RoomDatabase
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.network.selector.SelectorManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.FileSystem
import kotlinx.io.files.Path
import warlockfe.warlock3.compose.crash.CrashReporting
import warlockfe.warlock3.compose.macros.KeyboardKeyMappings
import warlockfe.warlock3.compose.model.SkinObject
import warlockfe.warlock3.compose.ui.game.GameViewModelFactory
import warlockfe.warlock3.compose.ui.settings.SettingsViewModelFactory
import warlockfe.warlock3.compose.ui.window.WindowRegistryFactory
import warlockfe.warlock3.compose.util.seedAndMigrateDefaultMacros
import warlockfe.warlock3.compose.util.toPresets
import warlockfe.warlock3.core.client.WarlockClient
import warlockfe.warlock3.core.client.WarlockClientFactory
import warlockfe.warlock3.core.client.WarlockProxy
import warlockfe.warlock3.core.client.WarlockSocket
import warlockfe.warlock3.core.lichvm.LichVmApi
import warlockfe.warlock3.core.lichvm.LichVmDb3SyncHandler
import warlockfe.warlock3.core.lichvm.LichVmLogFileHandler
import warlockfe.warlock3.core.lichvm.LichVmUploadPreparer
import warlockfe.warlock3.core.mudmobile.MudMobileApi
import warlockfe.warlock3.core.mudmobile.WarlockSettingsSync
import warlockfe.warlock3.core.prefs.BoundedSqliteDriver
import warlockfe.warlock3.core.prefs.MIGRATION_10_11
import warlockfe.warlock3.core.prefs.MIGRATION_14_16
import warlockfe.warlock3.core.prefs.MIGRATION_20_21
import warlockfe.warlock3.core.prefs.PREFS_DATABASE_VERSION
import warlockfe.warlock3.core.prefs.PrefsDatabase
import warlockfe.warlock3.core.prefs.SettingsProblem
import warlockfe.warlock3.core.prefs.SettingsProblems
import warlockfe.warlock3.core.prefs.SettingsUnreadableException
import warlockfe.warlock3.core.prefs.config.CharacterConfigStore
import warlockfe.warlock3.core.prefs.config.ClientConfigStore
import warlockfe.warlock3.core.prefs.config.ConfigMigration
import warlockfe.warlock3.core.prefs.describeForUser
import warlockfe.warlock3.core.prefs.repositories.AccountRepository
import warlockfe.warlock3.core.prefs.repositories.ActionRepository
import warlockfe.warlock3.core.prefs.repositories.AliasRepository
import warlockfe.warlock3.core.prefs.repositories.AlterationRepository
import warlockfe.warlock3.core.prefs.repositories.CharacterRepository
import warlockfe.warlock3.core.prefs.repositories.CharacterSettingsRepository
import warlockfe.warlock3.core.prefs.repositories.ClientSettingRepository
import warlockfe.warlock3.core.prefs.repositories.CommandHistoryRepository
import warlockfe.warlock3.core.prefs.repositories.ConnectionRepository
import warlockfe.warlock3.core.prefs.repositories.ConnectionSettingsRepository
import warlockfe.warlock3.core.prefs.repositories.ExportRepository
import warlockfe.warlock3.core.prefs.repositories.HighlightRepositoryImpl
import warlockfe.warlock3.core.prefs.repositories.IgnoreRepository
import warlockfe.warlock3.core.prefs.repositories.LoggingRepository
import warlockfe.warlock3.core.prefs.repositories.MacroRepository
import warlockfe.warlock3.core.prefs.repositories.NameRepositoryImpl
import warlockfe.warlock3.core.prefs.repositories.PresetRepository
import warlockfe.warlock3.core.prefs.repositories.ProgressBarSettingRepository
import warlockfe.warlock3.core.prefs.repositories.ScriptDirRepository
import warlockfe.warlock3.core.prefs.repositories.VariableRepository
import warlockfe.warlock3.core.prefs.repositories.WindowSettingsRepository
import warlockfe.warlock3.core.prefs.snapshot.openVersionedDatabase
import warlockfe.warlock3.core.script.HttpMudScriptFetcher
import warlockfe.warlock3.core.script.MudScriptStore
import warlockfe.warlock3.core.script.ScriptManagerFactory
import warlockfe.warlock3.core.script.newMudScriptHttpClient
import warlockfe.warlock3.core.sge.AutoConnectResult
import warlockfe.warlock3.core.sge.ConnectionProxySettings
import warlockfe.warlock3.core.sge.SgeClient
import warlockfe.warlock3.core.sge.SgeClientFactory
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.core.sge.StoredConnection
import warlockfe.warlock3.core.text.StyleDefinition
import warlockfe.warlock3.core.util.SharedDispatchers
import warlockfe.warlock3.core.util.SoundPlayer
import warlockfe.warlock3.core.util.WarlockDirs
import warlockfe.warlock3.core.util.bestEffort
import warlockfe.warlock3.core.util.runCatchingCancellable
import warlockfe.warlock3.core.window.WindowRegistry
import warlockfe.warlock3.scripting.ScriptManagerFactoryImpl
import warlockfe.warlock3.scripting.WarlockScriptEngineRepositoryImpl
import warlockfe.warlock3.scripting.lua.LuaEngine
import warlockfe.warlock3.scripting.wsl.WslEngine
import warlockfe.warlock3.telnet.network.TelnetClientFactory
import warlockfe.warlock3.wrayth.network.SgeClientImpl
import warlockfe.warlock3.wrayth.network.WraythClient
import warlockfe.warlock3.wrayth.settings.WraythImporter
import warlockfe.warlock3.wrayth.util.CommandListStore
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * What a platform's entry point supplies to [AppContainer.open]: where things live, and the few
 * pieces that genuinely differ by platform -- how sound is played and how a proxy subprocess is
 * launched.
 *
 * @param crashReporting built by the entry point before the container, so the user's
 *   crash-reporting choice is in effect before anything in the container can fail.
 * @param parentJob the job the container's background work runs under, for a host that wants to
 *   stop it; null for work that lasts as long as the app.
 * @param onProxyHandoff told when a connection through a local proxy completes or fails, with
 *   how long the launch waited for the proxy-launch gate separate from dial/startup time.
 * @param onDatabaseOpened told how many milliseconds opening the settings database took.
 */
class AppPlatform(
    val warlockDirs: WarlockDirs,
    val fileSystem: FileSystem,
    val soundPlayer: SoundPlayer,
    val warlockProxyFactory: WarlockProxy.Factory,
    val crashReporting: CrashReporting,
    val ioDispatcher: CoroutineDispatcher = SharedDispatchers.blockingIo,
    val networkDispatcher: CoroutineDispatcher = SharedDispatchers.network,
    val lichVmUploadPreparer: LichVmUploadPreparer = LichVmUploadPreparer.NONE,
    val lichVmDb3SyncHandler: LichVmDb3SyncHandler = LichVmDb3SyncHandler.NONE,
    val lichVmLogFileHandler: LichVmLogFileHandler = LichVmLogFileHandler.NONE,
    val parentJob: Job? = null,
    val onProxyHandoff: ((durationMs: Double, retryCount: Int, success: Boolean, gateWaitMs: Double) -> Unit)? = null,
    val onDatabaseOpened: ((Double) -> Unit)? = null,
)

/**
 * The app-wide dependency graph, shared by every platform, and wired identically everywhere from
 * the [AppPlatform] each entry point supplies.
 *
 * Made by [open], which hands it out only once its settings are loaded.
 */
class AppContainer private constructor(
    private val database: PrefsDatabase,
    platform: AppPlatform,
    private val lichVmClientFactory: (() -> HttpClient)? = null,
) {
    private val warlockDirs = platform.warlockDirs
    private val fileSystem = platform.fileSystem
    private val soundPlayer = platform.soundPlayer
    private val warlockProxyFactory = platform.warlockProxyFactory
    private val lichVmUploadPreparer = platform.lichVmUploadPreparer
    private val lichVmDb3SyncHandler = platform.lichVmDb3SyncHandler
    internal val lichVmLogFileHandler = platform.lichVmLogFileHandler
    private val onProxyHandoff = platform.onProxyHandoff

    /** Held here so the UI can reach it; see [AppPlatform.crashReporting]. */
    val crashReporting = platform.crashReporting
    internal val ioDispatcher = platform.ioDispatcher
    internal val networkDispatcher = platform.networkDispatcher

    val externalScope = CoroutineScope(SupervisorJob(platform.parentJob) + ioDispatcher)

    // One selector for every SGE and telnet connection; the job lets close() await its actor.
    private val selectorJob = SupervisorJob()

    @Suppress("MissingUseCall") // Owned by AppContainer and closed in close().
    private val lazySelectorManager = lazy { SelectorManager(selectorJob + networkDispatcher) }

    val selectorManager: SelectorManager get() = lazySelectorManager.value

    // The loaded skin and current dark-mode are pushed here by the platform entry points; the
    // skin's "presets" section (resolved for the mode) becomes the default text styles.
    val skin = MutableStateFlow<Map<String, SkinObject>>(emptyMap())
    val skinLoadError = MutableStateFlow<String?>(null)
    val darkMode = MutableStateFlow(false)
    val skinPresets: StateFlow<Map<String, StyleDefinition>> =
        combine(skin, darkMode) { skinMap, isDark -> skinMap.toPresets(isDark) }
            .stateIn(externalScope, SharingStarted.Eagerly, emptyMap())

    // Highlights, names, and variables live in human-editable TOML files (one per character)
    // rather than the database. The store owns them in memory and persists on every change; a
    // one-time migration copies any existing rows out of SQLite on first launch.
    val characterConfigStore = CharacterConfigStore(warlockDirs.configDir, fileSystem)

    // Client-wide settings and the connection/character registry live in their own TOML files
    // (client.toml, connections.toml), separate from the per-character files above.
    val clientConfigStore = ClientConfigStore(warlockDirs.configDir, fileSystem)

    // Derived data, refetched from the server whenever it is missing, so it lives with the data
    // rather than the configuration.
    val commandListStore = CommandListStore(warlockDirs.dataDir)

    /**
     * Where a failed settings *write* goes, so the app can tell the user their changes are being
     * dropped. The app shell observes [SettingsProblems.current] and shows what is in it; nothing
     * else needs to know that saving can fail. A settings store that cannot be *read* is a different
     * matter and never gets here: it stops the launch (see [SettingsUnreadableException]).
     */
    val settingsProblems = SettingsProblems(warlockDirs.configDir)

    private val _lichVmSyncWarnings = MutableStateFlow<List<String>>(emptyList())
    val lichVmSyncWarnings: StateFlow<List<String>> = _lichVmSyncWarnings.asStateFlow()

    fun reportLichVmSyncWarning(message: String) {
        _lichVmSyncWarnings.update { it + message }
    }

    fun dismissLichVmSyncWarning() {
        _lichVmSyncWarnings.update { it.drop(1) }
    }

    val variableRepository = VariableRepository(characterConfigStore)
    val characterRepository = CharacterRepository(clientConfigStore)
    val windowSettingRepository =
        WindowSettingsRepository(database.windowSettingsDao(), characterConfigStore, settingsProblems)
    val macroRepository =
        MacroRepository(
            database.macroDao(),
            characterConfigStore,
            KeyboardKeyMappings.keyCodeMap,
            KeyboardKeyMappings.reverseKeyCodeMap,
        )
    val accountRepository = AccountRepository(database.accountDao(), settingsProblems)
    val highlightRepository = HighlightRepositoryImpl(characterConfigStore)
    val nameRepository = NameRepositoryImpl(characterConfigStore)
    val ignoreRepository = IgnoreRepository(characterConfigStore)
    val presetRepository = PresetRepository(characterConfigStore)
    val progressBarSettingRepository = ProgressBarSettingRepository(characterConfigStore)
    val clientSettings =
        ClientSettingRepository(database.clientSettingDao(), clientConfigStore, warlockDirs, settingsProblems)
    val loggingRepository = LoggingRepository(clientSettings, externalScope)
    val scriptDirRepository =
        ScriptDirRepository(
            scriptDirDao = database.scriptDirDao(),
            warlockDirs = warlockDirs,
            settingsProblems = settingsProblems,
        )
    val characterSettingsRepository =
        CharacterSettingsRepository(
            characterSettingsQueries = database.characterSettingDao(),
            store = characterConfigStore,
            settingsProblems = settingsProblems,
        )
    val connectionRepository =
        ConnectionRepository(
            store = clientConfigStore,
            accountDao = database.accountDao(),
        )
    val connectionSettingsRepository = ConnectionSettingsRepository(clientConfigStore)
    val aliasRepository = AliasRepository(characterConfigStore)
    val actionRepository = ActionRepository(characterConfigStore)
    val alterationRepository = AlterationRepository(characterConfigStore)
    val commandHistoryRepository = CommandHistoryRepository(characterConfigStore, fileSystem, ioDispatcher)

    /**
     * Loads the config files, runs the one-time DB->TOML migration and seeds default macros, in that
     * order, then starts watching for external edits.
     *
     * Throws [SettingsUnreadableException] when the config files could not be read, so the entry
     * point can tell the user and stop rather than come up with empty settings and save them over
     * the real ones.
     */
    private suspend fun load() {
        // Reading the config files is the fatal step, and *any* failure of it counts, not only the
        // SettingsUnreadableException the stores raise for a file they could identify as damaged.
        // Everything downstream reads absent data as "nothing saved yet", so a load that failed for
        // a reason we did not anticipate would come up empty and then save that over the real
        // settings -- and kotlinx-io is not always specific about why a read failed. Stopping is
        // the safe default; guessing is not.
        try {
            loadConfigStores(characterConfigStore::load, clientConfigStore::load)
        } catch (e: CancellationException) {
            // The caller went away; the files are fine.
            throw e
        } catch (e: Throwable) {
            Logger.e(e) { "Failed to read the config files" }
            throw e as? SettingsUnreadableException
                ?: SettingsUnreadableException(
                    SettingsProblem.unreadable(
                        what = "your settings",
                        reason = e.describeForUser(),
                        settingsLocation = warlockDirs.configDir,
                    ),
                    cause = e,
                )
        }
        // The rest is best-effort: a migration or a macro seed that fails leaves the user's settings
        // as they were, so it is logged rather than fatal. A failed migration is tried again on the
        // next launch.
        val migration =
            ConfigMigration(
                store = characterConfigStore,
                clientConfigStore = clientConfigStore,
                characterDao = database.characterDao(),
                highlightDao = database.highlightDao(),
                nameDao = database.nameDao(),
                variableDao = database.variableDao(),
                aliasDao = database.aliasDao(),
                alterationDao = database.alterationDao(),
                presetStyleDao = database.presetStyleDao(),
                progressBarSettingDao = database.progressBarSettingDao(),
                windowSettingsDao = database.windowSettingsDao(),
                characterSettingDao = database.characterSettingDao(),
                clientSettingDao = database.clientSettingDao(),
                connectionDao = database.connectionDao(),
                macroRepository = macroRepository,
                fileSystem = fileSystem,
                configDirectory = warlockDirs.configDir,
            )
        val migrated =
            runCatchingCancellable { migration.migrateIfNeeded() }
                .onFailure { Logger.e(it) { "Failed to migrate settings to config files" } }
                .isSuccess
        if (migrated) {
            runCatchingCancellable {
                // Seed default global macros on first run and merge in newly added defaults on upgrade,
                // after migration so any migrated macros win. Defer while migration is pending.
                macroRepository.seedAndMigrateDefaultMacros(clientSettings)
            }.onFailure {
                Logger.e(it) { "Failed to set up the default macros" }
            }
        }
        // Pick up external edits and writes from other app instances for the app's life.
        characterConfigStore.startWatching(externalScope)
        clientConfigStore.startWatching(externalScope)
    }

    private val scriptEngineRepository =
        WarlockScriptEngineRepositoryImpl(
            engines =
                listOf(
                    WslEngine(highlightRepository, nameRepository, variableRepository, soundPlayer, fileSystem),
                    LuaEngine(variableRepository, soundPlayer, fileSystem),
                ),
            scriptDirRepository = scriptDirRepository,
            fileSystem = fileSystem,
        )

    internal val scriptManagerFactory: ScriptManagerFactory =
        ScriptManagerFactoryImpl(
            fileSystem = fileSystem,
            scriptEngineRepository = scriptEngineRepository,
            externalScope = externalScope,
        )

    val wraythImporter =
        WraythImporter(
            highlightRepository = highlightRepository,
            nameRepository = nameRepository,
            ignoreRepository = ignoreRepository,
            macroRepository = macroRepository,
            fileSystem = fileSystem,
        )

    val gameViewModelFactory by lazy { GameViewModelFactory(this) }

    val sgeClientFactory: SgeClientFactory =
        object : SgeClientFactory {
            override fun create(): SgeClient = SgeClientImpl(networkDispatcher, selectorManager)
        }

    val warlockClientFactory: WarlockClientFactory =
        object : WarlockClientFactory {
            override fun createClient(
                windowRegistry: WindowRegistry,
                socket: WarlockSocket,
            ): WarlockClient =
                WraythClient(
                    characterRepository = characterRepository,
                    windowRegistry = windowRegistry,
                    fileLogging = loggingRepository,
                    ioDispatcher = networkDispatcher,
                    socket = socket,
                    commandListStore = commandListStore,
                )
        }

    val telnetClientFactory by lazy {
        TelnetClientFactory(
            characterRepository = characterRepository,
            loggingRepository = loggingRepository,
            ioDispatcher = networkDispatcher,
        )
    }

    val windowRegistryFactory by lazy {
        WindowRegistryFactory(
            settingRepository = clientSettings,
            soundPlayer = soundPlayer,
            highlightRepository = highlightRepository,
            nameRepository = nameRepository,
            ignoreRepository = ignoreRepository,
            presetRepository = presetRepository,
            characterSettingsRepository = characterSettingsRepository,
            windowSettingsRepository = windowSettingRepository,
            skinPresets = skinPresets,
            alterationRepository = alterationRepository,
            parentJob = externalScope.coroutineContext.job,
        )
    }

    private val cioDispatcher = JobTrackingDispatcher(networkDispatcher)

    private val lazyMudMobileHttpClient = lazy(::newMudMobileHttpClient)

    val mudMobileHttpClient: HttpClient get() = lazyMudMobileHttpClient.value

    private fun newMudMobileHttpClient(): HttpClient =
        HttpClient(CIO) {
            engine { dispatcher = cioDispatcher }
            // The REST API rides this client, and so does the game stream: MUD Mobile's router
            // speaks WebSocket, which is the one transport every platform we target can open.
            install(WebSockets)
            install(HttpTimeout) {
                // The bound on the API calls, so a service that is down or mid-maintenance fails
                // with something to show the user instead of sitting there. CIO defaults to the
                // same 15s, but only the plugin's is a number: the engine's goes unreported, which
                // is what left "request_timeout=unknown ms" in the log of a real outage. It does not
                // touch the game stream either way - both the plugin and the engine exempt WebSocket
                // requests, which is what lets the router hold a connection through its cold boot.
                requestTimeoutMillis = 15_000
            }
        }

    val mudMobileApi by lazy { MudMobileApi(mudMobileHttpClient) }

    private val lazyLichVmHttpClientSlot =
        LazyCloseableSlot(
            create = { lichVmClientFactory?.invoke() ?: newLichVmHttpClient(cioDispatcher) },
            dispose = HttpClient::close,
        )

    fun createLichVmApi(baseUrl: String): LichVmApi =
        LichVmApi(
            httpClient = lazyLichVmHttpClientSlot.get(),
            baseUrl = baseUrl,
        )

    /**
     * Keeps the scripts MUDs send. They are fetched by a client of their own, which does not
     * follow redirects: the store checks where a script is fetched from (never this machine or
     * its network), and a redirect would go somewhere it has not checked.
     */
    val mudScriptStore by lazy {
        MudScriptStore(
            characterConfigStore = characterConfigStore,
            fileSystem = fileSystem,
            fetcher = HttpMudScriptFetcher(newMudScriptHttpClient()),
        )
    }

    // Backs up / syncs the per-character TOML settings to the user's MUD Mobile account.
    val warlockSettingsSync by lazy {
        WarlockSettingsSync(
            api = mudMobileApi,
            configDirectory = warlockDirs.configDir,
            fileSystem = fileSystem,
            tokenProvider = { clientSettings.getMudMobileToken() },
            writeThroughStore = { path, content -> characterConfigStore.writeSectionFile(path, content) },
        )
    }

    val mudMobileConnectUseCase by lazy {
        MudMobileConnectUseCase(
            api = mudMobileApi,
            httpClient = mudMobileHttpClient,
            sgeClientFactory = sgeClientFactory,
            warlockClientFactory = warlockClientFactory,
            windowRegistryFactory = windowRegistryFactory,
            ioDispatcher = networkDispatcher,
        )
    }

    val mudMobileDiscoverUseCase by lazy {
        MudMobileDiscoverUseCase(
            api = mudMobileApi,
            sgeClientFactory = sgeClientFactory,
        )
    }

    private val lichVmSessionApi: LichVmSessionApi =
        LichVmSessionApiAdapter(
            apiForBaseUrl = ::createLichVmApi,
        )

    internal fun createLichVmSocketAgent(): LichVmSocketAgent =
        LichVmSocketAgent(
            httpClient = { lazyLichVmHttpClientSlot.get() },
            scope = CoroutineScope(externalScope.coroutineContext + networkDispatcher),
            onLog = { line -> lichVmLogger.d { line } },
            onSyncWarning = ::reportLichVmSyncWarning,
        )

    val lichVmConnectUseCase by lazy {
        LichVmConnectUseCase(
            api = lichVmSessionApi,
            settingsProvider = clientSettings::getLichVmSettings,
            uploadPreparer = lichVmUploadPreparer,
            db3SyncHandler = lichVmDb3SyncHandler,
            logFileHandler = lichVmLogFileHandler,
            authenticate = ::authenticateLichVmConnection,
            createAgent = ::createLichVmSocketAgent,
            createGame = { agent, reconnect, starter ->
                createLichVmGameHandle(
                    agent = agent,
                    reconnect = reconnect,
                    starter = starter,
                    warlockClientFactory = warlockClientFactory,
                    windowRegistryFactory = windowRegistryFactory,
                )
            },
        )
    }

    val lichVmGroupConnectUseCase by lazy {
        LichVmGroupConnectUseCase(
            api = lichVmSessionApi,
            settingsProvider = clientSettings::getLichVmSettings,
            uploadPreparer = lichVmUploadPreparer,
            db3SyncHandler = lichVmDb3SyncHandler,
            logFileHandler = lichVmLogFileHandler,
            authenticate = ::authenticateLichVmConnection,
            createAgent = ::createLichVmSocketAgent,
            createGames = { agent, starters ->
                createLichVmGroupGameHandles(
                    agent = agent,
                    starters = starters,
                    warlockClientFactory = warlockClientFactory,
                    windowRegistryFactory = windowRegistryFactory,
                )
            },
        )
    }

    private suspend fun authenticateLichVmConnection(
        sgeSettings: SgeSettings,
        connection: StoredConnection,
        password: String,
    ): List<String> {
        val sgeClient = sgeClientFactory.create()
        return try {
            val result =
                sgeClient.autoConnect(
                    settings = sgeSettings,
                    connection =
                        connection.copy(
                            password = password,
                            proxySettings = ConnectionProxySettings.NONE,
                        ),
                )
            when (result) {
                is AutoConnectResult.Failure -> throw LichVmLoginException(result.reason)
                is AutoConnectResult.Success -> result.credentials.salLines
            }
        } finally {
            sgeClient.close()
        }
    }

    val settingsViewModelFactory by lazy {
        SettingsViewModelFactory(
            characterRepository = characterRepository,
            characterSettingsRepository = characterSettingsRepository,
            clientSettingRepository = clientSettings,
            scriptDirRepository = scriptDirRepository,
            variableRepository = variableRepository,
            macroRepository = macroRepository,
            highlightRepository = highlightRepository,
            nameRepository = nameRepository,
            ignoreRepository = ignoreRepository,
            presetRepository = presetRepository,
            aliasRepository = aliasRepository,
            actionRepository = actionRepository,
            alterationRepository = alterationRepository,
            accountRepository = accountRepository,
            windowSettingRepository = windowSettingRepository,
            wraythImporter = wraythImporter,
        )
    }

    val connectToTelnetUseCase by lazy {
        ConnectToTelnetUseCase(
            windowRegistryFactory = windowRegistryFactory,
            telnetClientFactory = telnetClientFactory,
            ioDispatcher = networkDispatcher,
            selectorManager = selectorManager,
        )
    }

    val connectToGameUseCase by lazy {
        ConnectToGameUseCase(
            warlockProxyFactory = warlockProxyFactory,
            windowRegistryFactory = windowRegistryFactory,
            warlockClientFactory = warlockClientFactory,
            dirs = warlockDirs,
            ioDispatcher = ioDispatcher,
            networkDispatcher = networkDispatcher,
            selectorManager = selectorManager,
            onProxyHandoff = onProxyHandoff,
        )
    }

    val settingsTransferUseCase by lazy {
        SettingsTransferUseCase(exportRepository)
    }

    val exportRepository by lazy {
        ExportRepository(
            accountDao = database.accountDao(),
            characterSettingDao = database.characterSettingDao(),
            clientSettingDao = database.clientSettingDao(),
            scriptDirDao = database.scriptDirDao(),
            windowSettingsDao = database.windowSettingsDao(),
            characterConfigStore = characterConfigStore,
            clientConfigStore = clientConfigStore,
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun close() {
        // Shutdown is non-cancellable from the moment the slot closes: a caller that is cancelled
        // while waiting for first use must not leave the slot closed with its client stranded.
        withContext(NonCancellable) {
            val lichVmHttpClients = lazyLichVmHttpClientSlot.close()
            val selector = lazySelectorManager.takeIf { it.isInitialized() }?.value
            val clients =
                listOfNotNull(
                    lazyMudMobileHttpClient.takeIf { it.isInitialized() }?.value,
                ) + lichVmHttpClients
            val engineJobs = clients.mapNotNull { it.engine.coroutineContext.get(Job) }
            selector?.close()
            selectorJob.complete()
            // HttpClient.close() only completes its job, so in-flight requests keep running until they
            // finish on their own. Cancel them, so the engine retires its connections and selector
            // before the joins below time out on work that is still in flight.
            clients.forEach { it.coroutineContext.get(Job)?.cancel(CancellationException("App shutting down")) }
            clients.forEach { it.close() }
            withTimeoutOrNull(2.seconds) {
                (
                    listOfNotNull(selectorJob) +
                        engineJobs +
                        engineJobs.flatMap {
                            it.parent
                                ?.children
                                .orEmpty()
                                .toList()
                        } +
                        cioDispatcher.activeJobs
                ).filterNot { it.isCompleted }
                    .forEach { it.join() }
            }
        }
    }

    companion object {
        /**
         * Opens the settings database in [databaseDirectory] (see [openPrefsDatabase]), builds the
         * container on it and loads its settings (see [load]) before handing it out, so nothing ever
         * sees the stores before the user's settings are in them. The work runs on the platform's IO
         * dispatcher, whatever thread the caller waits on.
         *
         * Throws [SettingsUnreadableException] when the settings could not be read: the entry point
         * tells the user and stops.
         */
        suspend fun open(
            platform: AppPlatform,
            databaseDirectory: Path,
            databaseBuilder: (databaseFilePath: String) -> RoomDatabase.Builder<PrefsDatabase>,
        ): AppContainer = open(platform, databaseDirectory, databaseBuilder, lichVmClientFactory = null)

        internal suspend fun open(
            platform: AppPlatform,
            databaseDirectory: Path,
            databaseBuilder: (databaseFilePath: String) -> RoomDatabase.Builder<PrefsDatabase>,
            lichVmClientFactory: (() -> HttpClient)?,
        ): AppContainer =
            withContext(platform.ioDispatcher) {
                val databaseStart = TimeSource.Monotonic.markNow()
                val database = openPrefsDatabase(databaseDirectory, platform.fileSystem, databaseBuilder)
                platform.onDatabaseOpened?.invoke(databaseStart.elapsedNow().inWholeMicroseconds / 1000.0)
                val container = AppContainer(database, platform, lichVmClientFactory)
                try {
                    container.load()
                } catch (e: Throwable) {
                    // Nobody will have this container: stop what its scope already runs, and let go
                    // of the database.
                    container.externalScope.cancel()
                    bestEffort("close the database") { database.close() }
                    throw e
                }
                container
            }
    }
}

private val lichVmLogger = Logger.withTag("LichVm")

/**
 * Dedicated client for the Lich VM control plane: authenticated requests must not follow
 * redirects, and creation can legitimately take longer than the MUD Mobile request timeout.
 * No logging plugin is installed, since responses carry session credentials.
 */
internal fun newLichVmHttpClient(dispatcher: CoroutineDispatcher): HttpClient =
    HttpClient(CIO) {
        engine { this.dispatcher = dispatcher }
        followRedirects = false
        expectSuccess = false
        // The game stream rides a WebSocket upgraded from this client (see LichVmSocket).
        install(WebSockets)
        install(HttpTimeout) {
            requestTimeoutMillis = 30_000L
            connectTimeoutMillis = 15_000L
            socketTimeoutMillis = 30_000L
        }
    }

/**
 * Lazily creates the single value a part of the container owns and hands it out, refusing calls
 * once [close] has run. Construction and shutdown are serialized: a [get] call racing [close]
 * either publishes its value for [close] to return, or hands the value it built to [close]
 * instead of disposing it itself, so teardown sees every resource the slot created.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class LazyCloseableSlot<T : Any>(
    private val create: () -> T,
    private val dispose: (T) -> Unit,
) {
    private sealed interface State<out V> {
        data object Uninitialized : State<Nothing>

        class Initialized<V>(
            val value: V,
        ) : State<V>

        data object Closed : State<Nothing>
    }

    private val state = AtomicReference<State<T>>(State.Uninitialized)

    // Calls between reading the state and finishing with a value. close() waits for this to
    // drain, so a value still being constructed reaches the closer.
    private val inFlight = MutableStateFlow(0)

    // Values built by calls that lost to close(): the closer owns them and hands them back.
    private val adopted = AtomicReference<List<T>>(emptyList())

    fun get(): T {
        inFlight.update { it + 1 }
        try {
            while (true) {
                when (val current = state.load()) {
                    is State.Initialized -> {
                        return current.value
                    }

                    State.Closed -> {
                        error("The container is closed")
                    }

                    State.Uninitialized -> {
                        val value = create()
                        if (state.compareAndSet(current, State.Initialized(value))) {
                            return value
                        }
                        when (state.load()) {
                            is State.Initialized -> {
                                // Another caller initialized it: this value is not the slot's.
                                dispose(value)
                            }

                            State.Closed -> {
                                // Shutdown claimed the slot while we built: hand the value to the
                                // closer, which returns it for the container to dispose and await.
                                adopt(value)
                                error("The container is closed")
                            }

                            State.Uninitialized -> {
                                // Another CAS lost while still uninitialized: loop and retry.
                            }
                        }
                    }
                }
            }
        } finally {
            inFlight.update { it - 1 }
        }
    }

    /**
     * Marks the slot closed, waits for calls still holding it, and returns every value the slot
     * created, including one a racing [get] built after close was requested. The wait is
     * non-cancellable so a cancelled caller cannot leave a value it never returned stranded.
     */
    suspend fun close(): List<T> =
        withContext(NonCancellable) {
            var existing: T? = null
            while (true) {
                when (val current = state.load()) {
                    State.Closed -> {
                        break
                    }

                    State.Uninitialized -> {
                        if (state.compareAndSet(current, State.Closed)) {
                            break
                        }
                    }

                    is State.Initialized -> {
                        if (state.compareAndSet(current, State.Closed)) {
                            existing = current.value
                            break
                        }
                    }
                }
            }
            inFlight.first { it == 0 }
            val values = takeAdopted()
            if (existing == null) values else listOf(existing) + values
        }

    private fun adopt(value: T) {
        while (true) {
            val current = adopted.load()
            if (adopted.compareAndSet(current, current + value)) return
        }
    }

    private fun takeAdopted(): List<T> {
        while (true) {
            val current = adopted.load()
            if (current.isEmpty()) return emptyList()
            if (adopted.compareAndSet(current, emptyList())) return current
        }
    }
}

private class JobTrackingDispatcher(
    private val delegate: CoroutineDispatcher,
) : CoroutineDispatcher() {
    private val tracked = MutableStateFlow<Set<Job>>(emptySet())

    val activeJobs: Set<Job> get() = tracked.value

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        context[Job]?.let { job ->
            if (job !in tracked.value) {
                tracked.update { it + job }
                job.invokeOnCompletion { tracked.update { jobs -> jobs - job } }
            }
        }
        delegate.dispatch(context, block)
    }
}

/**
 * Open the prefs database for the current schema version, applying the versioned-snapshot
 * strategy. Platform entry points call this with a factory that produces a platform-correct
 * [RoomDatabase.Builder] (Android needs a Context, JVM/iOS do not). The legacy single-file
 * name was `prefs.db`; on first launch after this change it is renamed to `warlock-vN.db`.
 *
 * Throws [SettingsUnreadableException] when the database cannot be opened, so the caller can tell
 * the user and stop. Carrying on is not an option worth having: every store treats missing data as
 * "nothing saved yet", so an app that started anyway would come up with empty settings and then
 * write them over a database that was only unreachable, not empty. Issue DESKTOP-3Y is what this
 * replaces -- a user whose volume had gone read-only, so Room could not create the `.lck` file it
 * locks while opening, and the `IllegalStateException` came out of the first query on the main
 * thread before a window ever appeared, telling them nothing.
 *
 * The check is a real query rather than a guess about the filesystem, because Room builds lazily:
 * `build()` does no I/O, and the file is opened, migrated and locked by whatever touches it first.
 * Probing here is what moves that moment somewhere it can be handled and reported.
 */
suspend fun openPrefsDatabase(
    directory: Path,
    fileSystem: FileSystem,
    builderFactory: (databaseFilePath: String) -> RoomDatabase.Builder<PrefsDatabase>,
): PrefsDatabase {
    val sqlDriver = BoundedSqliteDriver(BundledSQLiteDriver())
    // Held so the catch can close a database that was built before the failure. The snapshot work
    // can throw too -- creating the directory, seeding from an older snapshot -- and on the
    // read-only volume this is written for, that is just as fatal as the open itself.
    var built: PrefsDatabase? = null
    try {
        val database =
            openVersionedDatabase(
                directory = directory,
                fileSystem = fileSystem,
                currentVersion = PREFS_DATABASE_VERSION,
                legacyFileName = "prefs.db",
                buildDatabase = { dbPath ->
                    builderFactory(dbPath.toString())
                        .setDriver(sqlDriver)
                        .addMigrations(MIGRATION_10_11, MIGRATION_14_16, MIGRATION_20_21)
                        .build()
                },
                checkpoint = { dbPath -> checkpointDatabase(dbPath, fileSystem, sqlDriver) },
                readSchemaVersion = { dbPath -> readSchemaVersion(dbPath, fileSystem, sqlDriver) },
            ).also { built = it }
        // Any read will do; this one opens the file, runs pending migrations and takes Room's lock.
        database.clientSettingDao().getAll()
        return database
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        snapshotLogger.e(e) { "Could not open the preferences database" }
        bestEffort("close the database") { built?.close() }
        throw SettingsUnreadableException(
            SettingsProblem.unreadable(
                what = "your settings database",
                reason = e.describeForUser(),
                settingsLocation = directory.toString(),
            ),
            cause = e,
        )
    }
}

private val snapshotLogger = Logger.withTag("DatabaseSnapshot")

/**
 * Fold a source database's write-ahead log into its main `.db` file (via
 * `PRAGMA wal_checkpoint(TRUNCATE)`) so that copying the main file alone captures all committed
 * data. Best-effort: a non-WAL database makes this a no-op, and any failure is logged rather than
 * aborting startup.
 */
private fun checkpointDatabase(
    path: Path,
    fileSystem: FileSystem,
    sqlDriver: SQLiteDriver,
) {
    if (!fileSystem.exists(path)) return
    runCatching {
        sqlDriver.open(path.toString()).use { connection ->
            connection.execSQL("PRAGMA wal_checkpoint(TRUNCATE)")
        }
    }.onFailure { snapshotLogger.w(it) { "Failed to checkpoint ${path.name} before seeding snapshot" } }
}

/**
 * Read a database file's `PRAGMA user_version` -- the schema version Room stamps once it has
 * migrated the file. Best-effort: a missing or unreadable file reports null, which the snapshot
 * machinery reads as "no evidence either way" and leaves the file alone.
 */
private fun readSchemaVersion(
    path: Path,
    fileSystem: FileSystem,
    sqlDriver: SQLiteDriver,
): Int? {
    if (!fileSystem.exists(path)) return null
    return runCatching {
        sqlDriver.open(path.toString()).use { connection ->
            connection.prepare("PRAGMA user_version").use { statement ->
                if (statement.step()) statement.getInt(0) else null
            }
        }
    }.onFailure { snapshotLogger.w(it) { "Failed to read the schema version of ${path.name}" } }
        .getOrNull()
}

/** Loads both config stores concurrently; they share no state, so each waits on its own file. */
internal suspend fun loadConfigStores(
    loadCharacter: suspend () -> Unit,
    loadClient: suspend () -> Unit,
) {
    coroutineScope {
        val character = async { loadCharacter() }
        val client = async { loadClient() }
        character.await()
        client.await()
    }
}
