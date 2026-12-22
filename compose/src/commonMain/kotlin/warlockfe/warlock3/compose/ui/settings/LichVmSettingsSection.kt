package warlockfe.warlock3.compose.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
    logsDirectoryState: TextFieldState? = null,
    onChooseLogsDirectory: (() -> Unit)? = null,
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
        if (logsDirectoryState != null) {
            WarlockText("Local Lich logs directory")
            WarlockTextField(
                state = logsDirectoryState,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .testTag("lichVmLogsDirectory"),
                enabled = !saving,
                placeholder = "Choose a local Lich logs directory",
            )
            if (onChooseLogsDirectory != null) {
                WarlockOutlinedButton(
                    onClick = onChooseLogsDirectory,
                    text = "Browse...",
                    enabled = !saving,
                    modifier = Modifier.testTag("lichVmLogsDirectoryBrowse"),
                )
            }
            WarlockSecondaryText(
                "Save .log, .xml, and .gz files created by Lich scripts to this local folder.",
            )
        }
        uploadSection()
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
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        WarlockText("Local files")

        LichVmUploadTargetControl(
            checked = settings.uploadScripts,
            onCheckedChange = onUploadScriptsChange,
            checkboxLabel = "Upload local Lich scripts",
            checkboxTag = "lichVmUploadScripts",
            fieldLabel = "Scripts directory",
            path = settings.scriptsDirectory,
            placeholder = "Choose a scripts directory",
            fieldTag = "lichVmScriptsDirectory",
            browseTag = "lichVmScriptsBrowse",
            onBrowse = onChooseScriptsDirectory,
        )

        LichVmUploadTargetControl(
            checked = settings.uploadDatabase,
            onCheckedChange = onUploadDatabaseChange,
            checkboxLabel = "Upload local Lich settings (lich.db3)",
            checkboxTag = "lichVmUploadDatabase",
            fieldLabel = "Database file",
            path = settings.databasePath,
            placeholder = "Choose lich.db3",
            fieldTag = "lichVmDatabasePath",
            browseTag = "lichVmDatabaseBrowse",
            onBrowse = onChooseDatabase,
        )

        WarlockSecondaryText(
            "Files are copied into the remote session when it starts. " +
                "Changes made remotely are not synchronized back.",
        )
    }
}

@Composable
private fun LichVmUploadTargetControl(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    checkboxLabel: String,
    checkboxTag: String,
    fieldLabel: String,
    path: String?,
    placeholder: String,
    fieldTag: String,
    browseTag: String,
    onBrowse: () -> Unit,
) {
    val pathState = rememberTextFieldState(path.orEmpty())
    LaunchedEffect(path) {
        pathState.setTextAndPlaceCursorAtEnd(path.orEmpty())
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        WarlockCheckboxRow(
            checked = checked,
            onCheckedChange = onCheckedChange,
            text = checkboxLabel,
            modifier = Modifier.testTag(checkboxTag),
        )
        WarlockText(fieldLabel)
        WarlockTextField(
            state = pathState,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .testTag(fieldTag),
            enabled = checked,
            readOnly = true,
            placeholder = placeholder,
        )
        WarlockOutlinedButton(
            onClick = onBrowse,
            text = "Browse...",
            enabled = checked,
            modifier = Modifier.testTag(browseTag),
        )
    }
}
