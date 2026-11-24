package warlockfe.warlock3.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.ViewModelStoreProvider
import dev.nucleusframework.window.DecoratedWindowScope
import io.github.vinceglb.filekit.dialogs.FileKitDialogSettings
import io.github.vinceglb.filekit.dialogs.compose.rememberFilePickerLauncher
import io.github.vinceglb.filekit.utils.toKotlinxIoPath
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import warlockfe.warlock3.compose.AppContainer
import warlockfe.warlock3.compose.desktop.shim.WarlockAlertDialog
import warlockfe.warlock3.compose.desktop.shim.WarlockButton
import warlockfe.warlock3.compose.desktop.ui.DesktopMainScreen
import warlockfe.warlock3.compose.desktop.ui.game.DesktopReconnectingDialog
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.ui.settings.SettingsPage
import warlockfe.warlock3.compose.ui.settings.WindowSettingsLiveContext
import warlockfe.warlock3.compose.util.createPlatformDialogSettings
import warlockfe.warlock3.core.client.GameCharacter
import warlockfe.warlock3.core.prefs.export.WarlockExportFile
import warlockfe.warlock3.core.sge.SgeSettings

/** The group-scoped actions the title bar carries, mapped once so every path uses the same ones. */
internal class TitleBarActions(
    val goToDashboard: () -> Unit,
    val openNewWindow: () -> Unit,
    val openNewTab: () -> Unit,
    val disconnect: () -> Unit,
)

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
    tabStrip: @Composable () -> Unit = {},
    // The tab's navigation stores; they outlive this UI leaving composition for another tab.
    viewModelStoreProvider: ViewModelStoreProvider? = null,
    // Mounts the title bar's menus instead of the native window chrome, which needs a real window.
    titleBar: (@Composable (TitleBarActions) -> Unit)? = null,
    // Mounts the app's wiring with plain content: the navigation host also needs the desktop UI stack.
    content: (@Composable () -> Unit)? = null,
) {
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
    // The window group's actions, mapped once: the native title bar and a mounted menu bar must not
    // disagree about which disconnect a tab uses.
    val titleBarActions =
        TitleBarActions(
            goToDashboard = goToDashboard,
            openNewWindow = openNewWindow,
            openNewTab = openNewTab,
            disconnect = disconnect,
        )
    if (titleBar != null) {
        titleBar(titleBarActions)
    } else {
        TitleBarView(
            title = title,
            sideBarVisible = sideBarVisible,
            showSideBar = { sideBarVisible = it },
            isConnected = gameState.screen is GameScreen.ConnectedGameState,
            disconnected = disconnected,
            canReconnect = gameViewModel?.canReconnect == true,
            reconnect = { (gameState.screen as? GameScreen.ConnectedGameState)?.viewModel?.reconnect() },
            goToDashboard = titleBarActions.goToDashboard,
            openNewWindow = titleBarActions.openNewWindow,
            openNewTab = titleBarActions.openNewTab,
            showSettingsDialog = {
                settingsInitialPage = SettingsPage.General
                settingsWindowTarget = null
                showSettings = true
            },
            disconnect = titleBarActions.disconnect,
            scriptDirectory = appContainer.scriptDirRepository.getDefaultDir(),
            runScript = {
                val screen = gameState.screen
                if (screen is GameScreen.ConnectedGameState) {
                    screen.viewModel.runScript(it)
                }
            },
            showUpdateDialog = showUpdateDialog,
            showAboutDialog = { showAboutDialog = !showAboutDialog },
            exportSettings = { file ->
                runTransfer("Failed to export settings") {
                    file.writeText(transfer.exportAll())
                    "Settings exported successfully"
                }
            },
            exportCharacterSettings = { file ->
                runTransfer("Failed to export character") {
                    val character = currentCharacter ?: return@runTransfer "No character selected to export"
                    file.writeText(transfer.exportCharacter(character.id))
                    "Character exported successfully"
                }
            },
            importSettings = { file ->
                scope.launch {
                    try {
                        pendingImport = transfer.parse(file.readText())
                    } catch (e: Exception) {
                        transferMessage = "Failed to read import file: ${e.message}"
                    }
                }
            },
            importWraythSettings = { showWraythCharacterSelect = true },
            currentCharacterName = currentCharacter?.name,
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
    if (reconnecting) {
        DesktopReconnectingDialog(onGoToDashboard = goToDashboard)
    }

    if (content != null) {
        content()
    } else {
        DesktopMainScreen(
            sgeViewModelFactory = appContainer.sgeViewModelFactory,
            dashboardViewModelFactory = appContainer.dashboardViewModelFactory,
            gameState = gameState,
            updateCurrentCharacter = { currentCharacter = it },
            sgeSettings = sgeSettings,
            sideBarVisible = sideBarVisible,
            viewModelStoreProvider = viewModelStoreProvider,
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
