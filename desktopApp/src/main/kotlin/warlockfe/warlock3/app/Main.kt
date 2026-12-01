package warlockfe.warlock3.app

import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.rememberWindowState
import androidx.room3.Room
import androidx.room3.RoomDatabase
import ca.gosyer.appdirs.AppDirs
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import co.touchlab.kermit.platformLogWriter
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.versionOption
import com.github.ajalt.clikt.parameters.types.boolean
import com.github.ajalt.clikt.parameters.types.int
import dev.nucleusframework.application.DecoratedWindow
import dev.nucleusframework.application.nucleusApplication
import dev.nucleusframework.core.runtime.AppImageIntegration
import dev.nucleusframework.core.runtime.AppImageIntegrationResult
import dev.nucleusframework.core.runtime.AppImageIntegrationStatus
import dev.nucleusframework.core.runtime.NucleusApp
import dev.nucleusframework.updater.NucleusUpdater
import dev.nucleusframework.updater.UpdateInfo
import dev.nucleusframework.updater.UpdateResult
import dev.nucleusframework.updater.provider.GitHubProvider
import io.github.vinceglb.filekit.FileKit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import kotlinx.io.files.SystemFileSystem
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.foundation.theme.LocalContentColor
import org.jetbrains.jewel.ui.component.HorizontalProgressBar
import org.jetbrains.jewel.ui.component.Text
import warlockfe.warlock3.app.updater.ChannelUpdater
import warlockfe.warlock3.app.updater.channelsToCheck
import warlockfe.warlock3.compose.AppContainer
import warlockfe.warlock3.compose.TelnetConnectResult
import warlockfe.warlock3.compose.crash.CrashReporting
import warlockfe.warlock3.compose.desktop.shim.WarlockAlertDialog
import warlockfe.warlock3.compose.desktop.shim.WarlockButton
import warlockfe.warlock3.compose.desktop.shim.WarlockDialog
import warlockfe.warlock3.compose.desktop.shim.WarlockOutlinedButton
import warlockfe.warlock3.compose.desktop.theme.WarlockDesktopTheme
import warlockfe.warlock3.compose.desktop.theme.WarlockTitleBar
import warlockfe.warlock3.compose.desktop.ui.game.DetachedGameWindows
import warlockfe.warlock3.compose.desktop.ui.game.LeaderItem
import warlockfe.warlock3.compose.desktop.ui.settings.DesktopCrashReportingNotice
import warlockfe.warlock3.compose.generated.resources.Res
import warlockfe.warlock3.compose.generated.resources.app_icon
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.model.WindowBounds
import warlockfe.warlock3.compose.observeSkin
import warlockfe.warlock3.compose.openPrefsDatabase
import warlockfe.warlock3.compose.ui.window.StreamProfiling
import warlockfe.warlock3.compose.util.LocalSkin
import warlockfe.warlock3.compose.util.SentryCrashReporter
import warlockfe.warlock3.compose.util.configureWarlockImageLoader
import warlockfe.warlock3.compose.util.rememberSafeClipboard
import warlockfe.warlock3.core.client.GameCharacter
import warlockfe.warlock3.core.client.JavaProxy
import warlockfe.warlock3.core.client.WarlockSocket
import warlockfe.warlock3.core.prefs.PrefsDatabase
import warlockfe.warlock3.core.prefs.SettingsProblem
import warlockfe.warlock3.core.prefs.SettingsUnreadableException
import warlockfe.warlock3.core.prefs.ThemeSetting
import warlockfe.warlock3.core.prefs.repositories.ClientSettingRepository
import warlockfe.warlock3.core.prefs.repositories.MainWindowBounds
import warlockfe.warlock3.core.sge.AutoConnectResult
import warlockfe.warlock3.core.sge.ConnectionProtocol
import warlockfe.warlock3.core.sge.ConnectionProxySettings
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.core.sge.SimuGameCredentials
import warlockfe.warlock3.core.sge.parseSalCredentials
import warlockfe.warlock3.core.util.DesktopSoundPlayer
import warlockfe.warlock3.core.util.WarlockDirs
import warlockfe.warlock3.wrayth.network.FeedProfiling
import java.io.File
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val version = NucleusApp.version?.takeIf { it.isNotBlank() }

// Nucleus bakes the version into the app's generated properties, including for `./gradlew run`,
// where it is "0.0.0-dev". Treat any 0.0.0.x (or absent) version as a dev build with no real
// release behind it.
private val isDev = version?.startsWith("0.0.0") ?: true

/**
 * Routes a forwarded launch: a `--tabbed` one joins the first window that is not closing, while a default
 * launch (or one with no window left to join) gets a window of its own.
 */
internal fun openForwardedTab(
    request: LaunchRequest,
    tab: GameState,
    windowGroups: List<GameWindowGroup>,
    addGroup: (GameState) -> Unit,
) {
    val group = if (request.tabbed) windowGroups.firstOrNull { !it.closing } else null
    if (group != null) group.addTab(tab, select = true) else addGroup(tab)
}

/** Outcome of a single-instance attempt: the endpoint this process owns, or a delegation/bypass. */
internal data class SingleInstanceResult(
    val endpoint: AutoCloseable?,
    val delegated: Boolean,
    val refused: Boolean,
)

/**
 * Runs the single-instance handshake, keeping every bypass and outcome in one place: a `--stdin`,
 * `--input`, `--single-instance false`, or `--profile` launch must stay local and never contact or
 * forward to a running instance. A profiled launch especially cannot be forwarded, because a
 * `LaunchRequest` carries no `--profile` and its sampler must run in this process.
 */
internal fun acquireSingleInstance(
    singleInstance: Boolean,
    stdin: Boolean,
    hasInputFiles: Boolean,
    profile: Boolean,
    portFile: File,
    logger: Logger,
    request: LaunchRequest,
    onBeginShutdown: () -> Unit,
    onQuery: (String) -> Boolean?,
    onLaunchReceived: (LaunchRequest, Long, String?) -> Boolean,
): SingleInstanceResult {
    if (!singleInstance || stdin || hasInputFiles || profile) return SingleInstanceResult(null, false, false)
    var refused = false
    // Only a completed handshake can delegate. If opening the lock file or contacting the peer throws,
    // the outcome is unknown to us, so this process must open its own window instead of exiting.
    var delegated = false
    val endpoint =
        runCatching {
            SingleInstanceHelper
                .acquireOrDelegate(
                    portFile,
                    logger,
                    request,
                    onBeginShutdown = onBeginShutdown,
                    onQuery = onQuery,
                    onRefused = { refused = true },
                    onLaunchReceived = onLaunchReceived,
                ).also {
                    // A null endpoint with no refusal means the running instance took the launch (or the
                    // outcome was already committed there), so this process must exit rather than open.
                    delegated = it == null && !refused
                }
        }.onFailure { logger.e(it) { "Could not start the single-instance listener" } }.getOrNull()
    return SingleInstanceResult(endpoint, delegated, refused)
}

/**
 * Wires the queue's profiling callbacks to [monitor] and registers their teardown, so the production
 * cleanup can be exercised from tests: disable the monitor first (invalidating its run under the
 * monitor lock) and only then disconnect the callbacks.
 */
