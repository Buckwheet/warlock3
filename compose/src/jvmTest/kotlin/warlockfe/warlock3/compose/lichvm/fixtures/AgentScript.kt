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
    val stopResponse: StopResponse = StopResponse.Stopped(),
    // Simulates an agent whose game session ends as soon as the client sends the game `quit`.
    val exitOnGameQuit: Boolean = false,
)

internal sealed interface StopResponse {
    /**
     * Reply with a `stopped` control frame, optionally carrying a base64 `lich.db3`. Unless
     * [echoRequestId] is false the reply echoes the client's stop request id; [requestId] is then
     * sent verbatim. [gate] holds the reply until completed.
     */
    data class Stopped(
        val lichDb3Base64: String? = null,
        val requestId: String? = null,
        val echoRequestId: Boolean = true,
        val gate: CompletableDeferred<Unit>? = null,
    ) : StopResponse

    /** Keep the connection open without acknowledging `stop`. */
    data object NoReply : StopResponse

    /** Close the connection without acknowledging `stop`. */
    data object CloseWithoutReply : StopResponse
}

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

    /** A JSON `stopped` control frame, for testing unsolicited acknowledgements. */
    data class Stopped(
        val requestId: String? = null,
        val lichDb3Base64: String? = null,
    ) : AgentEvent

    /** A JSON `log_file` control frame carrying raw appended log bytes. */
    data class LogFile(
        val character: Int = 0,
        val path: String,
        val dataB64: String,
    ) : AgentEvent

    /** Closes the WebSocket abruptly at this point in the script. */
    data object Close : AgentEvent
}

internal data class ReceivedBinary(
    val channel: Int,
    val payload: ByteArray,
)
