package warlockfe.warlock3.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class LichVmSyncWarningHostTest {
    private val warning = "The remote Lich session disconnected before lich.db3 could be synchronized."

    @Test
    fun `shows a dialog while a window is open and dismisses through the callback`() =
        runComposeUiTest {
            var dismissals = 0
            setContent {
                LichVmSyncWarningHost(
                    warning = warning,
                    hasOpenWindows = true,
                    scripted = false,
                    onDismiss = { dismissals++ },
                    showDialog = { _, text, dismiss ->
                        BasicText("dialog:$text", Modifier.clickable { dismiss() })
                    },
                    showExitWindow = { _, text, _ -> BasicText("exit:$text") },
                )
            }
            waitForIdle()
            onNodeWithText("dialog:$warning").assertExists()
            onNodeWithText("exit:$warning").assertDoesNotExist()
            onNodeWithText("dialog:$warning").performClick()
            assertEquals(1, dismissals)
        }

    @Test
    fun `shows a standalone notice after the last window has closed`() =
        runComposeUiTest {
            var dismissals = 0
            setContent {
                LichVmSyncWarningHost(
                    warning = warning,
                    hasOpenWindows = false,
                    scripted = false,
                    onDismiss = { dismissals++ },
                    showDialog = { _, text, _ -> BasicText("dialog:$text") },
                    showExitWindow = { _, text, dismiss ->
                        BasicText("exit:$text", Modifier.clickable { dismiss() })
                    },
                )
            }
            waitForIdle()
            onNodeWithText("exit:$warning").assertExists()
            onNodeWithText("dialog:$warning").assertDoesNotExist()
            onNodeWithText("exit:$warning").performClick()
            assertEquals(1, dismissals)
        }

    @Test
    fun `shows nothing without a warning or in scripted modes`() =
        runComposeUiTest {
            setContent {
                LichVmSyncWarningHost(
                    warning = null,
                    hasOpenWindows = true,
                    scripted = false,
                    onDismiss = {},
                    showDialog = { _, text, _ -> BasicText("dialog:$text") },
                    showExitWindow = { _, text, _ -> BasicText("exit:$text") },
                )
                LichVmSyncWarningHost(
                    warning = warning,
                    hasOpenWindows = false,
                    scripted = true,
                    onDismiss = {},
                    showDialog = { _, text, _ -> BasicText("dialog:$text") },
                    showExitWindow = { _, text, _ -> BasicText("exit:$text") },
                )
            }
            waitForIdle()
            onNodeWithText("dialog:$warning").assertDoesNotExist()
            onNodeWithText("exit:$warning").assertDoesNotExist()
        }

    @Test
    fun `last window close waits for pending sync warnings before exiting`() {
        assertFalse(shouldExitApplicationOnLastWindowClose(scripted = false, pendingSyncWarnings = listOf(warning)))
        assertTrue(shouldExitApplicationOnLastWindowClose(scripted = false, pendingSyncWarnings = emptyList()))
        assertTrue(shouldExitApplicationOnLastWindowClose(scripted = true, pendingSyncWarnings = listOf(warning)))
    }
}
