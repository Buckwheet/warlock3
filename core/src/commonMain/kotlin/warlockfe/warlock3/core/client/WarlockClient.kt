package warlockfe.warlock3.core.client

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import warlockfe.warlock3.core.text.StyledString
import warlockfe.warlock3.core.window.TextStream
import warlockfe.warlock3.core.window.WindowInfo
import kotlin.time.Instant

// Clients that never launch a Lich WebUI proxy report no endpoint.
private val noWebUiUrl: StateFlow<String?> = MutableStateFlow(null)

interface WarlockClient {
    // Text events here are the main window's lines: main-stream text, and that of any stream that
    // falls back to main when its window is closed, whether or not that window is open. As in
    // Wrayth, whose matches hear an open Thoughts window (no ifClosed, so main) but never a stream
    // declared ifClosed=''.
    val eventFlow: SharedFlow<ClientEvent>

    // The completed lines of one stream (the text of one window, "main" or another, named in any
    // case), for whoever wants that window's text: the game's, and those the client writes itself
    // (print, debug, script output). Not prompts or partial lines, and not text shown while the
    // game has the parser off (raw mode, as in character creation), none of which [eventFlow]
    // carries either. A stream's lines are only gathered while something is collecting them, so
    // nobody pays for the streams nobody watches.
    fun streamLines(stream: String): Flow<ClientTextEvent>

    val roundTimeEnd: StateFlow<Long?>
    val castTimeEnd: StateFlow<Long?>
    val gameName: StateFlow<String?>
    val characterName: StateFlow<String?>
    val leftHand: StateFlow<String?>
    val rightHand: StateFlow<String?>
    val spellHand: StateFlow<String?>

    val indicators: StateFlow<Set<String>>

    // The game's id for the room the player is in (Wrayth's <nav rm>); null in a room without one.
    val roomId: StateFlow<String?>

    // What the game last said about the current room; replaced by the next room's <roommeta>.
    val roomMeta: StateFlow<RoomMeta?>

    // The last status of each creature seen in this room, by exist id; reset on moving. A creature
    // that dies or leaves stays until then, so look creatures up here from the room's objects
    // rather than listing this (as Saga does).
    val creatures: StateFlow<Map<String, CreatureStatus>>

    val lastPulse: StateFlow<PulseInfo?>

    val objectives: StateFlow<List<Objective>>

    val menuData: StateFlow<WarlockMenuData>

    val characterId: StateFlow<String?>
    val windowInfo: StateFlow<List<WindowInfo>>

    fun getCurrentTime(): Instant

    val disconnected: StateFlow<Boolean>

    // The loopback Lich WebUI endpoint announced by a proxy's stdout, if one is running.
    val webUiUrl: StateFlow<String?>
        get() = noWebUiUrl

    suspend fun connect(key: String)

    fun disconnect()

    suspend fun sendCommand(line: String): SendCommandType

    suspend fun sendCommandDirect(command: String)

    // A panel widget's command: sends [command] to the server verbatim without the normal command
    // echo, showing [echo] as the echoed text when present (Wrayth semantics).
    suspend fun sendWidgetCommand(
        command: String,
        echo: String?,
    )

    // Requests the server-driven context menu for [exist] (a menuLink/menuImage widget or a text
    // link). Returns the menu id; the response arrives via [menuData].
    fun requestMenu(
        exist: String,
        noun: String?,
    ): Int

    suspend fun print(message: StyledString)

    suspend fun debug(message: String)

    // A line the client writes to the debug stream, kept in its bounded history even while no
    // window shows it (agent startup logs, for a Debug window opened later).
    suspend fun appendDebug(message: String) {
        getStream("debug").appendLine(StyledString(message))
    }

    suspend fun scriptDebug(message: String)

    suspend fun getStream(name: String): TextStream

    fun getComponents(): Map<String, StyledString>

    fun getComponent(name: String): StyledString?

    fun setMaxTypeAhead(value: Int)

    fun close()

    /**
     * Closes the client and waits for any transport-level shutdown handshake, such as a bounded stop
     * exchange that flushes remote state. Defaults to [close].
     */
    suspend fun closeAndAwait() {
        close()
    }
}
