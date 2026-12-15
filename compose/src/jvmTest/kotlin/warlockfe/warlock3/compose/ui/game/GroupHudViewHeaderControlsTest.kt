package warlockfe.warlock3.compose.ui.game

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The header controls of [GroupHudView] are optional: each renders only when its callback is
 * supplied, and the Pin control exposes whether the window is pinned always-on-top.
 */
@OptIn(ExperimentalTestApi::class)
class GroupHudViewHeaderControlsTest {
    private fun hud(
        alwaysOnTop: Boolean = false,
        onToggleAlwaysOnTop: (() -> Unit)? = null,
        onMinimize: (() -> Unit)? = null,
        onClose: (() -> Unit)? = null,
    ): @androidx.compose.runtime.Composable () -> Unit =
        {
            GroupHudView(
                members = emptyList(),
                visibleColumns = GroupHudColumn.defaultSet,
                onToggleColumn = {},
                onSelectMember = {},
                alwaysOnTop = alwaysOnTop,
                onToggleAlwaysOnTop = onToggleAlwaysOnTop,
                onMinimize = onMinimize,
                onClose = onClose,
            )
        }

    @Test
    fun `header controls are absent when their callbacks are null`() =
        runComposeUiTest {
            setContent(hud())

            onNodeWithText("Group HUD (0)").assertIsDisplayed()
            onNodeWithContentDescription("Always on top").assertDoesNotExist()
            onNodeWithContentDescription("Minimize").assertDoesNotExist()
            onNodeWithContentDescription("Close").assertDoesNotExist()
        }

    @Test
    fun `header controls render and invoke their callbacks when provided`() =
        runComposeUiTest {
            val pinClicks = AtomicInteger()
            val minimizeClicks = AtomicInteger()
            val closeClicks = AtomicInteger()
            setContent(
                hud(
                    onToggleAlwaysOnTop = { pinClicks.incrementAndGet() },
                    onMinimize = { minimizeClicks.incrementAndGet() },
                    onClose = { closeClicks.incrementAndGet() },
                ),
            )

            onNodeWithContentDescription("Always on top").assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals(1, pinClicks.get(), "Pin should invoke onToggleAlwaysOnTop")
            assertEquals(0, minimizeClicks.get(), "Pin must not invoke onMinimize")
            assertEquals(0, closeClicks.get(), "Pin must not invoke onClose")

            onNodeWithContentDescription("Minimize").assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals(1, pinClicks.get(), "Minimize must not invoke onToggleAlwaysOnTop")
            assertEquals(1, minimizeClicks.get(), "Minimize should invoke onMinimize")
            assertEquals(0, closeClicks.get(), "Minimize must not invoke onClose")

            onNodeWithContentDescription("Close").assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals(1, pinClicks.get(), "Close must not invoke onToggleAlwaysOnTop")
            assertEquals(1, minimizeClicks.get(), "Close must not invoke onMinimize")
            assertEquals(1, closeClicks.get(), "Close should invoke onClose")
        }

    @Test
    fun `pin button reflects alwaysOnTop state`() =
        runComposeUiTest {
            var alwaysOnTop by mutableStateOf(false)
            setContent {
                GroupHudView(
                    members = emptyList(),
                    visibleColumns = GroupHudColumn.defaultSet,
                    onToggleColumn = {},
                    onSelectMember = {},
                    alwaysOnTop = alwaysOnTop,
                    onToggleAlwaysOnTop = { alwaysOnTop = !alwaysOnTop },
                )
            }

            onNodeWithContentDescription("Always on top")
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Off"))

            runOnIdle { alwaysOnTop = true }

            onNodeWithContentDescription("Always on top")
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "On"))
        }
}
