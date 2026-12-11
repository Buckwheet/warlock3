package warlockfe.warlock3.compose.util

import androidx.compose.foundation.text.contextmenu.builder.TextContextMenuBuilderScope
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.Clipboard

expect fun TextContextMenuBuilderScope.addItem(
    key: Any,
    label: String,
    onClick: TextContextMenuSession.() -> Unit,
)

data object SettingsContextMenuItemKey

data object ClearContextMenuItemKey

data object CloseContextMenuItemKey

data object CopyContextMenuItemKey

data object SelectAllContextMenuItemKey

/** What the story window menu runs; null outside a game screen, where neither item is offered. */
class WindowMenuActions(
    val copy: (windowName: String, clipboard: Clipboard) -> Unit,
    val selectAll: (windowName: String) -> Unit,
)

val LocalWindowMenuActions = staticCompositionLocalOf<WindowMenuActions?> { null }
