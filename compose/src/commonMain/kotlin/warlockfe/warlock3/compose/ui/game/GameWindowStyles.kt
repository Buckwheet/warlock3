package warlockfe.warlock3.compose.ui.game

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import warlockfe.warlock3.compose.ui.window.LocalBackgroundFlashes
import warlockfe.warlock3.compose.ui.window.LocalProgressBarSettings
import warlockfe.warlock3.compose.ui.window.LocalWindowFindController
import warlockfe.warlock3.compose.ui.window.LocalWindowScrollController
import warlockfe.warlock3.compose.ui.window.LocalWindowSelectionController
import warlockfe.warlock3.compose.ui.window.ProgressBarSettingsState
import warlockfe.warlock3.compose.ui.window.WindowSelectionRegistry
import warlockfe.warlock3.compose.util.LocalBaseStyle
import warlockfe.warlock3.compose.util.LocalPanelDefaults
import warlockfe.warlock3.compose.util.LocalStyleMap
import warlockfe.warlock3.compose.util.LocalWindowMenuActions
import warlockfe.warlock3.compose.util.PanelDefaults
import warlockfe.warlock3.compose.util.WindowMenuActions

/**
 * The character's presentation - highlight presets, base style, fonts, panel scale, progress bar
 * settings - as the composition locals a game window's body reads.
 *
 * Its own function because more than one root has to provide exactly the same set. Every game
 * screen wraps its windows with it, and on desktop a detached window cannot inherit them: it
 * composes inside its own OS window, opened from the application scope, so nothing the game screen
 * provides is above it. `Main` wraps those, which is what keeps a window's fonts and colours from
 * changing the moment it is torn off.
 */

internal fun windowMenuActions(
    viewModel: GameViewModel,
    scope: CoroutineScope,
): WindowMenuActions =
    WindowMenuActions(
        copy = { windowName, clipboard ->
            scope.launch {
                try {
                    viewModel.copyWindowSelection(windowName, clipboard)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.w(e) { "Copying window selection failed" }
                }
            }
        },
        selectAll = { windowName -> viewModel.selectAllInWindow(windowName) },
    )

@Suppress("ktlint:compose:vm-forwarding-check")
@Composable
fun GameWindowStyles(
    viewModel: GameViewModel,
    content: @Composable () -> Unit,
) {
    val presets by viewModel.presets.collectAsState()
    val baseStyle by viewModel.baseStyle.collectAsState()
    val panelFont by viewModel.panelFont.collectAsState()
    val panelScale by viewModel.panelScale.collectAsState()
    val panelDefaults = remember(panelFont, panelScale) { PanelDefaults(panelFont, panelScale) }
    val progressBarSettings by viewModel.progressBarSettings.collectAsState()
    val backgroundFlashes by viewModel.backgroundFlashes.collectAsState()
    val scope = rememberCoroutineScope()
    val menuActions = remember(viewModel, scope) { windowMenuActions(viewModel, scope) }
    DisposableEffect(viewModel) {
        val unregister =
            WindowSelectionRegistry.register(viewModel.windowSelectionController) { viewModel.selectedWindow.value }
        onDispose { unregister() }
    }
    CompositionLocalProvider(
        LocalBackgroundFlashes provides backgroundFlashes,
        LocalProgressBarSettings provides
            ProgressBarSettingsState(
                settings = progressBarSettings,
                saveColors = viewModel::saveProgressBarColors,
                saveFont = viewModel::saveProgressBarFont,
            ),
        LocalWindowFindController provides viewModel.windowFindController,
        LocalWindowSelectionController provides viewModel.windowSelectionController,
        LocalWindowMenuActions provides menuActions,
        LocalWindowScrollController provides viewModel.windowScrollController,
        LocalStyleMap provides presets,
        LocalBaseStyle provides baseStyle,
        LocalPanelDefaults provides panelDefaults,
        content = content,
    )
}
