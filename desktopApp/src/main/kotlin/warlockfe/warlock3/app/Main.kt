@file:Suppress("ktlint:standard:function-signature")

package warlockfe.warlock3.app

import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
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
import dev.nucleusframework.application.LocalNucleusWindow
import dev.nucleusframework.application.nucleusApplication
import dev.nucleusframework.core.runtime.NucleusApp
import dev.nucleusframework.window.tao.TaoRenderBackend
import dev.nucleusframework.window.tao.rememberTaoGpuRenderContext
import io.github.vinceglb.filekit.FileKit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.SystemFileSystem
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.foundation.theme.LocalContentColor
import warlockfe.warlock3.app.updater.UpdatePrompt
import warlockfe.warlock3.app.updater.buildUpdater
import warlockfe.warlock3.compose.AppContainer
import warlockfe.warlock3.compose.crash.CrashReporting
import warlockfe.warlock3.compose.desktop.theme.WarlockDesktopTheme
import warlockfe.warlock3.compose.desktop.ui.game.DetachedGameWindows
import warlockfe.warlock3.compose.desktop.ui.settings.DesktopCrashReportingNotice
import warlockfe.warlock3.compose.generated.resources.Res
import warlockfe.warlock3.compose.generated.resources.app_icon
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.model.StartupConnection
import warlockfe.warlock3.compose.model.WindowBounds
import warlockfe.warlock3.compose.observeSkin
import warlockfe.warlock3.compose.shim.WarlockAlertDialog
import warlockfe.warlock3.compose.shim.WarlockButton
import warlockfe.warlock3.compose.ui.window.InteractionProfiling
import warlockfe.warlock3.compose.ui.window.StreamDiagnostics
import warlockfe.warlock3.compose.ui.window.StreamWindowData
import warlockfe.warlock3.compose.util.LocalSkin
import warlockfe.warlock3.compose.util.SentryCrashReporter
import warlockfe.warlock3.compose.util.configureWarlockImageLoader
import warlockfe.warlock3.compose.util.rememberSafeClipboard
import warlockfe.warlock3.core.prefs.SettingsUnreadableException
import warlockfe.warlock3.core.prefs.ThemeSetting
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.core.sge.SimuGameCredentials
import warlockfe.warlock3.core.sge.parseSalCredentials
import warlockfe.warlock3.core.util.SharedDispatchers
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.roundToInt
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

// Nucleus bakes the version into the app's generated properties, including for `./gradlew run`,
// where it is "0.0.0-dev". An absent one is treated the same way, so the window, --version, crash
// reports and the updater all name the same version.
private val appVersion = NucleusApp.version?.takeIf { it.isNotBlank() } ?: "0.0.0-dev"

// Any 0.0.0.x version is a dev build with no real release behind it.
private val isDev = appVersion.startsWith("0.0.0")

internal fun displayDpiFromScale(
    scaleFactor: Float?,
    osName: String?,
): Int {
    val baseDpi = if (normalizeOsName(osName) == "macos") 72 else 96
    return scaleFactor?.let { (it * baseDpi).roundToInt().takeIf { dpi -> dpi > 0 } } ?: baseDpi
}

internal fun desktopRendererName(backend: TaoRenderBackend?): String = backend?.name?.lowercase() ?: "unknown"

internal fun recordStartupSession(
    backend: TaoRenderBackend?,
    scaleFactor: Float?,
    activeRenderer: AtomicReference<String>,
    sessionStartRecorded: AtomicBoolean,
    client: PostHogTelemetryClient,
) {
    if (backend == null) return
    activeRenderer.set(desktopRendererName(backend))
    if (sessionStartRecorded.compareAndSet(false, true)) {
        val runtime = if (System.getProperty("org.graalvm.nativeimage.imagecode") != null) "native" else "jvm"
        client.recordSessionStart(runtime, displayDpiFromScale(scaleFactor, System.getProperty("os.name")))
    }
}

internal fun recordAppStartup(
    startedNanos: Long,
    dbOpenMs: Double,
    recorded: AtomicBoolean,
    client: PostHogTelemetryClient,
    nowNanos: () -> Long = System::nanoTime,
) {
    if (recorded.compareAndSet(false, true)) client.recordAppStartup((nowNanos() - startedNanos).coerceAtLeast(0L) / 1_000_000.0, dbOpenMs)
}

