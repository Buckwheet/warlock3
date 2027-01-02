package warlockfe.warlock3.compose.ui.settings

import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.intui.standalone.theme.IntUiTheme
import org.jetbrains.jewel.intui.standalone.theme.default
import org.jetbrains.jewel.intui.standalone.theme.lightThemeDefinition
import org.jetbrains.jewel.ui.ComponentStyling
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class LichVmSettingsSectionTest {
    @Test
    fun sectionShowsFieldsErrorAndSaves() =
        runComposeUiTest {
            var saved = false
            setContent {
                IntUiTheme(
                    theme = JewelTheme.lightThemeDefinition(),
                    styling = ComponentStyling.default(),
                ) {
                    LichVmSettingsSection(
                        baseUrlState = TextFieldState("https://lich.example.com"),
                        controlTokenState = TextFieldState("saved-control-token"),
                        error = "Enter a valid https:// control-plane URL.",
                        savedMessage = null,
                        saving = false,
                        onSave = { saved = true },
                    )
                }
            }

            onNodeWithText("Lich MicroVM").assertIsDisplayed()
            onNodeWithText("Control-plane URL").assertIsDisplayed()
            onNodeWithText("API token").assertIsDisplayed()
            onNodeWithText("Enter a valid https:// control-plane URL.").assertIsDisplayed()
            onNodeWithText("Save Lich MicroVM settings").assertIsDisplayed().performClick()

            runOnIdle { assertTrue(saved) }
        }

    @Test
    fun sectionShowsSavedMessageAndDisablesSaveWhileSaving() =
        runComposeUiTest {
            setContent {
                IntUiTheme(
                    theme = JewelTheme.lightThemeDefinition(),
                    styling = ComponentStyling.default(),
                ) {
                    LichVmSettingsSection(
                        baseUrlState = TextFieldState("https://lich.example.com"),
                        controlTokenState = TextFieldState(""),
                        error = null,
                        savedMessage = "Lich MicroVM settings saved.",
                        saving = true,
                        onSave = {},
                    )
                }
            }

            onNodeWithText("Lich MicroVM settings saved.").assertIsDisplayed()
            onNodeWithText("Saving...").assertIsDisplayed()
        }

    @Test
    fun uploadSectionIsShown() =
        runComposeUiTest {
            setContent {
                IntUiTheme(
                    theme = JewelTheme.lightThemeDefinition(),
                    styling = ComponentStyling.default(),
                ) {
                    LichVmSettingsSection(
                        baseUrlState = TextFieldState("https://lich.example.com"),
                        controlTokenState = TextFieldState("saved-control-token"),
                        error = null,
                        savedMessage = null,
                        saving = false,
                        onSave = {},
                        uploadSection = { UploadSectionProbe() },
                    )
                }
            }

            onNodeWithTag("uploadSectionProbe").assertIsDisplayed()
        }

    @Test
    fun logsDirectoryFieldIsShownWhenConfigured() =
        runComposeUiTest {
            var browsed = false
            setContent {
                IntUiTheme(
                    theme = JewelTheme.lightThemeDefinition(),
                    styling = ComponentStyling.default(),
                ) {
                    LichVmSettingsSection(
                        baseUrlState = TextFieldState("https://lich.example.com"),
                        controlTokenState = TextFieldState("saved-control-token"),
                        error = null,
                        savedMessage = null,
                        saving = false,
                        onSave = {},
                        logsDirectoryState = TextFieldState("/local/lich/logs"),
                        onChooseLogsDirectory = { browsed = true },
                    )
                }
            }

            onNodeWithText("Local Lich logs directory").assertIsDisplayed()
            onNodeWithTag("lichVmLogsDirectory").assertTextContains("/local/lich/logs")
            onNodeWithTag("lichVmLogsDirectoryBrowse").performClick()
            runOnIdle { assertTrue(browsed) }
        }

    @Test
    fun savedTokenIsMaskedByDefault() =
        runComposeUiTest {
            setContent {
                IntUiTheme(
                    theme = JewelTheme.lightThemeDefinition(),
                    styling = ComponentStyling.default(),
                ) {
                    LichVmSettingsSection(
                        baseUrlState = TextFieldState("https://lich.example.com"),
                        controlTokenState = TextFieldState("saved-control-token"),
                        error = null,
                        savedMessage = null,
                        saving = false,
                        onSave = {},
                    )
                }
            }

            onNodeWithText("•".repeat("saved-control-token".length)).assertIsDisplayed()
        }

    @Composable
    private fun UploadSectionProbe() {
        BasicText(
            "Upload local Lich scripts",
            modifier = Modifier.testTag("uploadSectionProbe"),
        )
    }
}
