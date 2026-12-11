package warlockfe.warlock3.compose.ui.window

import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.NativeClipboard
import warlockfe.warlock3.compose.util.ClearContextMenuItemKey
import warlockfe.warlock3.compose.util.CloseContextMenuItemKey
import warlockfe.warlock3.compose.util.CopyContextMenuItemKey
import warlockfe.warlock3.compose.util.SelectAllContextMenuItemKey
import warlockfe.warlock3.compose.util.SettingsContextMenuItemKey
import warlockfe.warlock3.compose.util.WindowMenuActions
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StoryWindowMenuItemKeysTest {
    @Test
    fun copyIsOfferedWhenThereIsASelectionAndActions() {
        val keys = storyWindowMenuItemKeys(hasSelection = true, hasActions = true, canHide = true)
        assertTrue(CopyContextMenuItemKey in keys)
    }

    @Test
    fun selectAllIsOfferedWithActionsWithNoSelection() {
        val keys = storyWindowMenuItemKeys(hasSelection = false, hasActions = true, canHide = true)
        assertTrue(SelectAllContextMenuItemKey in keys)
        assertFalse(CopyContextMenuItemKey in keys)
    }

    @Test
    fun copyIsAbsentWithoutActions() {
        val keys = storyWindowMenuItemKeys(hasSelection = true, hasActions = false, canHide = true)
        assertFalse(CopyContextMenuItemKey in keys)
        assertFalse(SelectAllContextMenuItemKey in keys)
    }

    @Test
    fun copyIsAbsentWithNoSelection() {
        val keys = storyWindowMenuItemKeys(hasSelection = false, hasActions = true, canHide = true)
        assertFalse(CopyContextMenuItemKey in keys)
    }

    @Test
    fun closeIsOfferedOnlyWhenHideable() {
        assertTrue(CloseContextMenuItemKey in storyWindowMenuItemKeys(false, false, canHide = true))
        assertFalse(CloseContextMenuItemKey in storyWindowMenuItemKeys(false, false, canHide = false))
    }

    @Test
    fun settingsAndClearAlwaysPresent() {
        for (hasSelection in listOf(false, true)) {
            for (hasActions in listOf(false, true)) {
                val keys = storyWindowMenuItemKeys(hasSelection, hasActions, canHide = false)
                assertTrue(SettingsContextMenuItemKey in keys)
                assertTrue(ClearContextMenuItemKey in keys)
            }
        }
    }
}

class StoryWindowMenuItemsTest {
    private val clipboard = NoopClipboard()

    private fun recordingActions(): Pair<WindowMenuActions, BooleanArray> {
        val called = booleanArrayOf(false, false)
        val actions = WindowMenuActions(copy = { _, _ -> called[0] = true }, selectAll = { called[1] = true })
        return actions to called
    }

    @Test
    fun copyItemInvokesActionAndCloses() {
        val (actions, called) = recordingActions()
        var closed = false
        val items = storyWindowMenuItems(true, actions, "story", clipboard, true, {}, {}, {})
        val copy = items.first { it.key == CopyContextMenuItemKey }
        copy.onClick { closed = true }
        kotlin.test.assertTrue(called[0])
        kotlin.test.assertTrue(closed)
    }

    @Test
    fun selectAllItemInvokesActionAndCloses() {
        val (actions, called) = recordingActions()
        var closed = false
        val items = storyWindowMenuItems(false, actions, "story", clipboard, true, {}, {}, {})
        val selectAll = items.first { it.key == SelectAllContextMenuItemKey }
        selectAll.onClick { closed = true }
        kotlin.test.assertTrue(called[1])
        kotlin.test.assertTrue(closed)
    }

    @Test
    fun copyAndSelectAllAbsentWithoutActions() {
        val items = storyWindowMenuItems(true, null, "story", clipboard, true, {}, {}, {})
        kotlin.test.assertFalse(items.any { it.key == CopyContextMenuItemKey })
        kotlin.test.assertFalse(items.any { it.key == SelectAllContextMenuItemKey })
    }

    @Test
    fun selectAllPresentWithActionsAndNoSelection() {
        val (actions, _) = recordingActions()
        val items = storyWindowMenuItems(false, actions, "story", clipboard, true, {}, {}, {})
        kotlin.test.assertTrue(items.any { it.key == SelectAllContextMenuItemKey })
        kotlin.test.assertFalse(items.any { it.key == CopyContextMenuItemKey })
    }

    @Test
    fun closeItemInvokesCloseClickAndCloses() {
        var closed = false
        var closeClicked = false
        val items = storyWindowMenuItems(false, null, "story", clipboard, true, {}, {}, { closeClicked = true })
        val close = items.first { it.key == CloseContextMenuItemKey }
        close.onClick { closed = true }
        kotlin.test.assertTrue(closeClicked)
        kotlin.test.assertTrue(closed)
    }
}

private class NoopClipboard : Clipboard {
    override suspend fun getClipEntry(): ClipEntry? = null

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {}

    @Suppress("OVERRIDE_DEPRECATION")
    override val nativeClipboard: NativeClipboard
        get() = Any() as NativeClipboard
}