internal fun totalScrollbackLines(tabs: List<GameState>): Int? =
    runCatching {
        tabs.sumOf { tab ->
            val vm = (tab.screen as? GameScreen.ConnectedGameState)?.viewModel ?: return@sumOf 0
            (vm.windowUiStates.value + vm.mainWindowUiState.value).sumOf {
                (it.data as? StreamWindowData)?.stream?.retainedLineCount ?: 0
            }
        }
    }.getOrNull()

internal fun connectedTabCount(tabs: List<GameState>): Int =
    tabs.count { !((it.screen as? GameScreen.ConnectedGameState)?.viewModel?.connectionLost ?: true) }

@Composable
internal fun StartupSessionEffect(
    activeRenderer: AtomicReference<String>,
    sessionStartRecorded: AtomicBoolean,
    client: PostHogTelemetryClient,
    backendProvider: @Composable () -> TaoRenderBackend? = { rememberTaoGpuRenderContext()?.backend },
    scaleFactorProvider: @Composable () -> Float? = {
        LocalNucleusWindow.current.unsafe.taoWindow
            ?.scaleFactor
    },
    onSample: () -> Unit = {},
) {
    val sample = rememberUpdatedState(onSample)
    var sampled by remember { mutableStateOf(false) }
    // Stop reading the context once sampled so its GPU consumer lease is released immediately.
    if (!sampled) {
        val backend = backendProvider()
        val scaleFactor = scaleFactorProvider()
        LaunchedEffect(backend, scaleFactor) {
            if (backend == null) return@LaunchedEffect
            recordStartupSession(backend, scaleFactor, activeRenderer, sessionStartRecorded, client)
            sampled = true
            sample.value()
        }
    }
}

