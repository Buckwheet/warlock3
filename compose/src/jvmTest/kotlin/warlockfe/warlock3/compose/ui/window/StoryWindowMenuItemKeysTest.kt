package warlockfe.warlock3.compose.ui.window

import warlockfe.warlock3.compose.util.ClearContextMenuItemKey
import warlockfe.warlock3.compose.util.CloseContextMenuItemKey
import warlockfe.warlock3.compose.util.CopyContextMenuItemKey
import warlockfe.warlock3.compose.util.SelectAllContextMenuItemKey
import warlockfe.warlock3.compose.util.SettingsContextMenuItemKey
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
