package warlockfe.warlock3.compose

import co.touchlab.kermit.Logger
import io.ktor.network.selector.SelectorManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import warlockfe.warlock3.compose.ui.window.WindowRegistryFactory
import warlockfe.warlock3.core.client.WarlockClientFactory
import warlockfe.warlock3.core.client.WarlockProxy
import warlockfe.warlock3.core.client.WarlockSocket
import warlockfe.warlock3.core.client.splitCommand
import warlockfe.warlock3.core.sge.ConnectionProxySettings
import warlockfe.warlock3.core.sge.SimuGameCredentials
import warlockfe.warlock3.core.util.WarlockDirs
import warlockfe.warlock3.wrayth.network.NetworkSocket
import warlockfe.warlock3.wrayth.network.WraythClient
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Dials a Simutronics game server with the key from a login (or the command line), or plays a game
 * read from a stream, and hands what it dialed to a [GameStarter].
 */
class ConnectToGameUseCase(
    private val warlockProxyFactory: WarlockProxy.Factory,
    private val windowRegistryFactory: WindowRegistryFactory,
    private val warlockClientFactory: WarlockClientFactory,
    private val dirs: WarlockDirs,
    private val ioDispatcher: CoroutineDispatcher,
    private val networkDispatcher: CoroutineDispatcher = ioDispatcher,
    private val selectorManager: SelectorManager,
    private val onProxyHandoff: ((durationMs: Double, retryCount: Int, success: Boolean) -> Unit)? = null,
) {
    private val logger = Logger.withTag("ConnectToGameUseCase")

    /**
     * Dials the game at [credentials] (through the proxy [proxySettings] describe, if it is enabled)
     * and hands it to [starter]. With a proxy that is still starting up, keeps trying for a while.
     */
    suspend operator fun invoke(
        credentials: SimuGameCredentials,
        proxySettings: ConnectionProxySettings,
        starter: GameStarter,
    ): GameConnectResult =
        proxyLaunchGate.run(proxySettings.enabled && proxySettings.launchCommand != null) {
            connect(credentials, proxySettings, starter)
        }

    private val proxyLaunchGate = ProxyLaunchGate()

    private suspend fun connect(
        credentials: SimuGameCredentials,
        proxySettings: ConnectionProxySettings,
        starter: GameStarter,
    ): GameConnectResult {
        val handoffStart = TimeSource.Monotonic.markNow()
        var retryAttempt = 0
        var result: GameConnectResult? = null
        var proxy: WarlockProxy? = null
        try {
            return connectAttempt(
                credentials,
                proxySettings,
                starter,
                onProxy = { proxy = it },
                onResult = { result = it },
            ) { retryAttempt = it }
        } finally {
            if (result == null) proxy?.close()
            if (proxySettings.enabled) {
                onProxyHandoff?.invoke(
                    handoffStart.elapsedNow().inWholeMicroseconds / 1000.0,
                    retryAttempt,
                    result == GameConnectResult.Started,
                )
            }
        }
    }

    private suspend fun connectAttempt(
        credentials: SimuGameCredentials,
        proxySettings: ConnectionProxySettings,
        starter: GameStarter,
        onProxy: (WarlockProxy) -> Unit,
        onResult: (GameConnectResult) -> Unit,
        onRetry: (Int) -> Unit,
    ): GameConnectResult =
        withContext(networkDispatcher) {
            val target: SimuGameCredentials
            val proxy: WarlockProxy?
            if (proxySettings.enabled) {
                val substitutions =
                    mapOf(
                        "{home}" to dirs.homeDir,
                        "{host}" to credentials.host,
                        "{port}" to credentials.port.toString(),
                    )
                val proxyCommand =
                    proxySettings.launchCommand?.let {
                        formatProxyLaunchCommand(
                            template = it,
                            home = dirs.homeDir,
                            host = credentials.host,
                            port = credentials.port,
                            disableGtk = proxySettings.disableGtk,
                        )
                    }
                target =
                    credentials.copy(
                        host = proxySettings.host?.substitute(substitutions) ?: "localhost",
                        port = proxySettings.port?.substitute(substitutions)?.toIntOrNull() ?: credentials.port,
                    )
                proxy =
                    proxyCommand?.let {
                        logger.d { "Launching proxy command: ${it.joinToString(" ")}" }
                        withContext(ioDispatcher) { warlockProxyFactory.create(it).also(onProxy) }
                    }
            } else {
                target = credentials
                proxy = null
            }
            val address = "${target.host}:${target.port}"
            val deadline = TimeSource.Monotonic.markNow() + 30.seconds
            var result: GameConnectResult? = null
            var retryAttempt = 0
            try {
                while (result == null) {
                    val socket = NetworkSocket(networkDispatcher, selectorManager)
                    val attempt =
                        dialAndStart(
                            windowRegistryFactory = windowRegistryFactory,
                            dial = { socket.connect(target.host, target.port) },
                            closeSocket = { if (!socket.isClosed) socket.close() },
                            createClient = { windowRegistry ->
                                warlockClientFactory
                                    .createClient(windowRegistry = windowRegistry, socket = socket)
                                    .also { client -> proxy?.let { (client as WraythClient).setProxy(it) } }
                            },
                            key = target.key,
                            // Reuse the same credentials (and key) on reconnect. That launches a new
                            // proxy, so this one goes first: it would hold the port the new one wants,
                            // and the old client it belongs to closes it soon anyway.
                            reconnect = {
                                proxy?.close()
                                invoke(credentials, proxySettings, starter)
                            },
                            starter = starter,
                        )
                    result =
                        when {
                            // Only a proxy still starting up is worth another try, and only one that
                            // refused us: one that let us in is up.
                            attempt !is StartAttempt.DialFailed || proxy == null -> {
                                attempt.toResult(address)
                            }

                            !proxy.isAlive -> {
                                GameConnectResult.Failure("Proxy process terminated before connecting")
                            }

                            deadline.hasPassedNow() -> {
                                GameConnectResult.Failure("Timed out waiting for proxy to accept connection")
                            }

                            else -> {
                                delay(nextProxyRetryDelayMs(retryAttempt).milliseconds)
                                retryAttempt += 1
                                onRetry(retryAttempt)
                                null
                            }
                        }
                }
                result.also(onResult)
            } finally {
                // A started game's client owns the proxy, and closes it with itself. Otherwise (a
                // failure, or the user gave up waiting) nothing else ever will.
                if (result != null && result != GameConnectResult.Started) proxy?.close()
            }
        }

    /**
     * Plays a game read from the socket [open] returns (a log being replayed, or stdin) instead of
     * from a server, handing it to [starter]. There is no key to send and nothing to reconnect to.
     * [open] runs on the IO dispatcher, since opening a file blocks.
     */
    suspend fun connectStream(
        open: () -> WarlockSocket,
        starter: GameStarter,
    ): GameConnectResult =
        withContext(ioDispatcher) {
            var socket: WarlockSocket? = null
            val attempt =
                dialAndStart(
                    windowRegistryFactory = windowRegistryFactory,
                    dial = { socket = open() },
                    closeSocket = { socket?.let { if (!it.isClosed) it.close() } },
                    createClient = { windowRegistry ->
                        warlockClientFactory.createClient(windowRegistry = windowRegistry, socket = checkNotNull(socket))
                    },
                    key = "",
                    reconnect = null,
                    starter = starter,
                )
            when (attempt) {
                StartAttempt.Started -> GameConnectResult.Started
                is StartAttempt.DialFailed -> GameConnectResult.Failure("Could not open the stream: ${attempt.cause.reason}")
                is StartAttempt.StartFailed -> GameConnectResult.Failure("The stream didn't play: ${attempt.cause.reason}")
            }
        }
}

