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
    val update = telemetry.preferences::update
    val attachDiagnostics = { on: Boolean -> update { it.copy(attachDiagnostics = on) } }
    var preview by remember { mutableStateOf<String?>(null) }
    var localReports by remember { mutableStateOf(localTelemetryCount(telemetry.batches)) }
    var includeMetrics by remember { mutableStateOf(false) }
    val summary = rememberTextFieldState()
    WarlockDialog("Telemetry & Bug Reporting", onCloseRequest, 640.dp, 720.dp) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            Text(
                "Automatic telemetry is anonymous (\$process_person_profile: false, ephemeral per-launch session ID). Event payloads never contain your IP address, hostname, character or account names, game text, or file paths, and each event sets \$geoip_disable: true so PostHog skips location enrichment. PostHog receives your connection's IP address when events are uploaded; the project discards client IP data at ingestion so it is not stored. Categories below are off until you opt in.",
            )
            WarlockCheckboxRow(prefs.performanceMetrics, { on -> update { it.copy(performanceMetrics = on) } }, "Performance & Lag Metrics")
            WarlockCheckboxRow(prefs.interactionTiming, { on -> update { it.copy(interactionTiming = on) } }, "UI Interaction Timing")
            WarlockCheckboxRow(prefs.systemProfile, { on -> update { it.copy(systemProfile = on) } }, "System & Hardware Profile")
            WarlockCheckboxRow(prefs.attachDiagnostics, attachDiagnostics, "Auto-Attach Diagnostic Bundles")
            WarlockButton({ preview = telemetry.client.previewNextPayload() }, "Preview Next Payload")
            Text(preview ?: "Preview to see the JSON that would be sent.", Modifier.height(110.dp).verticalScroll(rememberScrollState()))
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
                Text("Local Reports: $localReports")
                WarlockOutlinedButton({ localReports = deleteLocalTelemetry(telemetry.batches) }, "Delete Local Data")
            }
            Text("Report a Bug")
            Text("Bug reports: summary saved locally and sent as entered (trim 1000 chars); avoid personal info; metrics scrubbed.")
            WarlockTextField(summary, Modifier.fillMaxWidth(), placeholder = "Summary")
            WarlockCheckboxRow(includeMetrics, { includeMetrics = it }, "Attach scrubbed performance metrics")
            val send: () -> Unit = { submitTelemetryBugReport(telemetry.client, summary.text.toString(), includeMetrics, metricsJson) }
            WarlockButton(send, "Send Bug Report", enabled = summary.text.isNotBlank())
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { WarlockOutlinedButton(onCloseRequest, "Close") }
        }
    }
}

/** Production metrics provider: latest sample, or one scrubbed sample on a fresh launch. */
internal fun telemetryMetricsJson(
    monitor: PerformanceMonitor?,
    windowCount: Int,
    tabCount: Int,
    connectedTabCount: Int,
): JsonElement? =
    monitor?.let { m ->
        val samples = m.state.value.samples
        (samples.lastOrNull() ?: m.sample(windowCount, tabCount, connectedTabCount)).toTelemetryBody()
    }

internal fun localTelemetryCount(b: TelemetryBatchRingBuffer): Int = runCatching { b.list().size }.getOrDefault(0)

internal fun deleteLocalTelemetry(b: TelemetryBatchRingBuffer): Int = runCatching { b.deleteAll() }.let { localTelemetryCount(b) }

/** Submits a bug report unless the summary is blank; metrics are attached only when requested and available. */
internal fun submitTelemetryBugReport(
    client: PostHogTelemetryClient,
    summary: String,
    includeMetrics: Boolean,
    metricsJson: () -> JsonElement?,
): Boolean =
    summary.isNotBlank().also { ok ->
        if (ok) client.submitBugReport(summary, includeMetrics, if (includeMetrics) metricsJson() else null)
    }
