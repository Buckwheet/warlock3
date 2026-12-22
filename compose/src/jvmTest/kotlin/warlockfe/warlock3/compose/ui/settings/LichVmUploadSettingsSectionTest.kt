package warlockfe.warlock3.compose.ui.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.intui.standalone.theme.IntUiTheme
import org.jetbrains.jewel.intui.standalone.theme.default
import org.jetbrains.jewel.intui.standalone.theme.lightThemeDefinition
import org.jetbrains.jewel.ui.ComponentStyling
import warlockfe.warlock3.core.lichvm.LichVmUploadSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class LichVmUploadSettingsSectionTest {
    @Test
    fun uploadControlsAreDisabledByDefault() =
        runComposeUiTest {
            setContent {
                IntUiTheme(
                    theme = JewelTheme.lightThemeDefinition(),
                    styling = ComponentStyling.default(),
                ) {
                    LichVmUploadSettingsSection(
                        settings = LichVmUploadSettings(),
                        onUploadScriptsChange = {},
                        onUploadDatabaseChange = {},
                        onChooseScriptsDirectory = {},
                        onChooseDatabase = {},
                    )
                }
            }

            onNodeWithTag("lichVmUploadScripts").assertIsOff()
            onNodeWithTag("lichVmUploadDatabase").assertIsOff()
            onNodeWithTag("lichVmScriptsDirectory").assertIsNotEnabled()
            onNodeWithTag("lichVmDatabasePath").assertIsNotEnabled()
            onNodeWithTag("lichVmScriptsBrowse").assertIsNotEnabled()
            onNodeWithTag("lichVmDatabaseBrowse").assertIsNotEnabled()
        }

    @Test
    fun enablingScriptsDoesNotEnableDatabaseUpload() =
        runComposeUiTest {
            setContent {
                IntUiTheme(
                    theme = JewelTheme.lightThemeDefinition(),
                    styling = ComponentStyling.default(),
                ) {
                    var settings by remember { mutableStateOf(LichVmUploadSettings()) }
                    LichVmUploadSettingsSection(
                        settings = settings,
                        onUploadScriptsChange = { settings = settings.copy(uploadScripts = it) },
                        onUploadDatabaseChange = { settings = settings.copy(uploadDatabase = it) },
                        onChooseScriptsDirectory = {},
                        onChooseDatabase = {},
                    )
                }
            }

            onNodeWithTag("lichVmUploadScripts").performClick()

            onNodeWithTag("lichVmUploadScripts").assertIsOn()
            onNodeWithTag("lichVmScriptsDirectory").assertIsEnabled()
            onNodeWithTag("lichVmScriptsBrowse").assertIsEnabled()
            onNodeWithTag("lichVmUploadDatabase").assertIsOff()
            onNodeWithTag("lichVmDatabasePath").assertIsNotEnabled()
            onNodeWithTag("lichVmDatabaseBrowse").assertIsNotEnabled()
        }

    @Test
    fun pathsFollowTogglesAndClearButtonsAppearOnlyForConfiguredPaths() =
        runComposeUiTest {
            setContent {
                IntUiTheme(
                    theme = JewelTheme.lightThemeDefinition(),
                    styling = ComponentStyling.default(),
                ) {
                    var settings by remember {
                        mutableStateOf(
                            LichVmUploadSettings(
                                uploadScripts = true,
                                uploadDatabase = true,
                                scriptsDirectory = "/local/scripts",
                                databasePath = "/local/lich.db3",
                            ),
                        )
                    }
                    LichVmUploadSettingsSection(
                        settings = settings,
                        onUploadScriptsChange = { settings = settings.copy(uploadScripts = it) },
                        onUploadDatabaseChange = { settings = settings.copy(uploadDatabase = it) },
                        onChooseScriptsDirectory = {},
                        onChooseDatabase = {},
                        onClearScriptsDirectory = { settings = settings.copy(scriptsDirectory = null) },
                        onClearDatabasePath = { settings = settings.copy(databasePath = null) },
                    )
                }
            }

            onNodeWithTag("lichVmScriptsDirectory").assertTextContains("/local/scripts")
            onNodeWithTag("lichVmDatabasePath").assertTextContains("/local/lich.db3")
            onNodeWithTag("lichVmScriptsClear").assertIsEnabled().performClick()
            onNodeWithTag("lichVmDatabaseClear").assertIsEnabled().performClick()
            onNodeWithTag("lichVmScriptsClear").assertDoesNotExist()
            onNodeWithTag("lichVmDatabaseClear").assertDoesNotExist()
        }

    @Test
    fun browseCallbacksAreInvoked() =
        runComposeUiTest {
            var scriptsBrowsed = 0
            var databaseBrowsed = 0
            setContent {
                IntUiTheme(
                    theme = JewelTheme.lightThemeDefinition(),
                    styling = ComponentStyling.default(),
                ) {
                    LichVmUploadSettingsSection(
                        settings =
                            LichVmUploadSettings(
                                uploadScripts = true,
                                uploadDatabase = true,
                            ),
                        onUploadScriptsChange = {},
                        onUploadDatabaseChange = {},
                        onChooseScriptsDirectory = { scriptsBrowsed++ },
                        onChooseDatabase = { databaseBrowsed++ },
                    )
                }
            }

            onNodeWithTag("lichVmScriptsBrowse").performClick()
            onNodeWithTag("lichVmDatabaseBrowse").performClick()

            runOnIdle {
                assertEquals(1, scriptsBrowsed)
                assertEquals(1, databaseBrowsed)
            }
        }

    @Test
    fun disablingAnUploadRetainsItsConfiguredPath() =
        runComposeUiTest {
            var latest: LichVmUploadSettings? = null
            setContent {
                IntUiTheme(
                    theme = JewelTheme.lightThemeDefinition(),
                    styling = ComponentStyling.default(),
                ) {
                    var settings by remember {
                        mutableStateOf(
                            LichVmUploadSettings(
                                uploadScripts = true,
                                scriptsDirectory = "/local/scripts",
                            ),
                        )
                    }
                    latest = settings
                    LichVmUploadSettingsSection(
                        settings = settings,
                        onUploadScriptsChange = { settings = settings.copy(uploadScripts = it) },
                        onUploadDatabaseChange = { settings = settings.copy(uploadDatabase = it) },
                        onChooseScriptsDirectory = {},
                        onChooseDatabase = {},
                    )
                }
            }

            onNodeWithTag("lichVmUploadScripts").performClick()

            onNodeWithTag("lichVmUploadScripts").assertIsOff()
            onNodeWithTag("lichVmScriptsDirectory").assertIsNotEnabled()
            runOnIdle {
                assertFalse(latest!!.uploadScripts)
                assertEquals("/local/scripts", latest!!.scriptsDirectory)
                assertTrue(latest!!.scriptsDirectory != null)
            }
        }
}