internal fun registerPerformanceMonitor(
    monitor: PerformanceMonitor,
    cleanups: MutableList<() -> Unit>,
) {
    StreamProfiling.onReport = monitor::recordStreamReport
    StreamProfiling.onStall = monitor::recordStall
    FeedProfiling.onReport = monitor::recordFeedReport
    FeedProfiling.onStall = monitor::recordFeedStall
    cleanups += {
        monitor.setEnabled(false)
        StreamProfiling.onReport = null
        StreamProfiling.onStall = null
        FeedProfiling.onReport = null
        FeedProfiling.onStall = null
    }
}

/**
 * Takes one sample on [ioDispatcher] and logs it, returning whether a line was published. The run is
 * rechecked on the caller's context immediately before logging: a Stop or restart that committed
 * while the IO sample was in flight — but before Compose cancels the old sampler effect — must not
 * publish a summary for the run that no longer exists.
 */
internal suspend fun sampleAndLogPerformance(
    monitor: PerformanceMonitor,
    perfLogFile: File,
    perfLogger: Logger,
    perfRun: Long,
    windows: Int,
    tabs: Int,
    connected: Int,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): Boolean {
    // Sample and append under the CSV lock so rows stay in sampling order.
    val result =
        withContext(ioDispatcher) {
            monitor.sampleAndAppend(perfLogFile, windows, tabs, connected, perfRun)
        }
    if (result == null) return false
    val current = monitor.state.value
    if (!current.enabled || current.runId != perfRun) return false
    val (sample, written) = result
    perfLogger.i { monitor.formatSummary(sample) }
    if (!written) perfLogger.e { "Could not write $perfLogFile" }
    return true
}

private class WarlockCommand : CliktCommand() {
    val port: Int? by option("-p", "--port", help = "Port to connect to").int()
    val host: String? by option("-H", "--host", help = "Host to connect to")
    val key: String? by option("-k", "--key", help = "Character key to connect with")
    val debug: Boolean by option("-d", "--debug", help = "Enable debug output").flag()
    val stdin: Boolean by option("--stdin", help = "Read input from stdin").flag()
    val inputFiles: List<String> by option(
        "-i",
        "--input",
        help = "Read input from file; repeat to open each file in its own window",
    ).multiple()
    val autoConnectName: String? by option("-c", "--connection", help = "Auto-connect to the named connection")
    val salFile: String? by argument("SAL_FILE", help = "Path to a .sal launch file to connect with").optional()
    val sgeHost: String? by option("--sge-host", help = "Credentials/SGE host")
    val sgePort: Int? by option("--sge-port", help = "Credentials/SGE port").int()
    val sgeSecure: Boolean? by option("--sge-secure", help = "Credentials/SGE uses encryption").boolean()
    val width: Int? by option(
        "--width",
        help = "Window width in \"display pixels\" (1 physical pixel at 160 DPI)",
    ).int()
    val height: Int? by option(
        "--height",
        help = "Window height in \"display pixels\" (1 physical pixel at 160 DPI)",
    ).int()
    val positionX: Int? by option("-x", "--position-x", help = "Position to place the window on the X-axis").int()
    val positionY: Int? by option("-y", "--position-y", help = "Position to place the window on the Y-axis").int()
    val exitOnDisconnect: Boolean by option(
        "--exit-on-disconnect",
        help = "Exit the client when the game connection disconnects",
    ).flag()
    val singleInstance: Boolean by option("--single-instance", help = "Run in single-instance multi-window mode").boolean().default(true)
    val tabbed: Boolean by option("--tabbed", help = "Open the game as a tab in an existing window").flag()
    val profile: Boolean by option("--profile", help = "Enable live performance and stream-queue profiling").flag()

    override fun run() {
        val cleanups = mutableListOf<() -> Unit>()
        var status = 0
        try {
            runApplication(cleanups)
        } catch (e: StartupExit) {
            status = e.status
        } finally {
            cleanups.forEach { runCatching { it() } }
        }
        exitProcess(status)
    }

