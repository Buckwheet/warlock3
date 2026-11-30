package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import warlockfe.warlock3.compose.ui.window.PanelWindowData
import warlockfe.warlock3.compose.ui.window.StreamWindowData
import warlockfe.warlock3.compose.ui.window.WindowUiState

internal data class TabStat(
    val name: String,
    val connected: Boolean,
    val windows: Int,
    val streamLines: Int,
    val maxStreamLines: Int,
    val panelObjects: Int,
) {
    internal fun toJson(): JsonObject =
        buildJsonObject {
            put("name", name)
            put("connected", connected)
            put("windows", windows)
            put("streamLines", streamLines)
            put("maxStreamLines", maxStreamLines)
            put("panelObjects", panelObjects)
        }
}

internal class TabGauges(
    registry: MetricRegistry,
) {
    @Volatile private var tabs: List<TabStat> = emptyList()

    init {
        registry.declareCapability("tabGauges", true)
        registry.jsonGauge("tabs") { JsonArray(tabs.map { it.toJson() }) }
    }

    /** Call on the UI thread. */
    fun update(stats: List<TabStat>) {
        tabs = stats
    }
}

/** Reads only public StateFlow values; call on the UI thread. */
internal fun tabStatOf(
    name: String,
    connected: Boolean,
    windows: List<WindowUiState>,
): TabStat {
    val streamLineCounts =
        windows.map {
            (it.data as? StreamWindowData)
                ?.stream
                ?.lines
                ?.value
                ?.size ?: 0
        }
    return TabStat(
        name = name,
        connected = connected,
        windows = windows.size,
        streamLines = streamLineCounts.sum(),
        maxStreamLines = streamLineCounts.maxOrNull() ?: 0,
        panelObjects =
            windows.sumOf {
                (it.data as? PanelWindowData)
                    ?.panelData
                    ?.objects
                    ?.value
                    ?.size ?: 0
            },
    )
}
