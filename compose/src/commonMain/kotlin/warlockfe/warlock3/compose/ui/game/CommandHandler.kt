package warlockfe.warlock3.compose.ui.game

import kotlinx.coroutines.flow.StateFlow
import warlockfe.warlock3.core.client.SendCommandType
import warlockfe.warlock3.core.client.WarlockClient
import warlockfe.warlock3.core.script.ScriptManager
import warlockfe.warlock3.core.text.Alias
import warlockfe.warlock3.core.text.StyledString
import warlockfe.warlock3.core.text.WarlockStyle
import warlockfe.warlock3.core.util.splitFirstWord

const val CLIENT_COMMAND_PREFIX = '/'

/** The client's own `/` commands, which always win over a character of the same name. */
private val CLIENT_COMMANDS = setOf("all", "kill", "pause", "resume", "list", "disconnect", "dc", "send")

/**
 * Where a command line goes, after the character's aliases are applied: one starting with the
 * script prefix starts a script, one starting with [CLIENT_COMMAND_PREFIX] is the client's own
 * (`/kill`, `/list`, ...), and anything else is sent to the game. Scripts send their commands
 * through here too.
 */
internal class CommandHandler(
    private val client: WarlockClient,
    private val scriptManager: ScriptManager,
    private val scripts: ScriptControl,
    private val aliases: StateFlow<List<Alias>>,
    private val scriptCommandPrefix: StateFlow<String>,
    // Null means this tab alone: a `/all` line is answered by sending the payload to this tab.
    private val broadcast: (suspend (String) -> Unit)? = null,
    // Null means no group to look for characters in: `/<name>` and `/!<name>` fall through as unknown commands.
    private val hasCharacter: ((String) -> Boolean)? = null,
    private val sendToCharacter: (suspend (name: String, command: String) -> Boolean)? = null,
    private val broadcastExceptCharacter: (suspend (name: String, command: String) -> Boolean)? = null,
) {
    private fun applyAliases(line: String): String = aliases.value.fold(line) { acc, alias -> alias.replace(acc) }

    /** Runs [line], returning what kind of command it turned out to be. */
    suspend fun handle(line: String): SendCommandType = dispatch(line, broadcastAllowed = true)

    /** Runs [line] as another tab's `/all` sent it: as [handle], except that a `/all` in it is not broadcast again. */
    suspend fun handleBroadcast(line: String): SendCommandType = dispatch(line, broadcastAllowed = false)

    private suspend fun dispatch(
        line: String,
        broadcastAllowed: Boolean,
    ): SendCommandType {
        // `/all` is read before aliases: its payload goes to each tab, which applies its own aliases once.
        val (word, payload) = line.splitFirstWord()
        if (broadcastAllowed && word == "/all") {
            client.print(StyledString(line.trim(), WarlockStyle.Command))
            if (payload.isNullOrEmpty()) {
                client.print(StyledString("Usage: /all <command>", WarlockStyle.Error))
            } else if (broadcast != null) {
                broadcast(payload)
            } else {
                handleBroadcast(payload)
            }
            return SendCommandType.ACTION
        }
        // `/<name>` and `/!<name>` reach one tab, or every tab but one, when a connected character matches.
        // A built-in command, or a word that is no character, falls through to the usual handling below.
        if (broadcastAllowed) {
            val target =
                when {
                    word.startsWith("/!") -> {
                        word.drop(2).takeIf { it.isNotEmpty() }
                    }

                    word.startsWith(CLIENT_COMMAND_PREFIX) -> {
                        word.drop(1).takeIf { it.isNotEmpty() && it.lowercase() !in CLIENT_COMMANDS }
                    }

                    else -> {
                        null
                    }
                }
            if (target != null && hasCharacter?.invoke(target) == true) {
                client.print(StyledString(line.trim(), WarlockStyle.Command))
                if (payload.isNullOrEmpty()) {
                    val prefix = if (word.startsWith("/!")) "/!" else CLIENT_COMMAND_PREFIX
                    client.print(StyledString("Usage: $prefix$target <command>", WarlockStyle.Error))
                } else if (word.startsWith("/!")) {
                    broadcastExceptCharacter?.invoke(target, payload)
                } else {
                    sendToCharacter?.invoke(target, payload)
                }
                return SendCommandType.ACTION
            }
        }
        val aliasedLine = applyAliases(line)
        val prefix = scriptCommandPrefix.value
        return if (aliasedLine.startsWith(prefix)) {
            client.print(StyledString(aliasedLine, WarlockStyle.Command))
            scriptManager.startScript(client, aliasedLine.drop(prefix.length), ::handle)
            SendCommandType.SCRIPT
        } else if (aliasedLine.startsWith(CLIENT_COMMAND_PREFIX)) {
            client.print(StyledString(aliasedLine, WarlockStyle.Command))
            handleClientCommand(aliasedLine.drop(1))
            SendCommandType.ACTION
        } else {
            client.sendCommand(aliasedLine)
            SendCommandType.COMMAND
        }
    }

    private suspend fun handleClientCommand(clientCommand: String) {
        val (command, args) = clientCommand.splitFirstWord()
        when (command) {
            "kill" -> {
                scripts.stop(scriptNames(args))
            }

            "pause" -> {
                scripts.pause(scriptNames(args))
            }

            "resume" -> {
                scripts.resume(scriptNames(args))
            }

            "list" -> {
                scripts.printRunning()
            }

            "disconnect", "dc" -> {
                client.disconnect()
            }

            "send" -> {
                client.sendCommandDirect(args ?: "")
            }

            else -> {
                client.print(StyledString("Invalid command.", WarlockStyle.Error))
            }
        }
    }

    // The names or ids after a script command, separated by spaces. Never an empty one: a script is
    // found by a prefix of its name, which an empty name is of every script.
    private fun scriptNames(args: String?): List<String> = args?.split(' ')?.filter { it.isNotEmpty() }.orEmpty()
}
