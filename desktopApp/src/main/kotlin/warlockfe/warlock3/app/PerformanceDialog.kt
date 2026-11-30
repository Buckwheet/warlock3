package warlockfe.warlock3.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.jetbrains.jewel.ui.component.Text
import warlockfe.warlock3.compose.desktop.shim.WarlockButton
import warlockfe.warlock3.compose.desktop.shim.WarlockDialog
import warlockfe.warlock3.compose.util.clipEntryOf

@Suppress("ktlint:compose:modifier-missing-check")
@Composable
internal fun PerformanceDialog(
    monitor: PerformanceMonitor,
    windowCount: Int,
    tabCount: Int,
    connectedTabCount: Int,
    logPath: String?,
    onCloseRequest: () -> Unit,
) {
    val state = monitor.state.collectAsState().value
    val clip = LocalClipboard.current
    val scope = rememberCoroutineScope()
    // No sampler of its own: the app's sampler drives refreshes, so Sample now cannot consume a CSV interval.
    // Still take one JVM reading when the dialog opens without history, so memory, GC, and threads show
    // even when profiling is off; a manual sample leaves the CSV's GC interval alone.
    LaunchedEffect(monitor) {
        val samples = monitor.state.value.samples
        if (samples.isEmpty()) {
            monitor.sample(windowCount, tabCount, connectedTabCount)
        }
    }
    val sample = state.samples.lastOrNull()
    WarlockDialog("Performance", onCloseRequest, 560.dp, 460.dp) {
        Column(Modifier.fillMaxSize(), Arrangement.spacedBy(8.dp)) {
            Text("Profiling: ${if (state.enabled) "enabled" else "disabled"}")
            // Topology and live frame metrics are independent of the periodic samples.
            Text("Windows: $windowCount  Tabs: $tabCount  Connected: $connectedTabCount")
            Text("Frame rate: ${formatDecimal(state.fps)} fps, max ${formatDecimal(state.frameMaxMs)} ms")
            if (sample != null) {
                Text("Heap: ${sample.heapUsedMb} / ${sample.heapCommittedMb} / ${sample.heapMaxMb} MB")
                Text("Non-Heap: ${sample.nonHeapUsedMb} MB")
                Text("GC: ${sample.gcCount} total, +${sample.gcDeltaCount} in ${sample.gcDeltaTimeMs} ms")
                Text("Threads: ${sample.threads}")
            }
            if (state.enabled && logPath != null) Text("CSV: $logPath")
            state.feedReports.lastOrNull()?.let { Text("Feed / Parse: ${it.lines} lines, parse max ${formatDecimal(it.maxParseMs)} ms") }
            if (state.feedStalls.isNotEmpty()) Text("Feed stalls: ${state.feedStalls.size} (last ${state.feedStalls.last().stage})")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WarlockButton({ monitor.setEnabled(!state.enabled) }, if (state.enabled) "Stop profiling" else "Start profiling")
                WarlockButton({ monitor.sample(windowCount, tabCount, connectedTabCount) }, "Sample now")
                WarlockButton({ monitor.reset() }, "Reset")
                WarlockButton({
                    monitor.captureDiagnostics()
                    Unit
                }, "Capture diagnostics")
                WarlockButton(
                    { clipEntryOf(monitor.formatReport())?.let { entry -> scope.launch { clip.setClipEntry(entry) } } },
                    "Copy report",
                )
            }
            // The readable report also carries the recent stream reports and stalls.
            Text(monitor.formatReport(), Modifier.weight(1f).verticalScroll(rememberScrollState()))
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp, Alignment.End)) {
                WarlockButton(onCloseRequest, "Close")
            }
        }
    }
}