private val RUBY_EXECUTABLE_SUFFIXES = listOf("ruby", "ruby.exe", "rubyw", "rubyw.exe")

/**
 * Builds the proxy launch argv from [template]: tokenizes it, then substitutes `{home}`, `{host}`
 * and `{port}` inside each token, and appends `--no-gtk` when [disableGtk] is set unless the
 * command already disables its GUI. When a [gtkShimPath] is supplied and the command launches a
 * Ruby interpreter, `-r <shim>` is inserted right after the interpreter so Lich loads the
 * GTK-to-WebUI shim.
 *
 * @throws IllegalArgumentException when [host] is not a valid hostname or IP address, or [port]
 *   is outside 1..65535.
 */
internal fun formatProxyLaunchCommand(
    template: String,
    home: String,
    host: String,
    port: Int,
    disableGtk: Boolean,
    gtkShimPath: String? = null,
): List<String> {
    validateProxyHost(host)
    require(port in 1..65535) { "Proxy port must be between 1 and 65535: $port" }
    val substitutions =
        mapOf(
            "{home}" to home,
            "{host}" to host,
            "{port}" to port.toString(),
        )
    val argv =
        splitCommand(template)
            .map { token -> token.substitute(substitutions) }
            .toMutableList()
    if (!disableGtk) return argv
    if (!gtkShimPath.isNullOrBlank() && isRubyExecutable(argv.firstOrNull())) {
        argv.addAll(1, listOf("-r", gtkShimPath))
    }
    if (argv.none { isNoGuiFlag(it) }) argv.add("--no-gtk")
    return argv
}

