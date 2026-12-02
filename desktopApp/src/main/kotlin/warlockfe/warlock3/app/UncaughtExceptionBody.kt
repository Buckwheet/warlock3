package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

internal const val UNCAUGHT_MESSAGE_MAX = 300
internal const val UNCAUGHT_STACK_MAX = 25
internal const val UNCAUGHT_CAUSE_MAX = 5

/** Counts and serials only. Holds no text, by design. */
internal data class SelectionStats(
    val windowName: String,
    val hasSelection: Boolean,
    val selectedLineCount: Int,
    val pinnedRowCount: Int,
    val oldestSerial: Long?,
    val newestSerial: Long?,
)

/**
 * The body of an `uncaught_exception` event. The message is kept raw (truncated), not passed through
 * [safeName]: that filter stops at 64 characters, so applying it would replace every message.
 */
internal fun uncaughtExceptionBody(
    throwable: Throwable,
    threadName: String,
    selectionStats: SelectionStats?,
    window: String?,
    tab: String?,
    atMs: Long,
): JsonObject =
    buildJsonObject {
        put("thread", safeName(threadName))
        put("exceptionClass", throwable.javaClass.name)
        put("message", throwable.message?.take(UNCAUGHT_MESSAGE_MAX)?.let { JsonPrimitive(it) } ?: JsonNull)
        putJsonArray("stackTop") { throwable.stackTrace.take(UNCAUGHT_STACK_MAX).forEach { add(it.toString()) } }
        putJsonArray("causeChain") {
            generateSequence(throwable.cause) { it.cause }.take(UNCAUGHT_CAUSE_MAX).forEach { cause ->
                add(
                    buildJsonObject {
                        put("class", cause.javaClass.name)
                        put("firstFrame", cause.stackTrace.firstOrNull()?.let { JsonPrimitive(it.toString()) } ?: JsonNull)
                    },
                )
            }
        }
        window?.let { put("focusedWindowName", safeName(it)) }
        tab?.let { put("activeTab", safeName(it)) }
        put("atMs", atMs)
        selectionStats?.let { put("selection", it.toJson()) }
    }

private fun SelectionStats.toJson(): JsonObject =
    buildJsonObject {
        put("windowName", safeName(windowName))
        put("hasSelection", hasSelection)
        put("selectedLineCount", selectedLineCount)
        put("pinnedRowCount", pinnedRowCount)
        put("oldestSerial", oldestSerial?.let { JsonPrimitive(it) } ?: JsonNull)
        put("newestSerial", newestSerial?.let { JsonPrimitive(it) } ?: JsonNull)
    }