private class WarlockCommand(
    private val startupNanos: Long = System.nanoTime(),
) : CliktCommand() {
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
    val sgeHost: String by option("--sge-host", help = "Credentials/SGE host").default("eaccess.play.net")
    val sgePort: Int by option("--sge-port", help = "Credentials/SGE port").int().default(7910)
    val sgeSecure: Boolean by option("--sge-secure", help = "Credentials/SGE uses encryption").boolean().default(true)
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
    val profile: Boolean by option("--profile", help = "Enable live performance and stream-queue profiling").flag()

    /**
     * Starts the desktop app: crash reporting first, then the [AppContainer] with the user's
     * settings loaded (or the "Warlock cannot start" window and an exit, when they can't be read),
     * then a window for each game the command line or the last session asks for.
     */
    override fun run() {
        runWithDesktopCleanups(onUncaught = crashGuard::handle) { cleanups, cleanExit -> runApplication(cleanups, cleanExit) }
        exitProcess(0)
    }

    @OptIn(FlowPreview::class, ExperimentalFoundationApi::class)
    private fun runApplication(
        cleanups: MutableList<() -> Unit>,
        cleanExit: () -> Boolean,
    ) {
        val started = TimeSource.Monotonic.markNow()
        Logger.setLogWriters(platformLogWriter())
        ComposeFoundationFlags.isNewContextMenuEnabled = true

        validateLoginOptions()

        val logger = configureLogging()
        val crashReporting = startCrashReporting()
        crashGuard.reportCrash = crashReporting::reportCrash

        FileKit.init("warlock")

        // Live telemetry: `--profile` starts it, Help -> Performance toggles it, cleanups stops it.
        val metricRegistry = MetricRegistry()
        val postGcLive = registerDefaultCollectors(metricRegistry)
        val uiLag = UiLagProbe(metricRegistry)
        val tabGauges = TabGauges(metricRegistry)
        val groupMirror = GroupMirrorGauges(metricRegistry)
        groupMirror.attachHooks(cleanups)
        A11yGauges(metricRegistry)
        var perfEnvironment: () -> Pair<Int?, Int?> = { null to null }
        val performanceMonitor =
            PerformanceMonitor(
                initialEnabled = profile,
                telemetry =
                    telemetryForProcess(
                        File(appDirs.getUserDataDir()),
                        ProcessHandle.current().pid(),
                        metricRegistry,
                        selectionStats = ::liveSelectionStats,
                    ),
                groupMirror = groupMirror::report,
                totalScrollbackLines = { perfEnvironment().first },
                connectedTabs = { perfEnvironment().second },
                postGcLiveReader = postGcLive::latestMb,
            )
        registerPerformanceMonitor(performanceMonitor, cleanups)
        val perfLogFile = File(appDirs.getUserDataDir(), "perf-${ProcessHandle.current().pid()}.csv")
        val perfLogger = Logger.withTag("Perf")

        val telemetryPreferences = TelemetryPreferencesStore(File(appDirs.getUserConfigDir()))
        val telemetryBatches = TelemetryBatchRingBuffer(File(appDirs.getUserDataDir(), "telemetry-batches"))
        // Updated from the first window's active Tao render context; read by every system-profile event.
        val activeRenderer = AtomicReference("unknown")
        val sessionStartRecorded = AtomicBoolean(false)
        val appStartupRecorded = AtomicBoolean(false)
        val telemetry =
            TelemetryServices(
                telemetryPreferences,
                telemetryBatches,
                PostHogTelemetryClient(
                    telemetryBatches,
                    { telemetryPreferences.preferences.value },
                    appRelease = appVersion,
                    scope = CoroutineScope(SupervisorJob() + SharedDispatchers.network),
                    preferenceLock = telemetryPreferences.lock,
                    renderer = { activeRenderer.get() },
                    preferenceRevision = telemetryPreferences::performanceConsentRevision,
                    quotaFile = File(appDirs.getUserConfigDir(), "telemetry-daily-count"),
                ),
            )
        // Filled once the window list exists; telemetry teardown runs on the way out and may see no composition.
        var sessionCounts: () -> Pair<Int, Int> = { 0 to 0 }
        crashGuard.endSession =
            registerTelemetryCleanups(telemetry, performanceMonitor, { sessionCounts() }, cleanups, crashGuard, cleanExit)

        // Bound the process-wide Coil cache before the first image is loaded.
        configureWarlockImageLoader()
        val credentials = parseCredentials(logger)

        // Settings that are on disk but unreadable stop the launch here rather than further in.
        // Every store treats missing data as "nothing saved yet", so starting anyway would mean
        // coming up with empty settings and then saving them over settings that were only
        // unreachable, not gone.
        var dbOpenMs = 0.0
        val appContainer =
            try {
                // Loads the config files, runs the DB->TOML migration and seeds default macros before
                // any startup reads below (window size, release channel, auto-connect) touch them.
                openDesktopAppContainer(
                    appDirs,
                    crashReporting,
                    logger,
                    telemetry.client::recordProxyHandoff,
                ) { dbOpenMs = it }.also { container ->
                    container.observeSkin(logger) { path ->
                        File(path).takeIf { it.exists() }?.readBytes()
                    }
                }
            } catch (e: SettingsUnreadableException) {
                reportUnreadableSettingsAndExit(e.problem, logger)
            }
        cleanups += { runBlocking { appContainer.close() } }
        registerAppGauges(metricRegistry, openLoggers = { appContainer.loggingRepository.openLoggerCount })
        val clientSettings = appContainer.clientSettings
        val initialWidth = runBlocking { clientSettings.getWidth() }?.takeIf { it >= 240 } ?: 640
        val initialHeight = runBlocking { clientSettings.getHeight() }?.takeIf { it >= 240 } ?: 480

        val sgeSettings =
            SgeSettings(
                host = sgeHost,
                port = sgePort,
                certificate = runBlocking { Res.readBytes("files/simu.pem") },
                secure = sgeSecure,
            )

        var nextGroupId = 0L

        fun newWindowGroup(tab: GameState) =
            GameWindowGroup(
                nextGroupId++,
                tab,
                TabWindowBounds(appContainer.characterSettingsRepository::saveMainWindowBounds),
                defaultMirrorShown = { clientSettings.currentShowNewTabUberBar() },
            )
        val windowGroups =
            mutableStateListOf<GameWindowGroup>().apply {
                createInitialGameStates(appContainer, credentials, logger).forEach { state ->
                    state.initialBounds = WindowBounds(width, height, positionX, positionY)
                    state.exitOnDisconnect = exitOnDisconnect
                    state.sgeSettings = sgeSettings
                    add(newWindowGroup(state))
                }
            }
        val allGames by derivedStateOf { windowGroups.flatMap { it.tabs } }
        sessionCounts = { windowGroups.size to allGames.size }
        perfEnvironment = { totalScrollbackLines(allGames) to connectedTabCount(allGames) }

        val updater = buildUpdater(appVersion = appVersion, clientSettings = clientSettings)
        val updateSupported = updater.isUpdateSupported()

        // Not in the scripted modes (replays, benchmarks), where nobody is there to answer and a
        // modal dialog would cover the window being watched.
        val scripted = stdin || inputFiles.isNotEmpty() || exitOnDisconnect

        // Tao windows: the native event loop owns the main thread and there is no AWT in the process.
        // Multiple Warlock processes are allowed rather than forwarding a second launch to the first.
        nucleusApplication(enableSingleInstance = false, exitProcessOnExit = false) {
            // One sampler for the app, alive only while profiling is on: switching it off cancels the loop.
            // Subscribe to the switch and run only: metric updates belong to the dialog, and letting them
            // recompose the app would add UI work to the frames being measured.
            val perfStatus by
                remember(performanceMonitor) {
                    performanceMonitor.state.map { it.enabled to it.runId }.distinctUntilChanged()
                }.collectAsState(performanceMonitor.state.value.let { it.enabled to it.runId })
            val (perfEnabled, perfRun) = perfStatus
            TelemetrySessionEffects(telemetry, performanceMonitor) { sessionCounts() }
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
                        val connected = connectedTabCount(tabsSnapshot)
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
            val themeSetting by clientSettings.observeTheme().collectAsState(ThemeSetting.AUTO)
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
                UpdatePrompt(
                    updater = updater,
                    updateSupported = updateSupported,
                    // Dev builds (version "0.0.0-dev", injected by Nucleus for `./gradlew run`) have
                    // no real release to update to, so skip the network update check.
                    checkOnLaunch = !isDev,
                    clientSettings = clientSettings,
                    logger = logger,
                    showDialog = showUpdateDialog,
                    onShowDialogChange = { showUpdateDialog = it },
                    onOutcome = telemetry.client::recordUpdaterOutcome,
                    onBeforeRestart = { telemetry.client.flushBeforeRestart() },
                )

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

                AppImageIntegrationPrompt(clientSettings = clientSettings, logger = logger)

                val syncWarnings by appContainer.lichVmSyncWarnings.collectAsState()
                LichVmSyncWarningHost(
                    warning = syncWarnings.firstOrNull(),
                    hasOpenWindows = windowGroups.isNotEmpty(),
                    scripted = scripted,
                    onDismiss = {
                        appContainer.dismissLichVmSyncWarning()
                        if (windowGroups.isEmpty() && appContainer.lichVmSyncWarnings.value.isEmpty()) {
                            exitApplication()
                        }
                    },
                    showDialog = { title, text, dismiss ->
                        WarlockAlertDialog(
                            title = title,
                            text = text,
                            onDismissRequest = dismiss,
                            confirmButton = { WarlockButton(onClick = dismiss, text = "OK") },
                            height = 220.dp,
                        )
                    },
                    showExitWindow = { title, text, dismiss ->
                        NoticeWindow(title, text, "OK", dismiss, DpSize(460.dp, 220.dp), appIcon)
                    },
                )

                // Asked once, and until it is answered nothing is sent. Closing it without choosing
                // leaves the question for next launch. Shown from inside the first game window
                // below rather than out here: a dialog opened at the application level has no owner,
                // so the main window, opened after it, comes up on top and hides it.
                val crashReportingConsent by appContainer.crashReporting.consent.collectAsState()
                var crashNoticeClosed by remember { mutableStateOf(scripted) }

                val scope = rememberCoroutineScope()
                val actions =
                    remember {
                        // No forwarded launches to admit: each launch is its own process.
                        WindowGroupActions(windowGroups, Any(), scope, {}) {
                            if (shouldExitApplicationOnLastWindowClose(scripted, appContainer.lichVmSyncWarnings.value)) {
                                exitApplication()
                            }
                        }
                    }

                fun addGroup(tab: GameState) {
                    windowGroups.add(newWindowGroup(tab))
                }

                windowGroups.forEach { group ->
                    key(group.id) {
                        val activeTab = group.activeTab
                        var showGroupHud by remember { mutableStateOf(false) }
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
                            StartupSessionEffect(activeRenderer, sessionStartRecorded, telemetry.client) {
                                recordAppStartup(startupNanos, dbOpenMs, appStartupRecorded, telemetry.client)
                            }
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
                                        rememberFrameTimingEnabled(performanceMonitor, windowGroups, group),
                                        tabCount = group.tabs.size,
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
                                            warlockVersion = appVersion,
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
                                                        onMoveTab = { movedTab, toIndex -> group.moveTab(movedTab, toIndex) },
                                                    )
                                                }
                                            },
                                            showUpdateDialog = { showUpdateDialog = true },
                                            sgeSettings = tab.sgeSettings ?: sgeSettings,
                                            viewModelStoreProvider = group.navigationProvider(tab),
                                            leaderItem = group.leaderItemFor(tab),
                                            onToggleGroupHud = { showGroupHud = !showGroupHud },
                                            performanceMonitor = performanceMonitor,
                                            performanceLogPath = perfLogFile.absolutePath,
                                            windowCount = windowGroups.size,
                                            telemetry = telemetry,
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
                        if (showGroupHud) {
                            GroupHudWindow(
                                group = group,
                                appIcon = appIcon,
                                onCloseRequest = { showGroupHud = false },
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
    }

    private val appDirs =
        AppDirs {
            appName = "warlock"
            appAuthor = "WarlockFE"
        }

    private val crashGuard = DesktopCrashGuard().apply { start() }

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
                    version = appVersion,
                    isRelease = !isDev,
                    installHandler = false,
                    crashCountFile = File(appDirs.getUserDataDir(), "crash-reports/crash-daily-count"),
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
                exitProcess(-1)
            }
            try {
                parseSalCredentials(file.readText()).also {
                    logger.d { "Connecting to ${it.host}:${it.port} from .sal file" }
                }
            } catch (e: Exception) {
                println("Failed to parse .sal file: ${e.message}")
                exitProcess(-1)
            }
        } else if (port != null && host != null && key != null) {
            logger.d { "Connecting to $host:$port with $key" }
            SimuGameCredentials(host = host!!, port = port!!, key = key!!)
        } else if (port != null || host != null || key != null) {
            println("If one of \"host\", \"port\", or \"key\" is specified, the other must be as well.")
            exitProcess(-1)
        } else {
            null
        }

    /**
     * Build the [GameState]s to open on startup. Each one only says what to connect to: the window's
     * dashboard connects once it is on screen (see [StartupConnection]), so nothing here waits on
     * the network.
     *
     * Each `--input` file gets its own window/[GameState]; every other launch mode produces a single window.
     */
    private fun createInitialGameStates(
        appContainer: AppContainer,
        credentials: SimuGameCredentials?,
        logger: Logger,
    ): List<GameState> =
        when {
            inputFiles.isNotEmpty() -> {
                inputFiles.map { path ->
                    val file = File(path)
                    if (!file.exists()) {
                        logger.e { "Input file does not exist: $path" }
                        exitProcess(1)
                    }
                    GameState(StartupConnection.Stream { WarlockStreamSocket(file.inputStream()) })
                }
            }

            stdin -> {
                listOf(GameState(StartupConnection.Stream { WarlockStreamSocket(System.`in`) }))
            }

            credentials != null -> {
                listOf(GameState(StartupConnection.Credentials(credentials)))
            }

            autoConnectName != null -> {
                // A misspelled name is an error in the command line, so it is reported there, before
                // any window opens. Connecting is left to the window.
                val connection = runBlocking { appContainer.connectionRepository.getByName(autoConnectName!!) }
                if (connection == null) {
                    println("Invalid connection name: $autoConnectName")
                    exitProcess(-1)
                }
                listOf(GameState(StartupConnection.Stored(connection)))
            }

            else -> {
                listOf(GameState())
            }
        }
}

