package warlockfe.warlock3.compose.ui.dashboard

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.intui.standalone.theme.IntUiTheme
import org.jetbrains.jewel.intui.standalone.theme.default
import org.jetbrains.jewel.intui.standalone.theme.lightThemeDefinition
import org.jetbrains.jewel.ui.ComponentStyling
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class LichVmConnectionOptionTest {
    @Test
    fun optionShowsAndTogglesTheConnectionMode() =
        runComposeUiTest {
            var checked by mutableStateOf(false)
            setContent {
                IntUiTheme(
                    theme = JewelTheme.lightThemeDefinition(),
                    styling = ComponentStyling.default(),
                ) {
                    LichVmConnectionOption(
                        checked = checked,
                        onCheckedChange = { checked = it },
                    )
                }
            }

            onNodeWithText("Connect via Lich MicroVM").assertIsDisplayed().performClick()
            runOnIdle { assertEquals(true, checked) }

            onNodeWithText("Connect via Lich MicroVM").performClick()
            runOnIdle { assertEquals(false, checked) }
        }
}
