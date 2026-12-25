package warlockfe.warlock3.app

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.rememberWindowState
import androidx.lifecycle.viewmodel.ViewModelStoreProvider
import dev.nucleusframework.application.DecoratedWindow
import dev.nucleusframework.window.DecoratedWindowScope
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.dialogs.FileKitDialogSettings
import io.github.vinceglb.filekit.dialogs.compose.rememberFilePickerLauncher
import io.github.vinceglb.filekit.dialogs.compose.rememberFileSaverLauncher
import io.github.vinceglb.filekit.utils.toKotlinxIoPath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.jetbrains.jewel.ui.component.Text
import warlockfe.warlock3.compose.AppContainer
import warlockfe.warlock3.compose.MainScreenViewModels
import warlockfe.warlock3.compose.desktop.theme.WarlockTitleBar
import warlockfe.warlock3.compose.desktop.ui.DesktopMainScreen
import warlockfe.warlock3.compose.desktop.ui.game.DesktopReconnectingDialog
import warlockfe.warlock3.compose.desktop.ui.game.LeaderItem
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.shim.WarlockAlertDialog
import warlockfe.warlock3.compose.shim.WarlockButton
import warlockfe.warlock3.compose.ui.settings.SettingsPage
import warlockfe.warlock3.compose.ui.settings.WindowSettingsLiveContext
import warlockfe.warlock3.compose.ui.webui.LichWebUiDialog
import warlockfe.warlock3.compose.ui.webui.LichWebUiDialogController
import warlockfe.warlock3.compose.util.createPlatformDialogSettings
import warlockfe.warlock3.core.client.GameCharacter
import warlockfe.warlock3.core.prefs.export.WarlockExportFile
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.core.webui.LichWebUiClient
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun FrameTimingEffect(
    monitor: PerformanceMonitor,
    enabled: Boolean,
    // The frame clock is injectable so a test can count the requests the effect actually makes.
    awaitFrameNanos: suspend () -> Long = { withFrameNanos { it } },
    // The stall detector's clock; injectable so a test can open a gap without waiting in real time.
    stallClockNanos: () -> Long = System::nanoTime,
    // The process main thread's finder is injectable so a test can supply a thread with a known stack.
    mainThread: () -> Thread? = ::findProcessMainThread,
) {
    // Window-owned, never per-tab: switching tabs must not interrupt it; profiling off runs nothing.
    if (!enabled) return
    // enabled and the run identity travel as one snapshot: a Stop can reach the monitor a frame before
    // the parent passes down its new flag, and an effect restarted on that stopped run must not collect.
    val profile by
        remember(monitor) {
            monitor.state.map { it.enabled to it.runId }.distinctUntilChanged()
        }.collectAsState(monitor.state.value.let { it.enabled to it.runId })
    if (!profile.first) return
    // Restart with the run: a frame that straddles a Stop/Start must not be credited to either run.
    val runId = profile.second
    val frame = rememberUpdatedState(awaitFrameNanos)
    val focused = rememberUpdatedState(LocalWindowInfo.current.isWindowFocused)
    val stallClock = rememberUpdatedState(stallClockNanos)
    val mainThreadFinder = rememberUpdatedState(mainThread)
    LaunchedEffect(monitor, runId) {
        var last = frame.value()
        val detector =
            FrameStallDetector(
                mainThread = { mainThreadFinder.value() },
                onIdleGap = { monitor.recordIdleGap(runId) },
                clock = { stallClock.value() },
            )
        // The baseline frame goes to the detector too, so it sees the same frame sequence as recordFrameNanos.
        detector.onFrame(Thread.currentThread(), focused.value)
        // The one watchdog. It only reads the clock and the UI stack; it never awaits a frame, so the frame clock is untouched.
        launch(Dispatchers.Default) {
            while (true) {
                delay(FRAME_STALL_POLL_MS)
                detector.poll()
            }
        }
        while (true) {
            val now = frame.value()
            monitor.recordFrameNanos(now - last, runId)
            last = now
            detector.onFrame(Thread.currentThread(), focused.value)?.let { monitor.recordFrameStall(it, runId) }
        }
    }
}

