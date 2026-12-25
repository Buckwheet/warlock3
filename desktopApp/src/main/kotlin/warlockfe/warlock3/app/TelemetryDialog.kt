package warlockfe.warlock3.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonElement
import org.jetbrains.jewel.ui.component.Text
import warlockfe.warlock3.compose.shim.WarlockButton
import warlockfe.warlock3.compose.shim.WarlockCheckboxRow
import warlockfe.warlock3.compose.shim.WarlockDialog
import warlockfe.warlock3.compose.shim.WarlockOutlinedButton
import warlockfe.warlock3.compose.shim.WarlockTextField

internal class TelemetryServices(
    val preferences: TelemetryPreferencesStore,
    val batches: TelemetryBatchRingBuffer,
    val client: PostHogTelemetryClient,
)

@Suppress("ktlint:compose:modifier-missing-check")
@Composable
internal fun TelemetryDialog(
    telemetry: TelemetryServices,
    onCloseRequest: () -> Unit,
    metricsJson: () -> JsonElement? = { null },
) {
    val prefs by telemetry.preferences.preferences.collectAsState()
    val actions = remember(telemetry) { TelemetryDialogActions(telemetry.preferences, telemetry.batches, telemetry.client, metricsJson) }
    var preview by remember { mutableStateOf<String?>(null) }
    var localReports by remember { mutableStateOf(actions.localReportCount()) }
    var includeMetrics by remember { mutableStateOf(false) }
    val summary = rememberTextFieldState()
    WarlockDialog("Telemetry & Bug Reporting", onCloseRequest, 640.dp, 720.dp) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            Text(
                "Automatic telemetry is anonymous (\$process_person_profile: false, ephemeral per-launch session ID) and never collects your IP address, hostname, character or account names, game text, or file paths. Categories below are off until you opt in.",
            )
            WarlockCheckboxRow(prefs.performanceMetrics, actions::setPerformanceMetrics, "Performance & Lag Metrics")
            WarlockCheckboxRow(prefs.interactionTiming, actions::setInteractionTiming, "UI Interaction Timing")
            WarlockCheckboxRow(prefs.systemProfile, actions::setSystemProfile, "System & Hardware Profile")
            WarlockCheckboxRow(prefs.attachDiagnostics, actions::setAttachDiagnostics, "Auto-Attach Diagnostic Bundles")
            WarlockButton({ preview = actions.preview() }, "Preview Next Payload")
            Text(preview ?: "Preview to see the JSON that would be sent.", Modifier.height(110.dp).verticalScroll(rememberScrollState()))
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
                Text("Local Reports: $localReports")
                WarlockOutlinedButton({ localReports = actions.deleteLocalData() }, "Delete Local Data")
            }
            Text("Report a Bug")
            Text("Bug reports: summary saved locally and sent as entered (trim 1000 chars); avoid personal info; metrics scrubbed.")
            WarlockTextField(summary, Modifier.fillMaxWidth(), placeholder = "Summary")
            WarlockCheckboxRow(includeMetrics, { includeMetrics = it }, "Attach scrubbed performance metrics")
            val send: () -> Unit = { actions.submit(summary.text.toString(), includeMetrics) }
            WarlockButton(send, "Send Bug Report", enabled = actions.canSubmit(summary.text))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { WarlockOutlinedButton(onCloseRequest, "Close") }
        }
    }
}

/** Drives the dialog's state without Compose so the desktop test JVM can exercise the same production paths. */
internal class TelemetryDialogActions(
    private val preferences: TelemetryPreferencesStore,
    private val batches: TelemetryBatchRingBuffer,
    private val client: PostHogTelemetryClient,
    private val metricsJson: () -> JsonElement?,
) {
    fun setPerformanceMetrics(enabled: Boolean) = preferences.update { it.copy(performanceMetrics = enabled) }

    fun setInteractionTiming(enabled: Boolean) = preferences.update { it.copy(interactionTiming = enabled) }

    fun setSystemProfile(enabled: Boolean) = preferences.update { it.copy(systemProfile = enabled) }

    fun setAttachDiagnostics(enabled: Boolean) = preferences.update { it.copy(attachDiagnostics = enabled) }

    fun preview(): String = client.previewNextPayload()

    fun localReportCount(): Int = runCatching { batches.list().size }.getOrDefault(0)

    fun deleteLocalData(): Int = runCatching { batches.deleteAll() }.let { localReportCount() }

    fun canSubmit(summary: CharSequence): Boolean = summary.isNotBlank()

    fun submit(
        summary: String,
        includeMetrics: Boolean,
    ): Boolean =
        canSubmit(summary).also { ok ->
            if (ok) client.submitBugReport(summary, includeMetrics, if (includeMetrics) metricsJson() else null)
        }
}
