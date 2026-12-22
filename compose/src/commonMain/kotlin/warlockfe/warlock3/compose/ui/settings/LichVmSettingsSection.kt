package warlockfe.warlock3.compose.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import warlockfe.warlock3.compose.shim.WarlockButton
import warlockfe.warlock3.compose.shim.WarlockErrorText
import warlockfe.warlock3.compose.shim.WarlockSecondaryText
import warlockfe.warlock3.compose.shim.WarlockSecretField
import warlockfe.warlock3.compose.shim.WarlockText
import warlockfe.warlock3.compose.shim.WarlockTextField

/**
 * Shared Lich MicroVM configuration section: the control-plane URL and a masked API token, with a
 * save action that validates the URL. Used by the desktop and mobile general settings pages.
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
        error?.let { WarlockErrorText(it) }
        savedMessage?.let { WarlockSecondaryText(it) }
        WarlockButton(
            onClick = onSave,
            text = if (saving) "Saving..." else "Save Lich MicroVM settings",
            enabled = !saving,
        )
    }
}