fun main(args: Array<String>) {
    // Before any renderer or Skiko class initialises: bounds Skia's off-heap GPU resource cache.
    applyNativeMemoryLimits()
    WarlockCommand()
        .versionOption(appVersion)
        // Nucleus packs the Linux AppImage via electron-builder, whose AppRun injects --no-sandbox
        // when the kernel blocks unprivileged user namespaces (Ubuntu 24.04+ default), assuming an
        // Electron binary. We're a JVM app with no sandbox to disable, so drop the flag rather than
        // abort startup on an unknown option.
        .main(args.filterNot { it == "--no-sandbox" })
}

internal fun shouldExitApplicationOnLastWindowClose(
    scripted: Boolean,
    pendingSyncWarnings: List<String>,
): Boolean = scripted || pendingSyncWarnings.isEmpty()

internal fun runWithDesktopCleanups(onUncaught: (Throwable) -> Unit = {}, run: (MutableList<() -> Unit>, () -> Boolean) -> Unit) {
    val cleanExit = AtomicBoolean(false)
    val cleanups = mutableListOf<() -> Unit>()
    try {
        run(cleanups, cleanExit::get)
        cleanExit.set(true)
    } catch (t: Throwable) {
        runCatching { onUncaught(t) }.getOrNull().also { throw t }
    } finally {
        cleanups.forEach { runCatching { it() }.getOrNull() }
    }
}