    @OptIn(FlowPreview::class, ExperimentalFoundationApi::class)
    private fun runApplication(cleanups: MutableList<() -> Unit>) {
        val started = TimeSource.Monotonic.markNow()
        Logger.setLogWriters(platformLogWriter())
        ComposeFoundationFlags.isNewContextMenuEnabled = true

        validateLoginOptions()

        val logger = configureLogging()
        val crashReporting = startCrashReporting()

        FileKit.init("warlock")

        // Live telemetry: `--profile` starts it, Help -> Performance toggles it, cleanups stops it.
        val metricRegistry = MetricRegistry()
        registerDefaultCollectors(metricRegistry)
        val uiLag = UiLagProbe(metricRegistry)
        val tabGauges = TabGauges(metricRegistry)
        val groupMirror = GroupMirrorGauges(metricRegistry)
        groupMirror.attachHooks(cleanups)
        A11yGauges(metricRegistry)
        val performanceMonitor =
            PerformanceMonitor(
                initialEnabled = profile,
                telemetry = telemetryForProcess(File(appDirs.getUserDataDir()), ProcessHandle.current().pid(), metricRegistry),
                groupMirror = groupMirror::report,
            )
        registerPerformanceMonitor(performanceMonitor, cleanups)
        val perfLogFile = File(appDirs.getUserDataDir(), "perf-${ProcessHandle.current().pid()}.csv")
        val perfLogger = Logger.withTag("Perf")

        val portFile = File(appDirs.getUserConfigDir(), "single_instance.port")
        val admissionLock = Any()
        val admission = LaunchAdmission(admissionLock)
        val singleInstanceResult =
            acquireSingleInstance(
                singleInstance,
                stdin,
                inputFiles.isNotEmpty(),
                profile,
                portFile,
                logger,
                launchRequest(),
                admission::refuseAll,
                admission::statusOf,
                admission::admit,
            )
        val endpoint = singleInstanceResult.endpoint
        val delegated = singleInstanceResult.delegated
        val refused = singleInstanceResult.refused
        if (delegated) {
            logger.i { "Forwarded this launch to the running Warlock instance" }
            exitProcess(0)
        }
        if (refused) logger.i { "The running Warlock instance refused this launch; continuing without it" }
        cleanups += { endpoint?.close() }
        // Bound the process-wide Coil cache before the first image is loaded.
        configureWarlockImageLoader()
        val credentials = parseCredentials(logger)

        // Settings that are on disk but unreadable stop the launch here rather than further in.
        // Every store treats missing data as "nothing saved yet", so starting anyway would mean
        // coming up with empty settings and then saving them over settings that were only
        // unreachable, not gone.
        val appContainer =
            try {
                buildAppContainer(logger, crashReporting).also { container ->
                    container.observeSkin(logger) { path ->
                        File(path).takeIf { it.exists() }?.readBytes()
                    }
                    // Load config files + run the DB->TOML migration + seed default macros before
                    // any startup reads below (window size, release channel, auto-connect) touch
                    // the config stores.
                    runBlocking { container.initialize() }
                }
            } catch (e: SettingsUnreadableException) {
                reportUnreadableSettingsAndExit(e.problem, logger)
            }
        cleanups += { runBlocking { appContainer.close() } }
        registerAppGauges(metricRegistry, openLoggers = { appContainer.loggingRepository.openLoggerCount })
        val simuCert = runBlocking { Res.readBytes("files/simu.pem") }

        val clientSettings = appContainer.clientSettings
        val initialWidth = runBlocking { clientSettings.getWidth() }?.takeIf { it >= 240 } ?: 640
        val initialHeight = runBlocking { clientSettings.getHeight() }?.takeIf { it >= 240 } ?: 480

        val standardSgeDefaults = SgeSettings("eaccess.play.net", 7910, simuCert, secure = true)
        val sgeLaunchSettings = SgeLaunchSettings(standardSgeDefaults, sgeHost, sgePort, sgeSecure)

        var nextGroupId = 0L

        fun newWindowGroup(tab: GameState) =
            GameWindowGroup(nextGroupId++, tab, TabWindowBounds(appContainer.characterSettingsRepository::saveMainWindowBounds))
        val windowGroups =
            mutableStateListOf<GameWindowGroup>().apply {
                createInitialGameStates(appContainer, credentials, sgeLaunchSettings.primary, logger).forEach { state ->
                    state.initialBounds = WindowBounds(width, height, positionX, positionY)
                    state.exitOnDisconnect = exitOnDisconnect
                    state.sgeSettings = sgeLaunchSettings.primary
                    add(newWindowGroup(state))
                }
            }
        val allGames by derivedStateOf { windowGroups.flatMap { it.tabs } }

        val updater = buildUpdater(clientSettings)
        val updateSupported = updater.isUpdateSupported()

        // Tao windows: the native event loop owns the main thread and there is no AWT in the process.
        nucleusApplication(enableSingleInstance = false, exitProcessOnExit = false) {
            // One sampler for the app, alive only while profiling is on: switching it off cancels the loop.
            // Subscribe to the switch and run only: metric updates belong to the dialog, and letting them
            // recompose the app would add UI work to the frames being measured.
            val perfStatus by
                remember(performanceMonitor) {
                    performanceMonitor.state.map { it.enabled to it.runId }.distinctUntilChanged()
                }.collectAsState(performanceMonitor.state.value.let { it.enabled to it.runId })
            val (perfEnabled, perfRun) = perfStatus
            if (perfEnabled) {
                // Keyed on the run, so Stop cancels this sampler and a restart starts a fresh one.
                LaunchedEffect(perfRun) {
                    while (true) {
                        // Snapshot the live Compose state here: reading it from the IO thread can race
                        // a tab change and see a rebuilt list or mismatched counts.
                        val windows = windowGroups.size
                        val tabsSnapshot = allGames.toList()
                        tabGauges.update(
                            tabsSnapshot.map { g ->
                                (g.screen as? GameScreen.ConnectedGameState)?.viewModel?.let { vm ->
                                    tabStatOf(vm.characterName.value ?: "tab", true, vm.windowUiStates.value)
                                }
                                    ?: TabStat("tab", false, 0, 0, 0, 0)
                            },
                        )
                        groupMirror.update(windowGroups.map { it.mirrorStat() })
                        val tabs = tabsSnapshot.size
                        val connected = tabsSnapshot.count { it.screen is GameScreen.ConnectedGameState }
                        val probeStart = uiLag.started()
                        launch { uiLag.ranOnUi(probeStart) }
                        // Sample and append under the CSV lock so rows stay in sampling order.
                        val logged =
                            sampleAndLogPerformance(
                                performanceMonitor,
                                perfLogFile,
                                perfLogger,
                                perfRun,
                                windows,
                                tabs,
                                connected,
                            )
                        // A cancelled sampler, or one whose run stopped/restarted while sampling, must not
                        // keep looping or publish a line for the old run.
                        if (!logged) return@LaunchedEffect
                        delay(5.seconds)
                    }
                }
            }
            val themeSetting by appContainer.clientSettings.observeTheme().collectAsState(ThemeSetting.AUTO)
            val darkMode =
                when (themeSetting) {
                    ThemeSetting.AUTO -> isSystemInDarkTheme()
                    ThemeSetting.LIGHT -> false
                    ThemeSetting.DARK -> true
                }
            LaunchedEffect(darkMode) { appContainer.darkMode.value = darkMode }
            val skin by appContainer.skin.collectAsState()
            // Advertise an icon on the window itself (_NET_WM_ICON on Linux). Without it, taskbars
            // fall back to a generic icon when no .desktop file is installed (e.g. a bare AppImage).
            val appIcon = painterResource(Res.drawable.app_icon)
            WarlockDesktopTheme(isDark = darkMode) {
                var showUpdateDialog by remember { mutableStateOf(false) }
                var availableUpdate: UpdateInfo? by remember { mutableStateOf(null) }
                val scope = rememberCoroutineScope()
                val actions =
                    remember {
                        WindowGroupActions(windowGroups, admissionLock, scope, admission::refuseAll) { exitApplication() }
                    }

                fun addGroup(tab: GameState) {
                    windowGroups.add(newWindowGroup(tab))
                }

                suspend fun checkUpdate() {
                    when (val result = updater.checkForUpdates()) {
                        is UpdateResult.Available -> {
                            availableUpdate = result.info
                            if (updateSupported && !clientSettings.getIgnoreUpdates()) {
                                showUpdateDialog = true
                            }
                        }

                        is UpdateResult.NotAvailable -> {
                            availableUpdate = null
                        }

                        is UpdateResult.Error -> {
                            logger.e(result.exception) { "Update check failed" }
                        }
                    }
                }

                // Dev builds (version "0.0.0-dev", injected by Nucleus for `./gradlew run`) have no
                // real release to update to, so skip the network update check.
                if (!isDev) {
                    LaunchedEffect(Unit) {
                        withContext(Dispatchers.IO) {
                            checkUpdate()
                        }
                    }
                }

                if (showUpdateDialog) {
                    UpdateDialog(
                        updater = updater,
                        updateSupported = updateSupported,
                        availableUpdate = availableUpdate,
                        clientSettings = clientSettings,
                        logger = logger,
                        onDismiss = { showUpdateDialog = false },
                    )
                }

                // App-wide, and rendered once out here rather than per game window: the failure is
                // the whole app's (every window shares one database), so a user with three windows
                // open should be told once, not three times.
                val settingsProblem by appContainer.settingsProblems.current.collectAsState()
                settingsProblem?.let { problem ->
                    WarlockAlertDialog(
                        title = "Settings problem",
                        text = problem.message,
                        onDismissRequest = { appContainer.settingsProblems.dismiss() },
                        confirmButton = {
                            WarlockButton(
                                onClick = { appContainer.settingsProblems.dismiss() },
                                text = "OK",
                            )
                        },
                        height = 260.dp,
                    )
                }

                // Asked once, and until it is answered nothing is sent. Closing it without choosing
                // leaves the question for next launch. Shown from inside the first game window
                // below rather than out here: a dialog opened at the application level has no owner,
                // so the main window, opened after it, comes up on top and hides it.
                val crashReportingConsent by appContainer.crashReporting.consent.collectAsState()
                // Not in the scripted modes (replays, benchmarks), where nobody is there to answer
                // and a modal dialog would cover the window being watched.
                var crashNoticeClosed by remember { mutableStateOf(stdin || inputFiles.isNotEmpty() || exitOnDisconnect) }

                // When running as an AppImage, offer to install its menu entry and icon: GNOME
                // resolves an app's icon only through installed .desktop entries (it ignores the
                // icon a window sets on itself), so without this the dock shows a generic icon.
                // Offered once; a stale entry (the image moved or was updated) is already broken,
                // so it is refreshed without asking again.
                val appImageIntegration = remember { AppImageIntegration() }
                var showIntegrationDialog by remember { mutableStateOf(false) }
                LaunchedEffect(Unit) {
                    withContext(Dispatchers.IO) {
                        when (appImageIntegration.status()) {
                            AppImageIntegrationStatus.NotIntegrated -> {
                                if (!clientSettings.getIgnoreAppImageIntegration()) {
                                    showIntegrationDialog = true
                                }
                            }

                            is AppImageIntegrationStatus.Stale -> {
                                val result = appImageIntegration.integrate()
                                if (result is AppImageIntegrationResult.Failed) {
                                    logger.e(result.cause) { "AppImage integration refresh failed: ${result.reason}" }
                                }
                            }

                            else -> {}
                        }
                    }
                }
                if (showIntegrationDialog) {
                    AppImageIntegrationDialog(
                        integration = appImageIntegration,
                        clientSettings = clientSettings,
                        logger = logger,
                        onDismiss = { showIntegrationDialog = false },
                    )
                }

                LaunchedEffect(Unit) {
                    for (pending in admission.requests) {
                        val request = pending.request
                        val state = sgeLaunchSettings.forwardedGameState(request)
                        if (!admission.accept(pending) { openForwardedTab(request, state, windowGroups) { addGroup(it) } }) continue
                        actions.trackLogin(
                            state,
                            launch(Dispatchers.IO) {
                                try {
                                    launchGame(appContainer, request, state, state.sgeSettings ?: standardSgeDefaults, logger)
                                        ?.let { logger.e { "Forwarded window failed: ${it.message}" } }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    logger.e(e) { "Failed to open the forwarded window" }
                                }
                            }.also { job -> job.invokeOnCompletion { state.loginInProgress = false } },
                        )
                    }
                }
                windowGroups.forEach { group ->
                    key(group.id) {
                        val activeTab = group.activeTab
                        val bounds = group.bounds
                        val launchBounds = group.launchBounds
                        val windowState =
                            remember {
                                val x = launchBounds?.positionX
                                val y = launchBounds?.positionY
                                WindowState(
                                    width = (launchBounds?.width ?: initialWidth).dp,
                                    height = (launchBounds?.height ?: initialHeight).dp,
                                    position = if (x != null && y != null) WindowPosition(x.dp, y.dp) else WindowPosition.PlatformDefault,
                                )
                            }
                        remember(windowState) { bounds.bind { windowState.currentBounds() } }
                        val subtitle by rememberTabSubtitle(activeTab)
                        val title = "Warlock - $subtitle"
                        val connectedScreen = activeTab.screen as? GameScreen.ConnectedGameState
                        val characterId = rememberCharacterId(activeTab, connectedScreen?.viewModel?.character ?: flowOf(null))
                        // Close a tab when its connection drops, including a background tab's.
                        group.tabs.forEach { tab ->
                            key(tab) {
                                val vm = (tab.screen as? GameScreen.ConnectedGameState)?.viewModel
                                val disconnected by (vm?.disconnected ?: flowOf(false)).collectAsState(false)
                                LaunchedEffect(disconnected) {
                                    if (disconnected && tab.exitOnDisconnect) {
                                        println("App ran for ${started.elapsedNow()}")
                                        actions.closeTab(tab)
                                    }
                                }
                            }
                        }
                        TrackTabDestinations(group)
                        DecoratedWindow(
                            title = title,
                            state = windowState,
                            icon = appIcon,
                            onCloseRequest = { actions.closeGroup(group) },
                            minimumSize = DpSize(640.dp, 240.dp),
                            onPreviewKeyEvent = group.activeDockHost::cancelDragOnEscape,
                        ) {
                            Column(Modifier.fillMaxSize()) {
                                CompositionLocalProvider(
                                    LocalSkin provides skin,
                                    // A copy that cannot open the system clipboard must not crash us.
                                    LocalClipboard provides rememberSafeClipboard(),
                                ) {
                                    TabbedContent(
                                        activeTab,
                                        group::viewModelStoreOwner,
                                        group::dockHost,
                                        group::tabMount,
                                        group::tabUnmount,
                                        performanceMonitor,
                                        perfEnabled && windowGroups.firstOrNull { !it.closing } === group,
                                    ) { tab ->
                                        if (crashReportingConsent == null && !crashNoticeClosed &&
                                            tab === allGames.firstOrNull()
                                        ) {
                                            DesktopCrashReportingNotice(
                                                crashReporting = appContainer.crashReporting,
                                                onDismiss = { crashNoticeClosed = true },
                                            )
                                        }
                                        WarlockApp(
                                            title = title,
                                            warlockVersion = version ?: "Development",
                                            appContainer = appContainer,
                                            gameState = tab,
                                            games = allGames,
                                            openNewWindow = { addGroup(newTabGameState()) },
                                            openNewTab = { group.addTab(newTabGameState()) },
                                            goToDashboard = { actions.goToDashboard(tab) },
                                            disconnect = { actions.disconnect(tab) },
                                            tabStrip = {
                                                if (group.tabs.size > 1) {
                                                    GameWindowTabStrip(
                                                        group.tabs,
                                                        tab,
                                                        group::selectTab,
                                                        actions::closeTab,
                                                        { group.addTab(newTabGameState()) },
                                                        JewelTheme.globalColors.panelBackground,
                                                        LocalContentColor.current,
                                                        JewelTheme.defaultTextStyle,
                                                    )
                                                }
                                            },
                                            showUpdateDialog = { showUpdateDialog = true },
                                            sgeSettings = tab.sgeSettings ?: standardSgeDefaults,
                                            viewModelStoreProvider = group.navigationProvider(tab),
                                            leaderItem =
                                                LeaderItem(
                                                    checked = group.isLeaderChecked(tab),
                                                    onToggle = { group.toggleLeader(tab) },
                                                ),
                                            performanceMonitor = performanceMonitor,
                                            performanceLogPath = perfLogFile.absolutePath,
                                            windowCount = windowGroups.size,
                                        )
                                    }
                                }
                                LaunchedEffect(windowState, activeTab, characterId) {
                                    placeTabWindow(
                                        bounds = bounds,
                                        windowState = windowState,
                                        tab = activeTab,
                                        characterId = characterId,
                                        load = appContainer.characterSettingsRepository::getMainWindowBounds,
                                        isActive = { !group.closing && !activeTab.closing && group.activeTab === activeTab },
                                        platform = {
                                            nucleusWindow.boundsOnScreen()?.let { WindowPosition(it.x.dp, it.y.dp) }
                                        },
                                    )
                                }
                                LaunchedEffect(windowState) {
                                    snapshotFlow { windowState.size }
                                        .debounce(2.seconds)
                                        .onEach { size ->
                                            val width = size.width.value.toInt()
                                            if (width >= 240) clientSettings.putWidth(width)
                                            val height = size.height.value.toInt()
                                            if (height >= 240) clientSettings.putHeight(height)
                                        }.launchIn(this)

                                    bounds
                                        .observe { windowState.currentBounds() }
                                        .onEach { bounds.sample(it) }
                                        .debounce(2.seconds)
                                        .onEach { bounds.flush(it) }
                                        .launchIn(this)
                                }
                            }
                        }
                        // The windows torn off this window's dock, alongside it: a close unmounts them at once, before it suspends.
                        GroupDetachedWindows(group, activeTab, connectedScreen?.viewModel) { viewModel, dockHost ->
                            DetachedGameWindows(
                                dockHost = dockHost,
                                viewModel = viewModel,
                                skin = skin,
                            )
                        }
                    }
                }
            }
        }
    }

