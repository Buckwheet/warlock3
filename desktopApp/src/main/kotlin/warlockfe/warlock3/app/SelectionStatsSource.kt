package warlockfe.warlock3.app

import warlockfe.warlock3.compose.ui.window.WindowSelection
import warlockfe.warlock3.compose.ui.window.WindowSelectionController
import warlockfe.warlock3.compose.ui.window.WindowSelectionRegistry

internal fun selectionStatsOf(
    windowName: String,
    selection: WindowSelection,
): SelectionStats {
    val texts = selection.selectedTexts
    val serials = selection.pinnedSerials
    return SelectionStats(
        windowName = windowName,
        hasSelection = texts.isNotEmpty(),
        selectedLineCount = texts.size,
        pinnedRowCount = serials.size,
        oldestSerial = serials.minOrNull(),
        newestSerial = serials.maxOrNull(),
    )
}

/** The first registered window whose selection is reachable; null when none is, or when any read throws. */
internal fun liveSelectionStats(): SelectionStats? =
    runCatching {
        WindowSelectionRegistry.entries().firstNotNullOfOrNull { entry ->
            val name = entry.selectedWindow()
            entry.controller.selectionFor(name)?.let { selectionStatsOf(name, it) }
        }
    }.getOrNull()
