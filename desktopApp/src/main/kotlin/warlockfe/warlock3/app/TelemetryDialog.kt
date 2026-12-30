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

@Composable
internal fun TelemetryControlsContent(
    telemetry: TelemetryServices,
    modifier: Modifier = Modifier,
    metricsJson: () -> JsonElement? = { null },
) {
    val prefs by telemetry.preferences.preferences.collectAsState()
    val update = telemetry.preferences::update
    val attachDiagnostics = { on: Boolean -> update { it.copy(attachDiagnostics = on) } }
    var preview by remember { mutableStateOf<String?>(null) }
    val localReports by telemetry.batches.batchCount.collectAsState()
    var includeMetrics by remember { mutableStateOf(false) }
    val summary = rememberTextFieldState()
    Column(modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
        Text(
            "Automatic telemetry is anonymous (\$process_person_profile: false, ephemeral per-launch session ID), and every event says which app it comes from. Event payloads never include your IP address, hostname, character or account names, game text, or file paths, and each event sets \$geoip_disable: true to skip location enrichment (PostHog still receives your connection's IP during HTTPS upload). Whichever categories you enable, this computer sends at most 50 events per launch and 200 per day; a bug report you send by hand always goes out. Categories below are off until you opt in.",
        )
        WarlockCheckboxRow(prefs.performanceMetrics, { on -> update { it.copy(performanceMetrics = on) } }, "Performance & Lag Metrics")
        Text(
            "Sends session health every 15 minutes, the first of each spike kind, at most five stalls, window metrics aggregated for the whole app, and hourly summaries instead of one event per measurement.",
        )
        WarlockCheckboxRow(prefs.interactionTiming, { on -> update { it.copy(interactionTiming = on) } }, "UI Interaction Timing")
        Text("Collects interaction times and sends one hourly summary, never one event per redraw.")
        WarlockCheckboxRow(prefs.systemProfile, { on -> update { it.copy(systemProfile = on) } }, "System & Hardware Profile")
        Text("Adds your OS and renderer to events, and sends one event when the session starts and one when it ends.")
        WarlockCheckboxRow(prefs.attachDiagnostics, attachDiagnostics, "Auto-Attach Diagnostic Bundles")
        Text(
            "Diagnostic bundles are captured on this computer when telemetry alerts fire. This switch is stored but currently changes nothing.",
        )
        WarlockButton({ preview = telemetry.client.previewNextPayload() }, "Preview Next Payload")
        Text(preview ?: "Preview to see the JSON that would be sent.", Modifier.height(110.dp).verticalScroll(rememberScrollState()))
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
            Text("Local Reports: $localReports")
            WarlockOutlinedButton({ runCatching { telemetry.batches.deleteAll() } }, "Delete Local Data")
        }
        Text("Report a Bug")
        Text("Bug reports: summary saved locally and sent as entered (trim 1000 chars); avoid personal info; metrics scrubbed.")
        WarlockTextField(summary, Modifier.fillMaxWidth(), placeholder = "Summary")
        WarlockCheckboxRow(includeMetrics, { includeMetrics = it }, "Attach scrubbed performance metrics")
        val send: () -> Unit = {
            val text = summary.text.toString()
            if (text.isNotBlank()) telemetry.client.submitBugReport(text, includeMetrics, if (includeMetrics) metricsJson() else null)
        }
        WarlockButton(send, "Send Bug Report", enabled = summary.text.isNotBlank())
    }
}

@Suppress("ktlint:compose:modifier-missing-check")
@Composable
internal fun TelemetryDialog(
    telemetry: TelemetryServices,
    onCloseRequest: () -> Unit,
    host: (@Composable (content: @Composable () -> Unit) -> Unit)? = null,
    metricsJson: () -> JsonElement? = { null },
) {
    val body: @Composable () -> Unit = {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            TelemetryControlsContent(telemetry, metricsJson = metricsJson)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { WarlockOutlinedButton(onCloseRequest, "Close") }
        }
    }
    if (host != null) {
        WarlockDialog("Telemetry & Bug Reporting", onCloseRequest, 640.dp, 720.dp, host = host, content = body)
    } else {
        WarlockDialog("Telemetry & Bug Reporting", onCloseRequest, 640.dp, 720.dp, content = body)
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
