package warlockfe.warlock3.app

// A platform-agnostic description of the app menus, defined once (see TitleBarView) and rendered as
// popup menus in the title bar. A null [AppMenu.items] entry is a separator.
internal class AppMenu(
    val title: String,
    val items: List<AppMenuItem?>,
)

internal class AppMenuItem(
    val label: String,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

internal fun disconnectMenuItem(
    isConnected: Boolean,
    disconnected: Boolean,
    disconnect: () -> Unit,
): AppMenuItem = AppMenuItem("Disconnect", enabled = isConnected && !disconnected, onClick = disconnect)

/** The File menu, defined once so the actions it carries are exactly the title bar's. */
internal fun fileMenu(
    isConnected: Boolean,
    disconnected: Boolean,
    openNewWindow: () -> Unit,
    openNewTab: () -> Unit,
    runScript: () -> Unit,
    exportSettings: () -> Unit,
    exportCharacter: (() -> Unit)?,
    importSettings: () -> Unit,
    importWraythSettings: () -> Unit,
    showSettings: () -> Unit,
    disconnect: () -> Unit,
): AppMenu =
    AppMenu(
        title = "File",
        items =
            listOf(
                AppMenuItem("New window", onClick = openNewWindow),
                AppMenuItem("New tab", onClick = openNewTab),
                AppMenuItem("Run script...", enabled = isConnected, onClick = runScript),
                null,
                AppMenuItem(label = "Export all settings...", onClick = exportSettings),
                AppMenuItem(
                    label = "Export current character...",
                    enabled = exportCharacter != null,
                    onClick = { exportCharacter?.invoke() },
                ),
                AppMenuItem("Import settings...", onClick = importSettings),
                AppMenuItem("Import wrayth settings...", onClick = importWraythSettings),
                AppMenuItem("Settings...", onClick = showSettings),
                null,
                disconnectMenuItem(isConnected, disconnected, disconnect),
            ),
    )
