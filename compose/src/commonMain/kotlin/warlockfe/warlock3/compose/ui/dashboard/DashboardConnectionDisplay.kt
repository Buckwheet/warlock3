package warlockfe.warlock3.compose.ui.dashboard

import androidx.compose.ui.graphics.Color
import warlockfe.warlock3.core.sge.ConnectionProtocol
import warlockfe.warlock3.core.sge.StoredConnection

// EAccess game codes the user can discover characters for via MUD Mobile. Shared by the desktop and
// mobile add-character dialogs.
internal val MUD_MOBILE_GAME_CODES = listOf("DR", "DRX", "DRF", "DRT", "GS3", "GSX", "GSF", "GST")

// Accent reserved for MUD Mobile, paired with a text cue (never color alone). Shared by the desktop
// and mobile dashboards so the marker stays identical on both.
internal val MudMobileAccent = Color(0xFF34D399)

/**
 * Secondary line for a saved connection: the game code plus context, joined by a middle dot
 * (e.g. "DR (dot) MUD Mobile" or "DR (dot) Lich proxy"). Null when there is nothing to show. Shared
 * by both clients so the desktop and mobile connection rows stay in sync.
 */
internal fun connectionSubline(connection: StoredConnection): String? {
    connection.telnetAddress?.let { address ->
        val port = if (address.tls) "${address.port} (TLS)" else address.port.toString()
        return "${address.host}:$port \u00b7 Telnet"
    }
    val context =
        when {
            connection.lichVm -> "Lich MicroVM"
            connection.mudMobile -> "MUD Mobile"
            connection.proxySettings.enabled -> "Lich proxy"
            else -> null
        }
    val parts = listOfNotNull(connection.code.ifBlank { null }, context)
    return parts.joinToString(" \u00b7 ").ifBlank { null }
}

/**
 * Why [connection] cannot use its selected connection mode, or null when the modes are valid.
 * Lich MicroVM, MUD Mobile, the Lich proxy and telnet are mutually exclusive: a hand-edited or
 * imported connection with conflicting flags is refused before any network attempt.
 */
internal fun connectionModeConflict(connection: StoredConnection): String? =
    when {
        connection.lichVm && connection.protocol == ConnectionProtocol.TELNET -> {
            "Lich MicroVM is not available for telnet connections. Choose a different connection settings."
        }

        connection.lichVm && connection.mudMobile -> {
            "This connection is set to use both MUD Mobile and Lich MicroVM. Choose one in connection settings."
        }

        connection.lichVm && connection.proxySettings.enabled -> {
            "This connection is set to use both a Lich proxy and Lich MicroVM. " +
                "Disable one in connection settings."
        }

        else -> {
            null
        }
    }

/**
 * Whether logging in needs a password we do not have. A play.net login (direct or through MUD
 * Mobile) cannot proceed without the account password, so the dashboard asks for one first; a
 * telnet MUD does its own asking, in the game window.
 */
internal fun StoredConnection.needsPasswordPrompt(): Boolean = protocol != ConnectionProtocol.TELNET && password.isNullOrBlank()

internal val StoredConnection.isTelnet: Boolean
    get() = protocol == ConnectionProtocol.TELNET

/** Whether a saved row offers the multi-launch checkbox: a play.net connection, not MUD Mobile, Lich VM or telnet. */
internal fun showsMultiLaunchCheckbox(connection: StoredConnection): Boolean =
    !connection.mudMobile && !connection.lichVm && !connection.isTelnet

/** Largest group a single Lich MicroVM session accepts (agent protocol maxChars). */
internal const val MAX_MICROVM_GROUP_SIZE: Int = 12

/**
 * Whether [connection] can be assigned to a saved MicroVM group: a play.net (SGE) connection.
 * Telnet MUDs and MUD Mobile characters cannot run through a Lich MicroVM.
 */
internal fun canJoinMicroVmGroup(connection: StoredConnection): Boolean = !connection.mudMobile && !connection.isTelnet

/** What the telnet connection dialog collects, on desktop and mobile alike. */
data class TelnetConnectionForm(
    val name: String,
    val host: String,
    val port: Int,
    val tls: Boolean,
    val character: String,
    val windowTitle: String?,
    // Whether to run the script the MUD offers over GMCP, if it offers one.
    val acceptScripts: Boolean,
)

/**
 * The form's fields checked, with the trimmed form or the first thing wrong with it. Shared so both
 * dialogs refuse the same input for the same reasons.
 */
internal fun validateTelnetForm(
    name: String,
    host: String,
    port: String,
    tls: Boolean,
    character: String,
    windowTitle: String,
    acceptScripts: Boolean,
): Result<TelnetConnectionForm> {
    val trimmedHost = host.trim()
    if (trimmedHost.isEmpty()) return Result.failure(IllegalArgumentException("Enter the server's host name."))
    val portNumber =
        port.trim().toIntOrNull()?.takeIf { it in 1..65535 }
            ?: return Result.failure(IllegalArgumentException("Enter a port between 1 and 65535."))
    val trimmedCharacter = character.trim()
    if (trimmedCharacter.isEmpty()) {
        return Result.failure(IllegalArgumentException("Enter your character's name; settings are saved per character."))
    }
    return Result.success(
        TelnetConnectionForm(
            name = name.trim().ifEmpty { "$trimmedCharacter @ $trimmedHost" },
            host = trimmedHost,
            port = portNumber,
            tls = tls,
            character = trimmedCharacter,
            windowTitle = windowTitle.trim().ifBlank { null },
            acceptScripts = acceptScripts,
        ),
    )
}