    /** Fail fast if more than one mutually-exclusive login method was supplied on the command line. */
    private fun validateLoginOptions() {
        val loginOptions = mutableSetOf<String>()
        if (key != null) {
            loginOptions.add("key")
        }
        if (stdin) {
            loginOptions.add("stdin")
        }
        if (inputFiles.isNotEmpty()) {
            loginOptions.add("inputFiles")
        }
        if (autoConnectName != null) {
            loginOptions.add("connection")
        }
        if (salFile != null) {
            loginOptions.add("sal")
        }
        if (loginOptions.size > 1) {
            println("More than one login method was specified. Please only use one of the following methods: $loginOptions")
            exitProcess(-1)
        }
        // Fail before delegation: forwarded as-is, partial credentials look like "no login target".
        if (listOf(host, port, key).count { it != null } in 1..2) {
            println("If one of \"host\", \"port\", or \"key\" is specified, the other must be as well.")
            exitProcess(-1)
        }
    }

    /**
     * Show the user why Warlock will not start, then stop.
     *
     * A window rather than only a line on stderr, because someone who launched Warlock from a
     * desktop icon or a `.sal` file association never sees stderr, and this is the one failure where
     * there is nothing else to show them -- DESKTOP-3Y was exactly that, an app that vanished on
     * launch and reported the reason only to a service the user cannot read.
     */
    private fun reportUnreadableSettingsAndExit(
        problem: SettingsProblem,
        logger: Logger,
    ): Nothing {
        logger.e { problem.message }
        System.err.println(problem.message)
        nucleusApplication(enableSingleInstance = false, exitProcessOnExit = false) {
            WarlockDesktopTheme(isDark = isSystemInDarkTheme()) {
                // A top-level window rather than the WarlockAlertDialog used everywhere else: that
                // one is a dialog, owned by an application window, and here there is no such window.
                DecoratedWindow(
                    onCloseRequest = ::exitApplication,
                    title = "Warlock cannot start",
                    state = rememberWindowState(size = DpSize(520.dp, 280.dp)),
                    resizable = false,
                    icon = painterResource(Res.drawable.app_icon),
                ) {
                    WarlockTitleBar { Text("Warlock cannot start") }
                    Column(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .background(JewelTheme.globalColors.panelBackground)
                                .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Text(
                            text = problem.message,
                            modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                        )
                        WarlockButton(
                            onClick = ::exitApplication,
                            text = "Quit",
                            modifier = Modifier.align(Alignment.End),
                        )
                    }
                }
            }
        }
        throw StartupExit(1)
    }

