package warlockfe.warlock3.compose.ui.dashboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import warlockfe.warlock3.compose.shim.WarlockCheckboxRow
import warlockfe.warlock3.compose.shim.WarlockSecondaryText

/**
 * Shared saved-connection option for switching a play.net connection to Lich MicroVM. Shown in the
 * desktop and mobile connection editors.
 */
@Composable
fun LichVmConnectionOption(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        WarlockCheckboxRow(
            checked = checked,
            onCheckedChange = onCheckedChange,
            text = "Connect via Lich MicroVM",
        )
        WarlockSecondaryText("Starts a remote Lich session. Usage may incur charges.")
    }
}
