package warlockfe.warlock3.compose.ui.dashboard

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.intui.standalone.theme.IntUiTheme
import org.jetbrains.jewel.intui.standalone.theme.default
import org.jetbrains.jewel.intui.standalone.theme.lightThemeDefinition
import org.jetbrains.jewel.ui.ComponentStyling
import warlockfe.warlock3.compose.desktop.ui.dashboard.MultiLaunchRow
import warlockfe.warlock3.compose.desktop.ui.dashboard.hasTabGroup
import warlockfe.warlock3.compose.desktop.ui.dashboard.launchClearShown
import warlockfe.warlock3.compose.desktop.ui.dashboard.launchSelectedEnabled
import warlockfe.warlock3.compose.desktop.ui.dashboard.launchSelectedLabel
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.ui.dashboard.MultiLaunchTabs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MultiLaunchButtonTest {
    @Test
    fun `the launch button is enabled with one ticked connection and no busy connect`() {
        assertTrue(launchSelectedEnabled(1, busy = false, hasTabs = true))
    }

    @Test
    fun `the launch button is disabled with zero ticked`() {
        assertFalse(launchSelectedEnabled(0, busy = false, hasTabs = true))
    }

    @Test
    fun `the launch button is disabled while a connect is busy`() {
        assertFalse(launchSelectedEnabled(1, busy = true, hasTabs = true))
    }

    @Test
    fun `the launch button is disabled with no tab group`() {
        assertFalse(launchSelectedEnabled(1, busy = false, hasTabs = false))
    }

    @Test
    fun `the label counts the ticked connections`() {
        assertEquals("Launch selected (3)", launchSelectedLabel(3))
        assertEquals("Launch selected (0)", launchSelectedLabel(0))
    }

    @Test
    fun `a tab group is present when one exists`() {
        val tabs =
            object : MultiLaunchTabs {
                override fun alreadyConnected(): Set<String> = emptySet()

                override fun openTab(): GameState = error("unused")

                override fun select(tab: GameState) = Unit
            }
        assertTrue(hasTabGroup(tabs))
        assertFalse(hasTabGroup(null))
    }

    @Test
    fun `the Clear button shows with one ticked and hides with none`() {
        assertTrue(launchClearShown(1))
        assertFalse(launchClearShown(0))
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `the Clear button UI renders when a connection is ticked`() =
        runComposeUiTest {
            setContent {
                IntUiTheme(
                    theme = JewelTheme.lightThemeDefinition(),
                    styling = ComponentStyling.default(),
                ) {
                    MultiLaunchRow(
                        ticked = 1,
                        busy = false,
                        hasTabs = true,
                        onLaunch = {},
                        onClear = {},
                    )
                }
            }
            onNodeWithText("Clear").assertIsDisplayed()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `the Clear button UI is absent with no ticked connections`() =
        runComposeUiTest {
            setContent {
                IntUiTheme(
                    theme = JewelTheme.lightThemeDefinition(),
                    styling = ComponentStyling.default(),
                ) {
                    MultiLaunchRow(
                        ticked = 0,
                        busy = false,
                        hasTabs = true,
                        onLaunch = {},
                        onClear = {},
                    )
                }
            }
            assertTrue(onAllNodesWithText("Clear").fetchSemanticsNodes().isEmpty())
        }
}