// The process main thread: it can hold a stall that the AWT frame thread does not show, so it is sampled too.
internal fun findProcessMainThread(): Thread? = Thread.getAllStackTraces().keys.firstOrNull { it.name == "main" }

@Composable
internal fun DecoratedWindowScope.WarlockApp(
    title: String,
    warlockVersion: String,
    appContainer: AppContainer,
    gameState: GameState,
    // Every open window, so the memory view can account for the whole app rather than just this one.
    games: List<GameState>,
    openNewWindow: () -> Unit,
    openNewTab: () -> Unit,
    // Leaves the game for the dashboard on the window group's close path, not this tab's scope.
    goToDashboard: () -> Unit,
    // Closes the connection on the window group's close path too: a tab switch must not cancel it.
    disconnect: () -> Unit,
    showUpdateDialog: () -> Unit,
    sgeSettings: SgeSettings,
    // Live performance telemetry; null hides Help -> Performance. Defaults keep existing callers unchanged.
    performanceMonitor: PerformanceMonitor? = null,
    performanceLogPath: String? = null,
    windowCount: Int = 1,
    // Granular opt-in cloud telemetry; null hides Help -> Telemetry & Bug Reporting.
    telemetryPreferences: TelemetryPreferencesStore? = null,
    telemetryBatches: TelemetryBatchRingBuffer? = null,
    telemetryClient: PostHogTelemetryClient? = null,
    tabStrip: @Composable () -> Unit = {},
    // The tab's navigation stores; they outlive this UI leaving composition for another tab.
    viewModelStoreProvider: ViewModelStoreProvider? = null,
    // The tab's "Group leader" item; built by the caller where the group is in scope.
    leaderItem: LeaderItem? = null,
    // Toggles the group's compact single-window Group HUD.
    onToggleGroupHud: (() -> Unit)? = null,
    // Mounts the title bar's window actions through a test renderer instead of the native window chrome, which Jewel's class file needs a
    // newer JVM than the tests run on. It is handed production's own bindings, so clicking them exercises the real wiring.
    titleBarContent: (@Composable (menus: List<AppMenu>, goToDashboard: () -> Unit) -> Unit)? = null,
    // The WebUI transport factory is injectable so a test can observe which endpoints the host opens.
    webUiClientFactory: (AppContainer) -> LichWebUiClient = { LichWebUiClient(it.mudMobileHttpClient) },
    // Mounts the Lich WebUI dialog through a test renderer instead of a native Nucleus dialog window.
    webUiDialogHost: (@Composable (title: String, onCloseRequest: () -> Unit, content: @Composable () -> Unit) -> Unit)? = null,
    // Mounts the app's wiring with plain content: the navigation host also needs the desktop UI stack.
    content: (@Composable () -> Unit)? = null,
) {
    val mainScreenViewModels = remember(appContainer, sgeSettings) { MainScreenViewModels(appContainer, sgeSettings) }
    var showSettings by remember { mutableStateOf(false) }
    // Which page the settings dialog opens to, plus the window whose editor to focus. Set by a game
    // window's "Window settings" action; reset to the General landing when opened from the app menu.
    var settingsInitialPage by remember { mutableStateOf(SettingsPage.General) }
    var settingsWindowTarget by remember { mutableStateOf<String?>(null) }
    var transferMessage by rememberSaveable { mutableStateOf<String?>(null) }
    var wraythImportMessages by remember { mutableStateOf<List<String>?>(null) }
    var showWraythCharacterSelect by remember { mutableStateOf(false) }
    var wraythTarget by remember { mutableStateOf("global") }
    var pendingImport by remember { mutableStateOf<WarlockExportFile?>(null) }
    var currentCharacter: GameCharacter? by remember { mutableStateOf(null) }
    val characters by appContainer.characterRepository.observeAllCharacters().collectAsState(emptyList())
    val transfer = appContainer.settingsTransferUseCase
    val scope = rememberCoroutineScope()

    // Run a settings export/import in the background, reporting its result message (the block returns
    // the success/info message; any exception becomes "$errorPrefix: <message>").
    fun runTransfer(
        errorPrefix: String,
        block: suspend () -> String,
    ) {
        scope.launch {
            transferMessage =
                try {
                    block()
                } catch (e: Exception) {
                    "$errorPrefix: ${e.message}"
                }
        }
    }

    var showAboutDialog by remember { mutableStateOf(false) }
    var showPerformanceDialog by remember { mutableStateOf(false) }
    var showTelemetryDialog by remember { mutableStateOf(false) }
    var sideBarVisible by remember { mutableStateOf(false) }
    val wraythFileLauncher =
        rememberFilePickerLauncher(
            dialogSettings = FileKitDialogSettings.createPlatformDialogSettings("Choose Wrayth settings file to import"),
        ) { file ->
            if (file != null) {
                scope.launch {
                    wraythImportMessages =
                        appContainer.wraythImporter.importFile(wraythTarget, file.file.toKotlinxIoPath())
                }
            }
        }
    val gameViewModel = (gameState.screen as? GameScreen.ConnectedGameState)?.viewModel
    val connectedCharacterId by
        remember(gameViewModel) { gameViewModel?.connectedCharacterId ?: MutableStateFlow(null) }
            .collectAsState()
    // Live window state for the Appearance -> Windows section (titles + show/hide in the running
    // layout); null when nothing is connected, so the section falls back to id-only, repo-only edits.
    val windowLiveContext =
        remember(gameViewModel, connectedCharacterId) {
            val cid = connectedCharacterId
            if (gameViewModel != null && cid != null) {
                WindowSettingsLiveContext(
                    connectedCharacterId = cid,
                    windowInfo = gameViewModel.residentWindows,
                    openWindow = gameViewModel::openWindow,
                    closeWindow = gameViewModel::closeWindow,
                )
            } else {
                null
            }
        }
    // A game window's "Window settings" action opens the settings dialog to its editor.
    LaunchedEffect(gameViewModel) {
        gameViewModel?.editWindowSettingsRequests?.collect { name ->
            settingsInitialPage = SettingsPage.Windows
            settingsWindowTarget = name
            showSettings = true
        }
    }
    val disconnectedFlow = remember(gameViewModel) { gameViewModel?.disconnected ?: MutableStateFlow(false) }
    val disconnected by disconnectedFlow.collectAsState()
    val reconnectingFlow = remember(gameViewModel) { gameViewModel?.reconnecting ?: MutableStateFlow(false) }
    val reconnecting by reconnectingFlow.collectAsState()
    val lichWebUiController =
        remember(appContainer, gameViewModel) {
            LichWebUiDialogController(
                client = webUiClientFactory(appContainer),
                scope = scope,
            )
        }
    val controllerDisposed = remember(lichWebUiController) { AtomicBoolean(false) }
    var liveWebUiUrl by remember(lichWebUiController) { mutableStateOf<String?>(null) }
    // Collect the replacement client's flow directly in the effect that owns its controller: collectAsState
    // can still hold the previous client's URL when the tab's game (and controller) is replaced.
    LaunchedEffect(lichWebUiController, gameViewModel) {
        val flow = gameViewModel?.webUiUrl
        if (flow == null) {
            liveWebUiUrl = null
            return@LaunchedEffect
        }
        flow.collect { url ->
            liveWebUiUrl = url
            if (url != null) {
                lichWebUiController.open(url)
            } else if (lichWebUiController.state.value.isOpen) {
                lichWebUiController.close()
            }
        }
    }
    DisposableEffect(lichWebUiController) {
        onDispose {
            controllerDisposed.set(true)
            lichWebUiController.dispose()
        }
    }
    val lichWebUiDialogState by lichWebUiController.state.collectAsState()
    val scriptFilePickerLauncher =
        rememberFilePickerLauncher(
            dialogSettings = FileKitDialogSettings.createPlatformDialogSettings("Run script"),
            directory = PlatformFile(appContainer.scriptDirRepository.getDefaultDir()),
        ) { file ->
            if (file != null) gameViewModel?.runScript(file.file.toKotlinxIoPath())
        }
    val exportFileSaveLauncher =
        rememberFileSaverLauncher(dialogSettings = FileKitDialogSettings.createDefault()) { file ->
            file?.let {
                runTransfer("Failed to export settings") {
                    it.file.writeText(transfer.exportAll())
                    "Settings exported successfully"
                }
            }
        }
    val exportCharacterFileSaveLauncher =
        rememberFileSaverLauncher(dialogSettings = FileKitDialogSettings.createDefault()) { file ->
            file?.let {
                runTransfer("Failed to export character") {
                    val character = currentCharacter ?: return@runTransfer "No character selected to export"
                    it.file.writeText(transfer.exportCharacter(character.id))
                    "Character exported successfully"
                }
            }
        }
    val importFilePickerLauncher =
        rememberFilePickerLauncher(
            dialogSettings = FileKitDialogSettings.createPlatformDialogSettings("Import settings"),
        ) { file ->
            file?.let {
                scope.launch {
                    try {
                        pendingImport = transfer.parse(it.file.readText())
                    } catch (e: Exception) {
                        transferMessage = "Failed to read import file: ${e.message}"
                    }
                }
            }
        }
    // The title bar's menus, built with the group-scoped actions so a test renderer clicks the very item production shows.
    val menus =
        listOfNotNull(
            fileMenu(
                isConnected = gameState.screen is GameScreen.ConnectedGameState,
                disconnected = disconnected,
                openNewWindow = openNewWindow,
                openNewTab = openNewTab,
                runScript = { scriptFilePickerLauncher.launch() },
                showWebUi =
                    liveWebUiUrl?.takeUnless { lichWebUiDialogState.isOpen }?.let {
                        {
                            // The menu can outlive both this controller and the client it was built
                            // for: ignore clicks once the controller is disposed or replaced on the tab.
                            val activeViewModel = (gameState.screen as? GameScreen.ConnectedGameState)?.viewModel
                            val url = activeViewModel?.webUiUrl?.value
                            if (!controllerDisposed.get() &&
                                activeViewModel != null &&
                                activeViewModel === gameViewModel &&
                                url != null &&
                                !lichWebUiController.state.value.isOpen
                            ) {
                                lichWebUiController.open(url)
                            }
                        }
                    },
                exportSettings = { exportFileSaveLauncher.launch(suggestedName = "settings", defaultExtension = "json") },
                exportCharacter =
                    currentCharacter?.let { character ->
                        { exportCharacterFileSaveLauncher.launch(suggestedName = character.name, defaultExtension = "json") }
                    },
                importSettings = { importFilePickerLauncher.launch() },
                importWraythSettings = { showWraythCharacterSelect = true },
                showSettings = {
                    settingsInitialPage = SettingsPage.General
                    settingsWindowTarget = null
                    showSettings = true
                },
                disconnect = disconnect,
            ),
            onToggleGroupHud?.let { toggle ->
                AppMenu(
                    title = "Group",
                    items = listOf(AppMenuItem("Group HUD", onClick = toggle)),
                )
            },
            helpMenu(
                showUpdates = showUpdateDialog,
                toggleAbout = { showAboutDialog = !showAboutDialog },
                showPerformance = performanceMonitor?.let { { showPerformanceDialog = true } },
                showTelemetry =
                    if (telemetryPreferences != null && telemetryBatches != null && telemetryClient != null) {
                        { showTelemetryDialog = true }
                    } else {
                        null
                    },
            ),
        )
    if (titleBarContent != null) {
        titleBarContent(menus, goToDashboard)
    } else {
        TitleBarView(
            title = title,
            sideBarVisible = sideBarVisible,
            showSideBar = { sideBarVisible = it },
            isConnected = gameState.screen is GameScreen.ConnectedGameState,
            disconnected = disconnected,
            canReconnect = gameViewModel?.canReconnect == true,
            reconnect = { (gameState.screen as? GameScreen.ConnectedGameState)?.viewModel?.reconnect() },
            goToDashboard = goToDashboard,
            openNewTab = openNewTab,
            menus = menus,
        )
    }
    // Between the title bar and the screen, so the strip never covers the menu.
    tabStrip()

    if (showWraythCharacterSelect) {
        SelectCharacterDialog(
            title = "Import Wrayth settings into",
            confirmText = "Choose file...",
            characters = characters,
            onCancel = { showWraythCharacterSelect = false },
            onSelect = { character ->
                showWraythCharacterSelect = false
                wraythTarget = character?.id ?: "global"
                wraythFileLauncher.launch()
            },
        )
    }

    wraythImportMessages?.let { messages ->
        WraythImportResultDialog(messages = messages, onClose = { wraythImportMessages = null })
    }

    when (val import = pendingImport) {
        is WarlockExportFile.SingleCharacter -> {
            ImportCharacterDialog(
                character = import.character,
                characters = characters,
                onCancel = { pendingImport = null },
                onImport = { targetCharacterId, mode ->
                    pendingImport = null
                    runTransfer("Failed to import character") {
                        transfer.importCharacter(import.character, targetCharacterId, mode)
                        "Character imported successfully"
                    }
                },
            )
        }

        is WarlockExportFile.Full -> {
            ImportFullDialog(
                export = import.export,
                existingCharacterIds = characters.map { it.id }.toSet(),
                onCancel = { pendingImport = null },
                onImport = { resolutions ->
                    pendingImport = null
                    runTransfer("Failed to import settings") {
                        transfer.importFull(import.export, resolutions)
                        "Settings imported successfully"
                    }
                },
            )
        }

        null -> {}
    }

    if (transferMessage != null) {
        WarlockAlertDialog(
            title = "Settings",
            text = transferMessage!!,
            onDismissRequest = { transferMessage = null },
            confirmButton = {
                WarlockButton(onClick = { transferMessage = null }, text = "OK")
            },
        )
    }
    if (showAboutDialog) {
        AboutDialog(warlockVersion) { showAboutDialog = false }
    }
    if (showPerformanceDialog && performanceMonitor != null) {
        PerformanceDialog(
            monitor = performanceMonitor,
            windowCount = windowCount,
            tabCount = games.size,
            connectedTabCount = games.count { it.screen is GameScreen.ConnectedGameState },
            logPath = performanceLogPath,
            onCloseRequest = { showPerformanceDialog = false },
        )
    }
    if (showTelemetryDialog && telemetryPreferences != null && telemetryBatches != null && telemetryClient != null) {
        TelemetryDialog(
            preferences = telemetryPreferences,
            batches = telemetryBatches,
            client = telemetryClient,
            onCloseRequest = { showTelemetryDialog = false },
            metricsJson = {
                performanceMonitor
                    ?.state
                    ?.value
                    ?.samples
                    ?.lastOrNull()
                    ?.toTelemetryBody()
            },
        )
    }
    if (reconnecting) {
        DesktopReconnectingDialog(onGoToDashboard = goToDashboard)
    }
    if (lichWebUiDialogState.isOpen && (webUiDialogHost != null || lichWebUiDialogState.pages.isNotEmpty())) {
        val dialogContent: @Composable () -> Unit = {
            LichWebUiDialog(
                controller = lichWebUiController,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (webUiDialogHost != null) {
            webUiDialogHost("Lich WebUI", lichWebUiController::close, dialogContent)
        } else {
            val webUiWindowState = rememberWindowState(width = 720.dp, height = 520.dp)
            DecoratedWindow(
                title = "Lich WebUI",
                onCloseRequest = lichWebUiController::close,
                state = webUiWindowState,
            ) {
                WarlockTitleBar {
                    Text(
                        text = "Lich WebUI",
                        modifier = Modifier.align(Alignment.Start).padding(start = 12.dp),
                    )
                }
                dialogContent()
            }
        }
    }

    if (content != null) {
        content()
    } else {
        DesktopMainScreen(
            viewModels = mainScreenViewModels,
            gameState = gameState,
            updateCurrentCharacter = { currentCharacter = it },
            sideBarVisible = sideBarVisible,
            viewModelStoreProvider = viewModelStoreProvider,
            leaderItem = leaderItem,
        )
    }

    if (showSettings) {
        SettingsDialog(
            currentCharacter = currentCharacter,
            closeDialog = { showSettings = false },
            settingsViewModelFactory = appContainer.settingsViewModelFactory,
            crashReporting = appContainer.crashReporting,
            initialPage = settingsInitialPage,
            initialWindowTarget = settingsWindowTarget,
            windowLiveContext = windowLiveContext,
        )
    }
}