internal const val CRASH_FLUSH_TIMEOUT_MS = 3_000L

internal class DesktopCrashGuard(
    @Volatile var reportCrash: (Throwable, Long) -> Unit = { _, _ -> },
    @Volatile var endSession: (Long) -> Unit = {},
) : Thread.UncaughtExceptionHandler {
    private var prev: Thread.UncaughtExceptionHandler? = null
    private val lock = ReentrantLock()
    private val idle = lock.newCondition()
    private var inFlight = 0
    private var crashed = false
    private val handled = ArrayDeque<Throwable>()

    fun handle(error: Throwable) {
        lock.withLock {
            if (handled.any { it === error }) return
            if (handled.size >= 64) handled.removeFirst()
            handled.addLast(error)
            crashed = true
            inFlight++
        }
        try {
            val deadlineNs = System.nanoTime() + CRASH_FLUSH_TIMEOUT_MS * 1_000_000L

            fun leftMs() = ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)
            runCatching { reportCrash(error, (leftMs() - 500L).coerceAtLeast(0L)) }.getOrNull()
            runCatching { endSession(leftMs()) }.getOrNull()
        } finally {
            lock.withLock { if (--inFlight == 0) idle.signalAll() }
        }
    }

    fun awaitCrash(timeoutMs: Long = CRASH_FLUSH_TIMEOUT_MS): Boolean {
        val deadlineNs = System.nanoTime() + timeoutMs.coerceAtLeast(0L) * 1_000_000L
        lock.withLock {
            while (inFlight > 0) {
                val leftNs = deadlineNs - System.nanoTime()
                if (leftNs <= 0L) break
                if (runCatching { idle.awaitNanos(leftNs) }.isFailure) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            return crashed
        }
    }

    @Synchronized fun start() {
        if (Thread.getDefaultUncaughtExceptionHandler() === this) return
        prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler(this)
    }

    @Synchronized fun stop() {
        if (Thread.getDefaultUncaughtExceptionHandler() === this) Thread.setDefaultUncaughtExceptionHandler(prev)
    }

    override fun uncaughtException(t: Thread, e: Throwable) = handle(e).also { e.printStackTrace() }
}