private fun isRubyExecutable(token: String?): Boolean {
    if (token == null) return false
    val executable = token.lowercase()
    return RUBY_EXECUTABLE_SUFFIXES.any { executable.endsWith(it) }
}

private fun isNoGuiFlag(token: String): Boolean = token.equals("--no-gtk", ignoreCase = true) || token.equals("--no-gui", ignoreCase = true)

private const val MAX_HOST_LENGTH = 253

private fun validateProxyHost(host: String) {
    require(host.isNotBlank()) { "Proxy host must not be blank" }
    require(host.removeSuffix(".").length <= MAX_HOST_LENGTH) { "Proxy host is too long" }
    require(!host.startsWith("-")) { "Proxy host must not start with '-'" }
    require(host.none { it.isWhitespace() || it.code < 0x20 || it.code in 0x7f..0x9f }) {
        "Proxy host contains whitespace or control characters"
    }
    when {
        ':' in host -> {
            require(isIpv6(host)) { "Proxy host is not a valid IPv6 address: $host" }
        }

        '.' in host && host.all { it.isAsciiDigit() || it == '.' } -> {
            require(isIpv4(host)) { "Proxy host is not a valid IPv4 address: $host" }
        }

        else -> {
            require(isHostname(host)) { "Proxy host is not a valid hostname: $host" }
        }
    }
}

private fun isHostname(host: String): Boolean =
    host.removeSuffix(".").split('.').all { label ->
        label.isNotEmpty() &&
            label.length <= 63 &&
            label.first().isAsciiAlphaNumeric() &&
            label.last().isAsciiAlphaNumeric() &&
            label.all { it.isAsciiAlphaNumeric() || it == '-' }
    }

private fun isIpv4(host: String): Boolean {
    val parts = host.split('.')
    if (parts.size != 4) return false
    return parts.all { part ->
        part.isNotEmpty() &&
            part.length <= 3 &&
            part.all { it.isAsciiDigit() } &&
            (part.length == 1 || part[0] != '0') &&
            (part.toIntOrNull() ?: -1) in 0..255
    }
}

private fun isIpv6(host: String): Boolean {
    if (host.length !in 2..45 || ':' !in host) return false
    if (!host.all { it.isHexDigit() || it == ':' || it == '.' }) return false
    val compressionIndex = host.indexOf("::")
    if (compressionIndex >= 0 && host.indexOf("::", compressionIndex + 2) >= 0) return false
    val parts =
        if (compressionIndex >= 0) {
            listOf(host.substring(0, compressionIndex), host.substring(compressionIndex + 2))
        } else {
            listOf(host)
        }
    val groups = mutableListOf<String>()
    for (part in parts) {
        if (part.isEmpty()) continue
        val partGroups = part.split(':')
        if (partGroups.any { it.isEmpty() }) return false
        groups += partGroups
    }
    // An IPv4 component must be the final component of the original address, so `192.0.2.1::`
    // is rejected even though the compression suffix leaves it as the last parsed group.
    val hasIpv4Tail = '.' in host.substringAfterLast(':')
    if (hasIpv4Tail && !isIpv4(groups.last())) return false
    val prefixGroups = if (hasIpv4Tail) groups.dropLast(1) else groups
    if (prefixGroups.any { it.length > 4 || !it.all { char -> char.isHexDigit() } }) return false
    val groupCount = prefixGroups.size + if (hasIpv4Tail) 2 else 0
    return if (compressionIndex >= 0) groupCount < 8 else groupCount == 8
}

private fun Char.isAsciiAlphaNumeric(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || isAsciiDigit()

private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'

private fun Char.isHexDigit(): Boolean = isAsciiDigit() || this in 'a'..'f' || this in 'A'..'F'

private fun String.substitute(substitutions: Map<String, String>): String {
    var result = this
    substitutions.forEach { (key, value) ->
        result = result.replace(key, value)
    }
    return result
}

/**
 * Delay before the next attempt to dial a proxy that is still starting up. [attempt] is
 * 0-based, so the first retry waits 50ms and later retries back off up to 500ms.
 */
internal fun nextProxyRetryDelayMs(attempt: Int): Long =
    when {
        attempt <= 0 -> 50L
        attempt == 1 -> 100L
        attempt == 2 -> 200L
        attempt == 3 -> 400L
        else -> 500L
    }

// Lich accepts one client on a shared local port. Keep process creation and the
// socket handoff together so a sibling tab cannot claim this launch's listener.
internal class ProxyLaunchGate {
    private val mutex = Mutex()

    suspend fun <T> run(
        launching: Boolean,
        action: suspend () -> T,
    ): T = if (launching) mutex.withLock { action() } else action()
}