    private class StartupExit(
        val status: Int,
    ) : RuntimeException()

    private val appDirs =
        AppDirs {
            appName = "warlock"
            appAuthor = "WarlockFE"
        }

    /**
     * Before anything else that could fail, so a crash during startup still gets reported -- but only
     * if the user has already said they want that. On a first launch nothing is sent until they have
     * answered the notice the app shows.
     */
    private fun startCrashReporting(): CrashReporting =
        CrashReporting(
            configDir = appDirs.getUserConfigDir(),
            dataDir = appDirs.getUserDataDir(),
            fileSystem = SystemFileSystem,
            reporter =
                SentryCrashReporter(
                    platform = "desktop",
                    version = version ?: "unknown",
                    isRelease = !isDev,
                ),
        ).also { it.startIfConsented() }

    private fun configureLogging(): Logger {
        // This governs third-party logging too: libraries that log through slf4j (ktor, and
        // dbus-java behind the file dialogs on Linux) are routed into Kermit by KermitSlf4jProvider.
        if (debug || isDev) {
            Logger.setMinSeverity(Severity.Debug)
        } else {
            Logger.setMinSeverity(Severity.Info)
        }
        return Logger.withTag("Main")
    }

    private fun parseCredentials(logger: Logger): SimuGameCredentials? =
        if (salFile != null) {
            val file = File(salFile!!)
            if (!file.exists()) {
                println("SAL file does not exist: $salFile")
                throw StartupExit(-1)
            }
            try {
                parseSalCredentials(file.readText()).also {
                    logger.d { "Connecting to ${it.host}:${it.port} from .sal file" }
                }
            } catch (e: Exception) {
                println("Failed to parse .sal file: ${e.message}")
                throw StartupExit(-1)
            }
        } else if (port != null && host != null && key != null) {
            logger.d { "Connecting to $host:$port with $key" }
            SimuGameCredentials(host = host!!, port = port!!, key = key!!)
        } else {
            null
        }

    private fun launchRequest(): LaunchRequest =
        LaunchRequest(
            autoConnectName = autoConnectName,
            width = width,
            height = height,
            positionX = positionX,
            positionY = positionY,
            host = host,
            port = port,
            key = key,
            salFile = salFile?.let { File(it).absolutePath },
            sgeHost = sgeHost,
            sgePort = sgePort,
            sgeSecure = sgeSecure,
            exitOnDisconnect = exitOnDisconnect,
            tabbed = tabbed,
        )

    private fun buildAppContainer(
        logger: Logger,
        crashReporting: CrashReporting,
    ): AppContainer {
        val configDir = appDirs.getUserConfigDir()
        File(configDir).mkdirs()
        val databaseDirectory = kotlinx.io.files.Path(configDir)
        migrateLegacyWindowsPrefsDb(configDir, logger)

        val warlockDirs =
            WarlockDirs(
                homeDir = System.getProperty("user.home"),
                configDir = appDirs.getUserConfigDir(),
                dataDir = appDirs.getUserDataDir(),
                logDir = appDirs.getUserLogDir(),
            )

        println("Loading preferences from $configDir")
        val database =
            runBlocking {
                openPrefsDatabase(
                    directory = databaseDirectory,
                    fileSystem = SystemFileSystem,
                    builderFactory = ::getPrefsDatabaseBuilder,
                )
            }

        return AppContainer(
            database = database,
            warlockDirs = warlockDirs,
            fileSystem = SystemFileSystem,
            soundPlayer = DesktopSoundPlayer(warlockDirs),
            warlockProxyFactory = { JavaProxy(it) },
            crashReporting = crashReporting,
        )
    }

    /**
     * Build the [GameState]s to open on startup, performing any blocking initial connection up front.
     *
     * Each `--input` file gets its own window/[GameState]; every other launch mode produces a single window.
     */
    private fun createInitialGameStates(
        appContainer: AppContainer,
        credentials: SimuGameCredentials?,
        sgeSettings: SgeSettings,
        logger: Logger,
    ): List<GameState> =
        when {
            inputFiles.isNotEmpty() -> {
                inputFiles.map { path ->
                    val file = File(path)
                    if (!file.exists()) {
                        logger.e { "Input file does not exist: $path" }
                        throw StartupExit(1)
                    }
                    connectSocketGameState(appContainer, key = "", logger) {
                        WarlockStreamSocket(file.inputStream())
                    }
                }
            }

            stdin -> {
                listOf(
                    connectSocketGameState(appContainer, key = "", logger) {
                        WarlockStreamSocket(System.`in`)
                    },
                )
            }

            credentials != null -> {
                listOf(
                    GameState().apply {
                        autoConnectAttempted = true
                        val request = LaunchRequest(host = credentials.host, port = credentials.port, key = credentials.key)
                        runBlocking { launchGame(appContainer, request, this@apply, sgeSettings, logger)?.let { logger.e { it.message } } }
                    },
                )
            }

            autoConnectName != null -> {
                listOf(createAutoConnectGameState(appContainer, sgeSettings, logger))
            }

            else -> {
                listOf(GameState())
            }
        }