internal fun registerTelemetryCleanups(
    telemetry: TelemetryServices,
    monitor: PerformanceMonitor,
    sessionCounts: () -> Pair<Int, Int>,
    cleanups: MutableList<() -> Unit>,
    crashGuard: DesktopCrashGuard? = null,
    cleanExit: () -> Boolean,
): (timeoutMs: Long) -> Unit {
    val ended = AtomicBoolean(false)
    val done = CountDownLatch(1)

    fun end(clean: Boolean, budget: Long) {
        if (!ended.compareAndSet(false, true)) {
            runCatching { done.await(minOf(budget, CRASH_FLUSH_TIMEOUT_MS).coerceAtLeast(1L), TimeUnit.MILLISECONDS) }.getOrNull()
            return
        }
        try {
            applyTelemetryPreferences(TelemetryPreferences(), telemetry.client, monitor)
            telemetry.client.recordSessionEnd(cleanExit = clean && crashGuard?.awaitCrash(0L) != true)
            telemetry.client.shutdown(budget)
        } finally {
            done.countDown()
        }
    }
    cleanups += {
        var crashed = crashGuard?.awaitCrash(CRASH_FLUSH_TIMEOUT_MS) == true
        if (!crashed) {
            runCatching { sessionCounts().let { (w, t) -> runBlocking { monitor.recordSessionHealth(w, t) } } }.getOrNull()
            crashed = crashGuard?.awaitCrash(CRASH_FLUSH_TIMEOUT_MS) == true
        }
        if (crashed && ended.get()) {
            runCatching { done.await(CRASH_FLUSH_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrNull()
        } else {
            end(clean = cleanExit() && !crashed, budget = if (crashed) 0L else 5_000L)
        }
    }
    return { end(clean = false, budget = it) }
}

@Composable
internal fun TelemetrySessionEffects(
    telemetry: TelemetryServices,
    monitor: PerformanceMonitor,
    sessionCounts: () -> Pair<Int, Int>,
) {
    val counts = rememberUpdatedState(sessionCounts)
    LaunchedEffect(telemetry) { telemetry.preferences.preferences.collect { applyTelemetryPreferences(it, telemetry.client, monitor) } }
    LaunchedEffect(telemetry, monitor) {
        while (true) {
            delay(15.minutes)
            counts.value().let { (windows, tabs) -> monitor.recordSessionHealth(windows, tabs) }
        }
    }
}

@Composable
internal fun rememberFrameTimingEnabled(
    monitor: PerformanceMonitor,
    windowGroups: List<GameWindowGroup>,
    group: GameWindowGroup,
): Boolean {
    val enabled by
        remember(monitor) { monitor.state.map { it.frameTimingEnabled }.distinctUntilChanged() }
            .collectAsState(monitor.state.value.frameTimingEnabled)
    return enabled && windowGroups.firstOrNull { !it.closing } === group
}

/** Routes UI interaction samples into telemetry only while the user has opted in. */
internal fun applyTelemetryPreferences(
    preferences: TelemetryPreferences,
    client: PostHogTelemetryClient,
    monitor: PerformanceMonitor? = null,
) {
    val performance = preferences.performanceMetrics
    StreamDiagnostics.enabled = performance
    StreamDiagnostics.onStreamParseSpike = if (performance) client::recordStreamParseSpike else null
    StreamDiagnostics.onStreamQueueBacklog = if (performance) client::recordStreamQueueBacklog else null
    if (monitor != null) {
        monitor.setTelemetryInteraction(client.takeIf { preferences.interactionTiming })
        monitor.setPerformanceTelemetry(client.takeIf { performance })
    } else {
        InteractionProfiling.enabled = preferences.interactionTiming
        InteractionProfiling.onInteraction =
            if (preferences.interactionTiming) {
                { sample -> client.recordInteraction(sample.name, sample.durationMs, sample.itemCount) }
            } else {
                null
            }
    }
}

@Suppress("ktlint:compose:modifier-missing-check")
@Composable
internal fun LichVmSyncWarningHost(
    warning: String?,
    hasOpenWindows: Boolean,
    scripted: Boolean,
    onDismiss: () -> Unit,
    showDialog: @Composable (title: String, text: String, onDismiss: () -> Unit) -> Unit,
    showExitWindow: @Composable (title: String, text: String, onDismiss: () -> Unit) -> Unit,
) {
    if (warning == null || scripted) return
    if (hasOpenWindows) {
        showDialog("Lich database sync", warning, onDismiss)
    } else {
        showExitWindow("Lich database sync", warning, onDismiss)
    }
}
