package warlockfe.warlock3.compose.lichvm.fixtures

import kotlinx.coroutines.CompletableDeferred

/**
 * The deterministic behavior of a [FakeLichVmAgent] connection.
 *
 * Startup events are sent after the `start` control frame and before `started`, so tests can prove
 * that logs do not count as startup completion. A [startupGate] holds `started` open without a
 * timed sleep, and [startupError] replaces `started` with an agent error.
 */
internal data class AgentScript(
    val startupEvents: List<AgentEvent> = emptyList(),
    val startupGate: CompletableDeferred<Unit>? = null,
    val startupError: String? = null,
    val runningEvents: List<AgentEvent> = emptyList(),
)

internal sealed interface AgentEvent {
    /** A UTF-8 line on the agent's log channel (binary channel 1). */
    data class Log(
        val message: String,
    ) : AgentEvent

    /** Raw bytes prefixed with [channel], as the agent sends them. */
    data class Binary(
        val channel: Int,
        val payload: ByteArray,
    ) : AgentEvent

    /** A JSON `error` control frame. */
    data class Error(
        val message: String,
    ) : AgentEvent

    /** A JSON `exit` control frame, ending the game stream without a local close. */
    data class Exit(
        val character: String? = null,
        val code: Int? = null,
    ) : AgentEvent

    /** Closes the WebSocket abruptly at this point in the script. */
    data object Close : AgentEvent
}

internal data class ReceivedBinary(
    val channel: Int,
    val payload: ByteArray,
)