    /** Build a [GameState] connected to a freshly created socket, blocking until the connection is established. */
    private fun connectSocketGameState(
        appContainer: AppContainer,
        key: String,
        logger: Logger,
        createSocket: suspend () -> WarlockSocket,
    ): GameState =
        GameState().apply {
            // Already connecting on startup; don't also auto-connect the last connection.
            autoConnectAttempted = true
            val windowRegistry = appContainer.windowRegistryFactory.create()
            // TODO: move this somewhere we can control it
            runBlocking {
                try {
                    val socket = createSocket()
                    val client =
                        appContainer.warlockClientFactory.createClient(
                            windowRegistry = windowRegistry,
                            socket = socket,
                        )
                    appContainer.gameViewModelFactory.connect(client, key, windowRegistry, gameState = this@apply)
                } catch (e: IOException) {
                    logger.e(e) { "Failed to connect to Warlock" }
                }
            }
        }

    private class LaunchFailure(
        val message: String,
        val fatal: Boolean,
    )

    private suspend fun launchGame(
        appContainer: AppContainer,
        request: LaunchRequest,
        gameState: GameState,
        sgeSettings: SgeSettings,
        logger: Logger,
    ): LaunchFailure? {
        val credentials =
            request.salFile?.let { path ->
                runCatching { parseSalCredentials(File(path).readText()) }
                    .onFailure { logger.e(it) { "Failed to read $path: ${it.message}" } }
                    .getOrNull()
            } ?: request.host?.let { host ->
                request.port?.let { port -> request.key?.let { key -> SimuGameCredentials(host, port, key) } }
            }
        if (credentials != null) {
            return connectGame(appContainer, credentials, ConnectionProxySettings(false, null, null, null), gameState, logger)
        }
        val name = request.autoConnectName ?: return null
        val connection =
            appContainer.connectionRepository.getByName(name) ?: return LaunchFailure("Invalid connection name: $name", fatal = true)
        if (connection.protocol == ConnectionProtocol.TELNET) {
            return (appContainer.connectToTelnetUseCase(connection, gameState) as? TelnetConnectResult.Failure)
                ?.let { LaunchFailure(it.message, fatal = true) }
        }
        val sge = request.sgeSettings(sgeSettings)
        val sgeClient = appContainer.sgeClientFactory.create()
        val result =
            try {
                sgeClient.autoConnect(sge, connection)
            } finally {
                sgeClient.close()
            }
        return if (result is AutoConnectResult.Failure) {
            LaunchFailure(result.reason, fatal = true)
        } else {
            connectGame(appContainer, (result as AutoConnectResult.Success).credentials, connection.proxySettings, gameState, logger)
        }
    }

