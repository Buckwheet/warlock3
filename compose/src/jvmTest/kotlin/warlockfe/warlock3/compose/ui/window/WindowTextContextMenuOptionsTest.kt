package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuData
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuDropdownProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.AnnotatedString
import warlockfe.warlock3.compose.util.SelectAllContextMenuItemKey
import warlockfe.warlock3.compose.util.WindowMenuActions
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, ExperimentalFoundationApi::class)
class WindowTextContextMenuOptionsTest {
    @AfterTest
    fun restoreContextMenuFlag() = ComposeFoundationFlags.run { isNewContextMenuEnabled = false }

    @Test
    fun filteredMenuKeepsOneCopyAndOneSelectAll() =
        runComposeUiTest {
            ComposeFoundationFlags.isNewContextMenuEnabled = true
            val provider = CapturingMenuProvider()
            setContent {
                val clipboard = LocalClipboard.current
                CompositionLocalProvider(LocalTextContextMenuDropdownProvider provides provider) {
                    Box(
                        Modifier.addTextContextMenuOptions(
                            canHide = false,
                            showSettingsDialog = {},
                            onClearClick = {},
                            onCloseClick = {},
                            selectionController = WindowSelectionController(),
                            windowName = "main",
                            actions = WindowMenuActions(copy = { _, _ -> }, selectAll = {}),
                            clipboard = clipboard,
                        ),
                    ) { SelectionContainer { BasicText("hello world") } }
                }
            }
            onNodeWithText("hello world").performMouseInput { rightClick() }
            waitForIdle()
            val keys = provider.data!!.components.map { it.key }
            assertFalse(TextContextMenuKeys.CopyKey in keys || TextContextMenuKeys.SelectAllKey in keys)
            assertTrue(SelectAllContextMenuItemKey in keys)
        }

    @Test
    fun throwingSelectionStillBuildsTheContextMenu() =
        runComposeUiTest {
            ComposeFoundationFlags.isNewContextMenuEnabled = true
            val provider = CapturingMenuProvider()
            val controller = WindowSelectionController()
            controller.register("main", ThrowingSelection)
            setContent {
                val clipboard = LocalClipboard.current
                CompositionLocalProvider(LocalTextContextMenuDropdownProvider provides provider) {
                    Box(
                        Modifier.addTextContextMenuOptions(
                            canHide = false,
                            showSettingsDialog = {},
                            onClearClick = {},
                            onCloseClick = {},
                            selectionController = controller,
                            windowName = "main",
                            actions = WindowMenuActions(copy = { _, _ -> }, selectAll = {}),
                            clipboard = clipboard,
                        ),
                    ) { SelectionContainer { BasicText("hello world") } }
                }
            }
            onNodeWithText("hello world").performMouseInput { rightClick() }
            waitForIdle()
            val keys = provider.data!!.components.map { it.key }
            assertTrue(SelectAllContextMenuItemKey in keys)
        }

    private object ThrowingSelection : WindowSelection {
        override val selectedTexts: List<AnnotatedString>
            get() = throw IllegalStateException("selection unavailable")

        override fun selectAll() = Unit
    }
}

private class CapturingMenuProvider : TextContextMenuProvider {
    var data: TextContextMenuData? = null

    override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) = run { data = dataProvider.data() }
}
