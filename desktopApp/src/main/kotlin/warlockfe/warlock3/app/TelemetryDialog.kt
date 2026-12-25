package warlockfe.warlock3.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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

@Suppress("ktlint:compose:modifier-missing-check")
@Composable
internal fun TelemetryDialog(
    preferences: TelemetryPreferencesStore,
    batches: TelemetryBatchRingBuffer,
    client: PostHogTelemetryClient,
    onCloseRequest: () -> Unit,
    metricsJson: () -> JsonElement? = { null },
    host: (@Composable (content: @Composable () -> Unit) -> Unit)? = null,
) {
    val prefs by preferences.preferences.collectAsState()
    val actions = remember(preferences, batches, client) { TelemetryDialogActions(preferences, batches, client, metricsJson) }
    var preview by remember { mutableStateOf<String?>(null) }
    var localReports by remember { mutableStateOf(actions.localReportCount()) }
    var includeMetrics by remember { mutableStateOf(false) }
    val summary = rememberTextFieldState()
    val content: @Composable () -> Unit = {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "Telemetry is anonymous: every event sets \$process_person_profile: false and uses an ephemeral session ID " +
                    "regenerated each launch. Warlock never collects your IP address, hostname, character or account names, " +
                    "game text, or file paths. Everything below is off until you opt in.",
            )
            WarlockCheckboxRow(prefs.performanceMetrics, actions::setPerformanceMetrics, "Performance & Lag Metrics")
            WarlockCheckboxRow(prefs.interactionTiming, actions::setInteractionTiming, "UI Interaction Timing")
            WarlockCheckboxRow(prefs.systemProfile, actions::setSystemProfile, "System & Hardware Profile")
            WarlockCheckboxRow(prefs.attachDiagnostics, actions::setAttachDiagnostics, "Auto-Attach Diagnostic Bundles")
            WarlockButton({ preview = actions.preview() }, "Preview Next Payload")
            Box(Modifier.fillMaxWidth().height(110.dp).verticalScroll(rememberScrollState())) {
                Text(preview ?: "Select Preview Next Payload to see the JSON that would be sent.", Modifier.fillMaxWidth())
            }
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
                Text("Local Reports: $localReports")
                WarlockOutlinedButton({ localReports = actions.deleteLocalData() }, "Delete Local Data")
            }
            Text("Report a Bug")
            WarlockTextField(summary, Modifier.fillMaxWidth(), placeholder = "Summary")
            WarlockCheckboxRow(includeMetrics, { includeMetrics = it }, "Attach scrubbed performance metrics")
            WarlockButton(
                { actions.submit(summary.text.toString(), includeMetrics) },
                "Send Bug Report",
                enabled = actions.canSubmit(summary.text),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                WarlockOutlinedButton(onCloseRequest, "Close")
            }
        }
    }
    if (host != null) host(content) else WarlockDialog("Telemetry & Bug Reporting", onCloseRequest, 640.dp, 720.dp) { content() }
}

/**
 * The dialog's state changes without any Compose widgets, so the desktop test JVM (which cannot
 * load Jewel's newer class files) can drive the same production paths the dialog calls.
 */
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

    fun deleteLocalData(): Int {
        try {
            batches.deleteAll()
        } catch (_: Exception) {
        }
        return localReportCount()
    }

    fun canSubmit(summary: CharSequence): Boolean = summary.isNotBlank()

    fun submit(
        summary: String,
        includeMetrics: Boolean,
    ): Boolean {
        if (!canSubmit(summary)) return false
        client.submitBugReport(summary, includeMetrics, if (includeMetrics) metricsJson() else null)
        return true
    }
}