    private suspend fun connectGame(
        appContainer: AppContainer,
        credentials: SimuGameCredentials,
        proxySettings: ConnectionProxySettings,
        gameState: GameState,
        logger: Logger,
    ): LaunchFailure? =
        try {
            appContainer.connectToGameUseCase(credentials, proxySettings, gameState)
            (gameState.screen as? GameScreen.ErrorState)?.let { LaunchFailure(it.message, fatal = false) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.e(e) { "Failed to connect to Warlock" }
            LaunchFailure("Error connecting to server: ${e.message}", fatal = true)
        }

    /** Build a [GameState] auto-connected to the named CLI connection via SGE. */
    private fun createAutoConnectGameState(
        appContainer: AppContainer,
        sgeSettings: SgeSettings,
        logger: Logger,
    ): GameState =
        GameState().apply {
            autoConnectAttempted = true
            runBlocking {
                val request = LaunchRequest(autoConnectName = autoConnectName)
                launchGame(appContainer, request, this@apply, sgeSettings, logger)?.let { failure ->
                    if (failure.fatal) {
                        println(failure.message)
                        throw StartupExit(-1)
                    }
                    logger.e { failure.message }
                }
            }
        }

    private fun buildUpdater(clientSettings: ClientSettingRepository): ChannelUpdater {
        val resolvedVersion = version ?: "0.0.0"
        val channelSetting = runBlocking { clientSettings.getReleaseChannel() }
        return ChannelUpdater(
            channelSetting.channelsToCheck(resolvedVersion).map { channelName ->
                NucleusUpdater {
                    provider = GitHubProvider(owner = "sproctor", repo = "warlock3")
                    channel = channelName
                    currentVersion = resolvedVersion
                }
            },
        )
    }
}

/** CLI SGE flags apply to the primary's windows only; forwarded launches get fresh-process defaults. */
internal class SgeLaunchSettings(
    val standard: SgeSettings,
    host: String?,
    port: Int?,
    secure: Boolean?,
) {
    val primary = SgeSettings(host ?: standard.host, port ?: standard.port, standard.certificate, secure ?: standard.secure)

    fun forwardedGameState(request: LaunchRequest) =
        GameState().apply {
            initialBounds = WindowBounds(request.width, request.height, request.positionX, request.positionY)
            exitOnDisconnect = request.exitOnDisconnect
            sgeSettings = request.sgeSettings(standard)
            // Before composition: no auto-connect or manual login may race this.
            autoConnectAttempted = request.hasLoginTarget
            loginInProgress = request.hasLoginTarget
        }
}

/**
 * The window's geometry as the bounds store keeps it, sampled from what it actually shows. Null until the platform places the window: a
 * fabricated (0, 0) must not reach a saved record.
 */
internal fun WindowState.currentBounds(): MainWindowBounds? {
    val size = this.size
    val position = this.position as? WindowPosition.Absolute ?: return null
    return MainWindowBounds(
        position.x.value.toInt(),
        position.y.value.toInt(),
        size.width.value.toInt(),
        size.height.value.toInt(),
    )
}

/**
 * What the outgoing tab was showing, captured when another tab takes the window. Unlike [currentBounds], the size is sampled even before
 * the platform places the window: a tab whose lone launch axis is still pending must return to its own size, not the one the next tab
 * shows. Position axes stay null in that case rather than becoming a fabricated zero.
 */
internal fun WindowState.shownBounds(): WindowBounds {
    val size = this.size
    val position = this.position as? WindowPosition.Absolute
    return WindowBounds(
        width = size.width.value.toInt(),
        height = size.height.value.toInt(),
        positionX = position?.x?.value?.toInt(),
        positionY = position?.y?.value?.toInt(),
    )
}

/** The tab's character, collected per tab so a switch cannot restore the window for the outgoing id. */
@Composable
internal fun rememberCharacterId(
    tab: GameState,
    character: Flow<GameCharacter?>,
): String? {
    var characterId by remember(tab) { mutableStateOf<String?>(null) }
    LaunchedEffect(tab, character) {
        characterId = null
        character.collect { characterId = it?.id }
    }
    return characterId
}

internal fun restoredWindowSize(
    launch: WindowBounds?,
    saved: MainWindowBounds?,
    current: DpSize,
    pinned: WindowBounds? = null,
    live: WindowBounds? = null,
): DpSize {
    // Per axis: launch override, then a live axis already on screen, then the character's record, then the outgoing tab's.
    val width =
        launch?.width?.dp
            ?: pinned?.width?.let { live?.width?.dp ?: current.width }
            ?: saved?.width?.takeIf { it >= 240 }?.dp
            ?: live?.width?.takeIf { it >= 240 }?.dp
            ?: current.width
    val height =
        launch?.height?.dp
            ?: pinned?.height?.let { live?.height?.dp ?: current.height }
            ?: saved?.height?.takeIf { it >= 240 }?.dp
            ?: live?.height?.takeIf { it >= 240 }?.dp
            ?: current.height
    return DpSize(width = width, height = height)
}

internal fun restoredWindowPosition(
    launch: WindowBounds?,
    saved: MainWindowBounds?,
    pinned: WindowBounds? = null,
    current: WindowPosition? = null,
    live: WindowBounds? = null,
): WindowPosition? {
    val onScreen = current as? WindowPosition.Absolute
    // As with the size: launched axis, then the character's record, then the outgoing tab's value.
    val x =
        launch?.positionX
            ?: pinned?.positionX?.let { live?.positionX ?: onScreen?.x?.value?.toInt() ?: it }
            ?: saved?.x
            ?: live?.positionX
            ?: return null
    val y =
        launch?.positionY
            ?: pinned?.positionY?.let { live?.positionY ?: onScreen?.y?.value?.toInt() ?: it }
            ?: saved?.y
            ?: live?.positionY
            ?: return null
    return WindowPosition(x.dp, y.dp)
}

/**
 * Places [tab] in [windowState] from its saved record, its unapplied launch overrides, then the platform's own axis for a lone CLI
 * position. Overrides are consumed only by the write that applies them, so an identification restarting this keeps the live size and the
 * requested axis.
 */
internal suspend fun placeTabWindow(
    bounds: TabWindowBounds,
    windowState: WindowState,
    tab: GameState,
    characterId: String?,
    load: suspend (String) -> MainWindowBounds?,
    isActive: () -> Boolean,
    platform: suspend () -> WindowPosition?,
) {
    val restored = bounds.restore(tab, characterId, { windowState.shownBounds() }, load)
    val launch = restored.launchBounds
    val pinned = restored.pinnedBounds
    // A lone CLI axis waits for the platform's other one; that wait can outlive this effect.
    val pendingAxis = launch?.takeIf { (it.positionX == null) != (it.positionY == null) }
    val applied =
        bounds.commit(tab, restored, isActive, characterId, pendingAxis) {
            windowState.size =
                restoredWindowSize(launch, restored.bounds, windowState.size, pinned, restored.liveBounds)
            restoredWindowPosition(launch, restored.bounds, pinned, windowState.position, restored.liveBounds)?.let {
                windowState.position = it
            }
            // Publish only once the position is complete; a waiting axis would persist a fabricated zero.
            if (pendingAxis == null) bounds.resume(tab, characterId, restored)
        }
    if (!applied) return // a later switch already claimed the window
    val completed = platformAxisPosition(pendingAxis, { windowState.position }, platform) ?: return
    bounds.commit(tab, restored, isActive, characterId) {
        windowState.position = completed
        // This commit supplies the missing axis, so it also clears the pending one.
        bounds.resume(tab, characterId, restored)
    }
}

/** A launch position whose omitted axis comes from [native], the platform's own placement; never
 *  Dp.Unspecified, which the Tao runtime passes to setOuterPosition as NaN. */
internal fun WindowBounds.withPlatformAxis(native: WindowPosition): WindowPosition? {
    val base = native as? WindowPosition.Absolute ?: return null
    return WindowPosition(positionX?.dp ?: base.x, positionY?.dp ?: base.y)
}

/**
 * The launch position with its omitted axis filled from the platform's placement. A lone CLI axis waits up to two seconds for the window to
 * be placed; null means there is no axis to complete. The wait can outrun the caller's ownership of the window, so the caller commits the
 * result through [TabWindowBounds.commit].
 */
internal suspend fun platformAxisPosition(
    launch: WindowBounds?,
    current: () -> WindowPosition?,
    platform: suspend () -> WindowPosition?,
): WindowPosition? {
    if ((launch?.positionX == null) == (launch?.positionY == null)) return null
    var native: WindowPosition? = null
    withTimeoutOrNull(2.seconds) {
        while (native == null) {
            native = current() as? WindowPosition.Absolute ?: platform()
            if (native == null) delay(50)
        }
    }
    return launch?.withPlatformAxis(native ?: return null)
}

fun main(args: Array<String>) =
    WarlockCommand()
        .versionOption(version ?: "Development")
        // Nucleus packs the Linux AppImage via electron-builder, whose AppRun injects --no-sandbox
        // when the kernel blocks unprivileged user namespaces (Ubuntu 24.04+ default), assuming an
        // Electron binary. We're a JVM app with no sandbox to disable, so drop the flag rather than
        // abort startup on an unknown option.
        .main(args.filterNot { it == "--no-sandbox" })

@Composable
private fun AppImageIntegrationDialog(
    integration: AppImageIntegration,
    clientSettings: ClientSettingRepository,
    logger: Logger,
    onDismiss: () -> Unit,
) {
    var error: String? by remember { mutableStateOf(null) }
    val scope = rememberCoroutineScope()

    WarlockDialog(
        onCloseRequest = onDismiss,
        title = "Add Warlock to your applications?",
        width = 440.dp,
        height = 280.dp,
    ) {
        Column(Modifier.fillMaxSize()) {
            Text(
                "Warlock is running from an AppImage, which the desktop cannot show in menus " +
                    "or the dock with the right icon until a launcher entry is installed.",
            )
            Spacer(Modifier.padding(top = 8.dp))
            Text(
                "Add a menu entry and icon for this AppImage? If the file moves or is " +
                    "updated later, the entry is repaired automatically.",
            )
            error?.let {
                Spacer(Modifier.padding(top = 8.dp))
                Text("Adding the entry failed: $it")
            }
            Spacer(Modifier.weight(1f))
            Row(Modifier.fillMaxWidth()) {
                Spacer(Modifier.weight(1f))
                WarlockOutlinedButton(
                    onClick = {
                        scope.launch {
                            clientSettings.putIgnoreAppImageIntegration(true)
                            onDismiss()
                        }
                    },
                    text = "Don't ask again",
                )
                Spacer(Modifier.padding(horizontal = 4.dp))
                WarlockOutlinedButton(
                    onClick = onDismiss,
                    text = "Not now",
                )
                Spacer(Modifier.padding(horizontal = 4.dp))
                WarlockButton(
                    onClick = {
                        scope.launch {
                            val result = withContext(Dispatchers.IO) { integration.integrate() }
                            when (result) {
                                is AppImageIntegrationResult.Integrated -> {
                                    onDismiss()
                                }

                                is AppImageIntegrationResult.Failed -> {
                                    logger.e(result.cause) { "AppImage integration failed: ${result.reason}" }
                                    error = result.reason
                                }
                            }
                        }
                    },
                    text = "Add",
                )
            }
        }
    }
}

@Composable
private fun UpdateDialog(
    updater: ChannelUpdater,
    updateSupported: Boolean,
    availableUpdate: UpdateInfo?,
    clientSettings: ClientSettingRepository,
    logger: Logger,
    onDismiss: () -> Unit,
) {
    var downloadProgress: Double? by remember { mutableStateOf(null) }
    var downloadedFile: File? by remember { mutableStateOf(null) }
    val scope = rememberCoroutineScope()

    WarlockDialog(
        onCloseRequest = onDismiss,
        title = "Warlock update available",
        width = 400.dp,
        height = 340.dp,
    ) {
        Column(Modifier.fillMaxSize()) {
            Text("Current version: ${updater.currentVersion}")
            if (updateSupported) {
                Text("Update version: ${availableUpdate?.version ?: "No update available"}")
            } else {
                Text("Automated updates are not supported for your installation")
            }
            downloadProgress?.let { percent ->
                Spacer(Modifier.padding(top = 8.dp))
                Text("Downloading: ${percent.toInt()}%")
                HorizontalProgressBar(
                    progress = (percent / 100.0).toFloat(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(Modifier.weight(1f))
            Row(Modifier.fillMaxWidth()) {
                Spacer(Modifier.weight(1f))
                val ignoreUpdates by clientSettings
                    .observeIgnoreUpdates()
                    .collectAsState(false)
                if (!ignoreUpdates) {
                    WarlockOutlinedButton(
                        onClick = {
                            scope.launch {
                                clientSettings.putIgnoreUpdates(true)
                                onDismiss()
                            }
                        },
                        text = "Ignore updates",
                    )
                } else {
                    WarlockOutlinedButton(
                        onClick = {
                            scope.launch {
                                clientSettings.putIgnoreUpdates(false)
                            }
                        },
                        text = "Stop ignoring updates",
                    )
                }
                Spacer(Modifier.padding(horizontal = 4.dp))
                WarlockOutlinedButton(
                    onClick = onDismiss,
                    text = "Close",
                )
                Spacer(Modifier.padding(horizontal = 4.dp))
                WarlockButton(
                    onClick = {
                        val info = availableUpdate ?: return@WarlockButton
                        val file = downloadedFile
                        if (file != null) {
                            updater.installAndRestart(file)
                            return@WarlockButton
                        }
                        scope.launch {
                            clientSettings.putIgnoreUpdates(false)
                            try {
                                updater.downloadUpdate(info).collect { progress ->
                                    downloadProgress = progress.percent
                                    progress.file?.let { downloadedFile = it }
                                }
                                downloadedFile?.let { updater.installAndRestart(it) }
                            } catch (e: Exception) {
                                ensureActive()
                                logger.e(e) { "Update download failed" }
                                downloadProgress = null
                            }
                        }
                    },
                    enabled = availableUpdate != null && updateSupported && downloadProgress == null,
                    text = if (downloadedFile != null) "Install & restart" else "Update",
                )
            }
        }
    }
}

/** The tab's title, reset to "loading" whenever composition moves to a different tab. */
@Composable
internal fun rememberTabSubtitle(
    tab: GameState,
    titles: (GameState) -> Flow<String> = { it.getTitle() },
): State<String> = key(tab) { titles(tab).collectAsState("loading") }

/** Rows are keyed by tab so removing one cannot shift another's state or close button; styling is passed in so a test can render it. */
@Composable
internal fun GameWindowTabStrip(
    tabs: List<GameState>,
    activeTab: GameState,
    onSelect: (GameState) -> Unit,
    onClose: (GameState) -> Unit,
    onAddTab: () -> Unit,
    background: Color,
    contentColor: Color,
    textStyle: TextStyle,
    titles: (GameState) -> Flow<String> = { it.getTitle() },
) {
    val textColor = ColorProducer { contentColor }
    Row(
        Modifier
            .fillMaxWidth()
            .background(background)
            .horizontalScroll(rememberScrollState())
            .padding(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        tabs.forEach { tab ->
            key(tab) {
                val title by rememberTabSubtitle(tab, titles)
                Row(
                    Modifier
                        .background(contentColor.copy(alpha = if (tab === activeTab) 0.12f else 0f))
                        .clickable { onSelect(tab) }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(title, Modifier, style = textStyle, color = textColor, maxLines = 1)
                    BasicText("×", Modifier.padding(start = 6.dp).clickable { onClose(tab) }, style = textStyle, color = textColor)
                }
            }
        }
        BasicText("+", Modifier.padding(4.dp).clickable(onClick = onAddTab), style = textStyle, color = textColor)
    }
}

internal fun GameState.getTitle(): Flow<String> =
    when (val screen = this.screen) {
        GameScreen.Dashboard -> {
            flow { emit("Dashboard") }
        }

        is GameScreen.ConnectedGameState -> {
            combine(
                screen.viewModel.windowTitle,
                screen.viewModel.character,
            ) { windowTitle, character ->
                windowTitle ?: character?.name ?: "Loading..."
            }
        }

        is GameScreen.NewGameState -> {
            flow { emit("New game") }
        }

        is GameScreen.ErrorState -> {
            flow { emit("Error") }
        }
    }

private fun getPrefsDatabaseBuilder(filename: String): RoomDatabase.Builder<PrefsDatabase> =
    Room.databaseBuilder<PrefsDatabase>(
        name = filename,
    )

private fun migrateLegacyWindowsPrefsDb(
    configDir: String,
    logger: Logger,
) {
    if (!System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) {
        return
    }
    val configDirFile = File(configDir)
    val configDbFile = File(configDirFile, "prefs.db")
    if (configDbFile.exists()) {
        return
    }
    val snapshotPattern = Regex("""^warlock-v(\d+)\.db$""")
    val hasVersionedSnapshot =
        configDirFile.listFiles()?.any { it.isFile && snapshotPattern.matches(it.name) } ?: false
    if (hasVersionedSnapshot) {
        return
    }
    val localAppData =
        System.getenv("LOCALAPPDATA")
            ?: File(System.getProperty("user.home"), "AppData/Local").absolutePath
    // Conveyor shipped Warlock as an MSIX package, so the app ran sandboxed and its writes to
    // %LOCALAPPDATA%\WarlockFE\warlock were virtualized into the package's per-user LocalCache mirror at
    // %LOCALAPPDATA%\Packages\<PackageFamilyName>\LocalCache\Local\WarlockFE\warlock. The publisher-hash
    // suffix of the family name depends on the signing identity, so match any Warlock_* package directory;
    // if several exist (e.g. re-signed under a new identity), migrate the most recently written database.
    val legacyDb =
        File(localAppData, "Packages")
            .listFiles { file -> file.isDirectory && file.name.startsWith("Warlock_", ignoreCase = true) }
            ?.map { File(it, "LocalCache/Local/WarlockFE/warlock/prefs.db") }
            ?.filter { it.exists() }
            ?.maxByOrNull { it.lastModified() }
            ?: return
    val legacyDir = legacyDb.parentFile
    logger.i { "Migrating legacy prefs database from ${legacyDb.absolutePath} to ${configDbFile.absolutePath}" }
    try {
        legacyDb.copyTo(configDbFile, overwrite = false)
        listOf("prefs.db-wal", "prefs.db-shm").forEach { name ->
            val source = File(legacyDir, name)
            if (source.exists()) {
                source.copyTo(File(configDirFile, name), overwrite = false)
            }
        }
    } catch (e: Exception) {
        logger.e(e) { "Failed to migrate legacy prefs database" }
    }
}
