package warlockfe.warlock3.compose.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import warlockfe.warlock3.compose.shim.WarlockButton
import warlockfe.warlock3.compose.shim.WarlockCheckboxRow
import warlockfe.warlock3.compose.shim.WarlockErrorText
import warlockfe.warlock3.compose.shim.WarlockOutlinedButton
import warlockfe.warlock3.compose.shim.WarlockSecondaryText
import warlockfe.warlock3.compose.shim.WarlockSecretField
import warlockfe.warlock3.compose.shim.WarlockText
import warlockfe.warlock3.compose.shim.WarlockTextField
import warlockfe.warlock3.core.lichvm.LichVmUploadSettings

/**
 * Shared Lich MicroVM configuration section: the control-plane URL and a masked API token, with a
 * save action that validates the URL. Used by the desktop and mobile general settings pages.
 * [uploadSection] optionally inserts the local-file upload controls before the save action.
 */
@Composable
fun LichVmSettingsSection(
    baseUrlState: TextFieldState,
    controlTokenState: TextFieldState,
    error: String?,
    savedMessage: String?,
    saving: Boolean,
    onSave: () -> Unit,
    modifier: Modifier = Modifier,
    showUploadSection: Boolean = true,
    uploadSection: @Composable () -> Unit = {},
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        WarlockText("Lich MicroVM")
        WarlockSecondaryText("Run Lich remotely using your configured MicroVM service.")
        WarlockText("Control-plane URL")
        WarlockTextField(
            state = baseUrlState,
            modifier = Modifier.fillMaxWidth(),
            enabled = !saving,
            placeholder = "https://lich.example.com",
        )
        WarlockText("API token")
        WarlockSecretField(
            state = controlTokenState,
            modifier = Modifier.fillMaxWidth(),
            enabled = !saving,
        )
        WarlockSecondaryText(
            "Keep this token private. It can start billable sessions and is not included in settings sync.",
        )
        if (showUploadSection) uploadSection()
        error?.let { WarlockErrorText(it) }
        savedMessage?.let { WarlockSecondaryText(it) }
        WarlockButton(
            onClick = onSave,
            text = if (saving) "Saving..." else "Save Lich MicroVM settings",
            enabled = !saving,
        )
    }
}

/**
 * Optional local-file upload controls for a Lich MicroVM session. Both uploads are off by default;
 * their path fields and buttons follow their own toggle. The paths shown are configured locations
 * only — no file contents are read or displayed here.
 */
@Composable
fun LichVmUploadSettingsSection(
    settings: LichVmUploadSettings,
    onUploadScriptsChange: (Boolean) -> Unit,
    onUploadDatabaseChange: (Boolean) -> Unit,
    onChooseScriptsDirectory: () -> Unit,
    onChooseDatabase: () -> Unit,
    modifier: Modifier = Modifier,
    onClearScriptsDirectory: () -> Unit = {},
    onClearDatabasePath: () -> Unit = {},
) {
    val scriptsDirectoryState = rememberTextFieldState(settings.scriptsDirectory.orEmpty())
    LaunchedEffect(settings.scriptsDirectory) {
        scriptsDirectoryState.setTextAndPlaceCursorAtEnd(settings.scriptsDirectory.orEmpty())
    }
    val databasePathState = rememberTextFieldState(settings.databasePath.orEmpty())
    LaunchedEffect(settings.databasePath) {
        databasePathState.setTextAndPlaceCursorAtEnd(settings.databasePath.orEmpty())
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        WarlockText("Local files")

        WarlockCheckboxRow(
            checked = settings.uploadScripts,
            onCheckedChange = onUploadScriptsChange,
            text = "Upload local Lich scripts",
            modifier = Modifier.testTag("lichVmUploadScripts"),
        )
        WarlockText("Scripts directory")
        WarlockTextField(
            state = scriptsDirectoryState,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .testTag("lichVmScriptsDirectory"),
            enabled = settings.uploadScripts,
            readOnly = true,
            placeholder = "Choose a scripts directory",
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WarlockOutlinedButton(
                onClick = onChooseScriptsDirectory,
                text = "Browse...",
                enabled = settings.uploadScripts,
                modifier = Modifier.testTag("lichVmScriptsBrowse"),
            )
            if (settings.scriptsDirectory != null) {
                WarlockOutlinedButton(
                    onClick = onClearScriptsDirectory,
                    text = "Clear",
                    enabled = settings.uploadScripts,
                    modifier = Modifier.testTag("lichVmScriptsClear"),
                )
            }
        }

        WarlockCheckboxRow(
            checked = settings.uploadDatabase,
            onCheckedChange = onUploadDatabaseChange,
            text = "Upload local Lich settings (lich.db3)",
            modifier = Modifier.testTag("lichVmUploadDatabase"),
        )
        WarlockText("Database file")
        WarlockTextField(
            state = databasePathState,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .testTag("lichVmDatabasePath"),
            enabled = settings.uploadDatabase,
            readOnly = true,
            placeholder = "Choose lich.db3",
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WarlockOutlinedButton(
                onClick = onChooseDatabase,
                text = "Browse...",
                enabled = settings.uploadDatabase,
                modifier = Modifier.testTag("lichVmDatabaseBrowse"),
            )
            if (settings.databasePath != null) {
                WarlockOutlinedButton(
                    onClick = onClearDatabasePath,
                    text = "Clear",
                    enabled = settings.uploadDatabase,
                    modifier = Modifier.testTag("lichVmDatabaseClear"),
                )
            }
        }

        WarlockSecondaryText(
            "Files are copied into the remote session when it starts. " +
                "Changes made remotely are not synchronized back.",
        )
    }
}
