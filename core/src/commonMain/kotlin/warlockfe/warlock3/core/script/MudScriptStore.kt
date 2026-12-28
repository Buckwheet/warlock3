package warlockfe.warlock3.core.script

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.Url
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.buffered
import kotlinx.io.files.FileSystem
import kotlinx.io.files.Path
import kotlinx.io.readByteArray
import kotlinx.io.readString
import kotlinx.io.writeString
import warlockfe.warlock3.core.client.MudScriptOffer
import warlockfe.warlock3.core.prefs.config.CharacterConfigStore
import warlockfe.warlock3.core.util.SharedDispatchers

/** What came of a MUD's offer of a script: the Lua to run, a reason not to, or what went wrong. */
sealed interface MudScriptLoad {
    data class Loaded(
        val script: String,
    ) : MudScriptLoad

    data class Skipped(
        val reason: String,
    ) : MudScriptLoad

    data class Failed(
        val message: String,
    ) : MudScriptLoad
}

/** Downloads a MUD's script. Separate from the store so the store can be tested without a server. */
fun interface MudScriptFetcher {
    /** The text at [url], or throws with a message worth showing the user. */
    suspend fun fetch(url: String): String
}

/**
 * Turns a MUD's offer of a script ([MudScriptOffer]) into the Lua to run, the way Mudlet keeps a
 * game's interface package: the script is downloaded once per version and kept beside the
 * character's settings, so a later login with the same version offered runs the copy on disk and
 * a new version fetches afresh. A script sent inline needs no fetching and is not kept.
 *
 * The copy on disk is one file, the version in a comment on its first line, replaced in one move
 * so that a script is never on disk under another version's number.
 *
 * What is fetched is code the MUD chose, so it is fetched only over `https`, and never from the
 * network the user's machine is on: a URL whose host is a private, link-local or otherwise
 * reserved address is refused, and so is this machine itself: loopback hosts are refused too
 * (see [unsafeHostReason]). A host name is resolved again when the connection opens (see
 * [newMudScriptHttpClient]), and every resolved address is held to the same rule, so a name that
 * later resolves to an internal address cannot slip past the URL check. Local testing can opt in
 * with `allowLoopback`, which also permits plain `http` to this machine. A URL that names a
 * Mudlet package
 * (`.mpackage`, `.zip`, `.xml`, `.trigger`) is passed over: a game that sends every client the
 * same `Client.GUI` message is offering Mudlet's interface, which is not Lua we can run.
 */
class MudScriptStore(
    private val characterConfigStore: CharacterConfigStore,
    private val fileSystem: FileSystem,
    private val allowLoopback: Boolean = false,
    private val fetcher: MudScriptFetcher,
) {
    private val logger = Logger.withTag("MudScriptStore")

    suspend fun load(
        characterId: String,
        offer: MudScriptOffer,
    ): MudScriptLoad {
        offer.script?.let { return MudScriptLoad.Loaded(it) }
        val url = offer.url ?: return MudScriptLoad.Skipped("The MUD offered a script with neither a URL nor a script in it.")
        val fileName = url.substringAfterLast('/').substringBefore('?')
        if (MUDLET_EXTENSIONS.any { fileName.endsWith(it, ignoreCase = true) }) {
            return MudScriptLoad.Skipped("The MUD offered a Mudlet package ($fileName), which is not a script we can run.")
        }
        unsafeUrlReason(url, allowLoopback)?.let { reason ->
            return MudScriptLoad.Failed("The MUD's script was not fetched from $url: $reason")
        }
        cached(characterId)?.takeIf { it.version == offer.version }?.let {
            logger.d { "Using the cached version ${offer.version} of the script for $characterId" }
            return MudScriptLoad.Loaded(it.script)
        }
        val script =
            try {
                fetcher.fetch(url)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.w(e) { "Could not fetch the MUD's script from $url" }
                return MudScriptLoad.Failed("The MUD's script could not be fetched from $url: ${e.message ?: e::class.simpleName}")
            }
        save(characterId, offer.version, script)
        return MudScriptLoad.Loaded(script)
    }

    /** The script kept on disk for the character, with the version it was fetched as. */
    fun cached(characterId: String): Cached? {
        val path = Path(characterConfigStore.directoryFor(characterId), SCRIPT_FILE)
        if (!fileSystem.exists(path)) return null
        return try {
            val text = fileSystem.source(path).buffered().use { it.readString() }
            val header = text.substringBefore('\n')
            if (!header.startsWith(VERSION_HEADER)) {
                logger.w { "The cached script for $characterId has no version line; ignoring it" }
                return null
            }
            Cached(version = header.removePrefix(VERSION_HEADER).trim(), script = text.substringAfter('\n', ""))
        } catch (e: IOException) {
            logger.w(e) { "Could not read the cached script for $characterId" }
            null
        }
    }

    private fun save(
        characterId: String,
        version: String,
        script: String,
    ) {
        val dir = characterConfigStore.directoryFor(characterId)
        val path = Path(dir, SCRIPT_FILE)
        val staging = Path(dir, "$SCRIPT_FILE.tmp")
        try {
            fileSystem.createDirectories(dir)
            fileSystem.sink(staging).buffered().use {
                // The version on one line, so it and the script are one record.
                it.writeString(VERSION_HEADER + version.replace('\n', ' ').replace('\r', ' ') + "\n")
                it.writeString(script)
            }
            fileSystem.atomicMove(staging, path)
        } catch (e: IOException) {
            // The script still runs this session; it is fetched again next time.
            logger.w(e) { "Could not keep the MUD's script for $characterId" }
        }
    }

    data class Cached(
        val version: String,
        val script: String,
    )

    companion object {
        const val SCRIPT_FILE = "mud-script.lua"
        const val VERSION_HEADER = "-- Warlock: the script the MUD sent, version "
        private val MUDLET_EXTENSIONS = listOf(".mpackage", ".zip", ".xml", ".trigger")
        private val SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")

        /** Why [url] must not be fetched, or null when it may be. */
        fun unsafeUrlReason(
            url: String,
            allowLoopback: Boolean = false,
        ): String? {
            // Ktor's parser takes anything, reading "not a url" as a path on localhost; a URL
            // says its scheme.
            if (!SCHEME.containsMatchIn(url)) return "that is not a URL"
            val parsed = runCatching { Url(url) }.getOrNull() ?: return "that is not a URL"
            val host = hostName(parsed.host)
            if (host.isEmpty()) return "the URL has no host"
            val scheme = parsed.protocol.name.lowercase()
            if (scheme != "https" && scheme != "http") return "only https URLs are fetched, since what is fetched is run"
            // The developer's own machine is only fetched from when explicitly allowed: a remote
            // MUD must not be able to run code from a local service via the offered URL.
            if (allowLoopback && isLoopback(host)) return null
            if (scheme != "https") return "only https URLs are fetched, since what is fetched is run"
            return unsafeHostReason(host)
        }

        /** Whether [host] is this machine: `localhost`, a name under it, or a loopback address. */
        fun isLoopback(host: String): Boolean {
            val name = hostName(host)
            if (isLocalhostName(name)) return true
            if (':' in name) {
                val words = ipv6Words(name) ?: return false
                if (words.sliceArray(0..6).all { it == 0 } && words[7] == 1) return true
                val embedded = embeddedIpv4Words(words) ?: return false
                return (embedded[0] shr 8) == 127
            }
            val octets = canonicalIpv4Octets(name) ?: return false
            return octets[0] == 127
        }

        /**
         * Why a fetch must not go to [host], or null when it may: a script is fetched from the
         * MUD's web site, never from this machine or the network it is on. This checks the host
         * text: a name that resolves to a private address is caught when the connection opens.
         */
        fun unsafeHostReason(host: String): String? {
            val name = hostName(host)
            if (name.isEmpty()) return "the URL has no host"
            if (isLocalhostName(name)) return "the host is a loopback address"
            if (':' in name) return unsafeIpv6Reason(name)
            return unsafeIpv4OrHostnameReason(name)
        }

        internal fun normalizeHost(host: String): String = hostName(host)

        internal fun isIpLiteral(host: String): Boolean {
            val name = hostName(host)
            return if (':' in name) ipv6Words(name) != null else canonicalIpv4Octets(name) != null
        }

        private fun hostName(host: String): String =
            host
                .trim()
                .removePrefix("[")
                .removeSuffix("]")
                .trimEnd('.')
                .lowercase()

        private fun isLocalhostName(name: String): Boolean = name == "localhost" || name.endsWith(".localhost")

        private fun unsafeIpv4OrHostnameReason(name: String): String? {
            val parts = name.split('.')
            if (!parts.all { isNumericPart(it) }) return null
            // A numeric host in any other shape is an IPv4 literal in disguise (127.1,
            // 2130706433, 0x7f000001, 0177.0.0.1): never treat those as host names.
            if (parts.size != 4 || parts.any { !it.all(Char::isDigit) || it.length > 3 || (it.length > 1 && it[0] == '0') }) {
                return "the host is a non-canonical numeric address"
            }
            val octets = parts.map { it.toInt() }
            if (octets.any { it !in 0..255 }) return "the address is malformed"
            return unsafeIpv4Reason(octets)
        }

        private fun isNumericPart(part: String): Boolean =
            part.isNotEmpty() &&
                (
                    part.all { it in '0'..'9' } ||
                        (
                            part.startsWith("0x") &&
                                part.drop(2).all { it in '0'..'9' || it in 'a'..'f' }
                        )
                )

        /** The four octets of a canonical dotted-decimal IPv4 literal, or null. */
        private fun canonicalIpv4Octets(name: String): List<Int>? {
            val parts = name.split('.')
            if (parts.size != 4) return null
            return parts.map { part ->
                if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
                if (part.length > 1 && part[0] == '0') return null
                part.toInt().takeIf { it in 0..255 } ?: return null
            }
        }

        private fun unsafeIpv4Reason(o: List<Int>): String? =
            when {
                o[0] == 127 -> "the address is a loopback address"
                o[0] == 0 -> "the address is reserved"
                o[0] == 10 || (o[0] == 172 && o[1] in 16..31) || (o[0] == 192 && o[1] == 168) -> "the address is a private address"
                o[0] == 100 && o[1] in 64..127 -> "the address is a private address"
                o[0] == 169 && o[1] == 254 -> "the address is a link-local address"
                o[0] == 192 && o[1] == 0 && o[2] == 0 -> "the address is reserved"
                o[0] == 198 && o[1] in 18..19 -> "the address is reserved"
                o[0] in 224..239 -> "the address is a multicast address"
                o[0] >= 240 -> "the address is reserved"
                else -> null
            }

        private fun unsafeIpv6Reason(name: String): String? {
            val words = ipv6Words(name) ?: return "the address is malformed"
            if (words.all { it == 0 }) return "the address is reserved"
            if (words.sliceArray(0..6).all { it == 0 } && words[7] == 1) return "the address is a loopback address"
            // IPv4-mapped (::ffff:a.b.c.d) and IPv4-translated (::ffff:0:a.b.c.d) address forms.
            if ((words.sliceArray(0..4).all { it == 0 } && words[5] == 0xffff) ||
                (words.sliceArray(0..3).all { it == 0 } && words[4] == 0xffff && words[5] == 0)
            ) {
                return "the address is an IPv4-mapped IPv6 address"
            }
            // IPv4-compatible (::a.b.c.d) and NAT64 (64:ff9b::a.b.c.d) carry an IPv4 address.
            // Public embedded addresses are legitimate (DNS64 networks use NAT64 to reach
            // IPv4-only hosts), so apply the IPv4 policy rather than refusing all of them.
            val embeddedIsZeroPrefix = words.sliceArray(0..5).all { it == 0 }
            val isNat64 = words[0] == 0x0064 && words[1] == 0xff9b && (2..5).all { words[it] == 0 }
            if (embeddedIsZeroPrefix || isNat64) {
                return unsafeIpv4Reason(ipv4FromWords(words[6], words[7]))
            }
            return when {
                (words[0] and 0xfe00) == 0xfc00 -> "the address is a private address"
                (words[0] and 0xffc0) == 0xfe80 -> "the address is a link-local address"
                (words[0] and 0xff00) == 0xff00 -> "the address is a multicast address"
                else -> null
            }
        }

        /** The words carrying an IPv4-mapped address (`::ffff:...`), or null for other forms. */
        private fun embeddedIpv4Words(words: IntArray): IntArray? =
            when {
                words.sliceArray(0..4).all { it == 0 } && words[5] == 0xffff -> intArrayOf(words[6], words[7])
                words.sliceArray(0..3).all { it == 0 } && words[4] == 0xffff && words[5] == 0 -> intArrayOf(words[6], words[7])
                else -> null
            }

        private fun ipv4FromWords(
            hi: Int,
            lo: Int,
        ): List<Int> = listOf(hi shr 8, hi and 0xff, lo shr 8, lo and 0xff)

        /** Expands an IPv6 literal to eight 16-bit words, or null when it is not well formed. */
        private fun ipv6Words(name: String): IntArray? {
            if (name.isEmpty() || '%' in name) return null
            val lastColon = name.lastIndexOf(':')
            if (lastColon < 0) return null
            val normalized =
                if ('.' in name.substring(lastColon + 1)) {
                    val tail = canonicalIpv4Octets(name.substring(lastColon + 1)) ?: return null
                    val hi = (tail[0] shl 8) or tail[1]
                    val lo = (tail[2] shl 8) or tail[3]
                    name.substring(0, lastColon + 1) + hi.toString(16) + ":" + lo.toString(16)
                } else {
                    name
                }
            val compressed = normalized.indexOf("::")
            if (compressed >= 0 && normalized.indexOf("::", compressed + 2) >= 0) return null
            val leftText: String
            val rightText: String?
            if (compressed >= 0) {
                leftText = normalized.substring(0, compressed)
                rightText = normalized.substring(compressed + 2)
            } else {
                leftText = normalized
                rightText = null
            }
            val left = parseHextets(leftText) ?: return null
            if (rightText == null) {
                return if (left.size == 8) left.toIntArray() else null
            }
            val right = parseHextets(rightText) ?: return null
            val missing = 8 - left.size - right.size
            if (missing < 1) return null
            val words = IntArray(8)
            left.forEachIndexed { index, value -> words[index] = value }
            right.forEachIndexed { index, value -> words[8 - right.size + index] = value }
            return words
        }

        private fun parseHextets(text: String): List<Int>? {
            if (text.isEmpty()) return emptyList()
            return text.split(':').map { group ->
                if (group.isEmpty() || group.length > 4) return null
                group.toIntOrNull(16) ?: return null
            }
        }
    }
}

/**
 * A client for [HttpMudScriptFetcher] that checks every address it connects to. The host name is
 * kept for TLS (SNI and certificate verification); the connection uses only an address that
 * passed [MudScriptStore.unsafeHostReason], so a host name that resolves to a private or loopback
 * address - including one that changes its answer between requests (DNS rebinding) - is refused
 * before a socket opens. If a validated address refuses the connection, the next validated
 * address is tried while the request keeps the original host name.
 */
fun newMudScriptHttpClient(
    allowLoopback: Boolean = false,
    dispatcher: CoroutineDispatcher = SharedDispatchers.network,
    resolveHost: suspend (String) -> List<String> = ::resolveHostAddresses,
): HttpClient =
    HttpClient(ValidatingAddressEngine(allowLoopback, resolveHost, dispatcher)) {
        followRedirects = false
        install(HttpTimeout) { requestTimeoutMillis = 15_000 }
    }

/**
 * An engine wrapper that resolves and validates the request host for each request, then connects
 * to the validated addresses in order until one accepts. Each address gets a CIO engine whose
 * resolver always returns that address, so [HttpRequestData.url] and the TLS server name stay the
 * original host name.
 */
@OptIn(InternalAPI::class)
private class ValidatingAddressEngine(
    private val allowLoopback: Boolean,
    private val resolveHost: suspend (String) -> List<String>,
    private val engineDispatcher: CoroutineDispatcher,
) : HttpClientEngineBase("mud-script") {
    override val config: HttpClientEngineConfig = HttpClientEngineConfig()
    override val supportedCapabilities = setOf(HttpTimeoutCapability)
    private val engines = mutableMapOf<String, HttpClientEngine>()
    private val enginesLock = Mutex()

    override suspend fun execute(data: HttpRequestData): HttpResponseData {
        val addresses = validatedAddresses(data.url.host, allowLoopback, resolveHost)
        var failure: Exception? = null
        for (address in addresses) {
            try {
                return engineFor(address).execute(data)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e
            }
        }
        throw failure ?: IOException("Could not connect to ${data.url.host}")
    }

    @Suppress("MissingUseCall") // Engines are cached in `engines` and closed in `close()`.
    private suspend fun engineFor(address: String): HttpClientEngine =
        enginesLock.withLock {
            engines.getOrPut(address) {
                CIO.create {
                    this.dispatcher = engineDispatcher
                    dnsResolver = { _ -> listOf(address) }
                }
            }
        }

    override fun close() {
        engines.values.toList().forEach { it.close() }
        engines.clear()
        super.close()
    }
}

/**
 * Resolves [host] for a script connection, refusing the host itself or any address it resolves to
 * when [MudScriptStore.unsafeHostReason] objects. Returns only canonical IP literals; the original
 * [host] stays on the request for TLS verification.
 */
private suspend fun validatedAddresses(
    host: String,
    allowLoopback: Boolean,
    resolveHost: suspend (String) -> List<String>,
): List<String> {
    val name = MudScriptStore.normalizeHost(host)
    if (name.isEmpty()) throw IOException("the URL has no host")
    // The loopback opt-in is granted to the host name, so every address that name resolves to
    // must still be loopback; a public answer must not smuggle a request off this machine.
    val loopbackOptIn = allowLoopback && MudScriptStore.isLoopback(name)
    if (!loopbackOptIn) {
        MudScriptStore.unsafeHostReason(name)?.let { throw IOException("Refusing to connect to $host: $it") }
    }
    if (MudScriptStore.isIpLiteral(name)) return listOf(name)
    val resolved = resolveHost(name).map { MudScriptStore.normalizeHost(it) }
    if (resolved.isEmpty()) throw IOException("Could not resolve $host")
    for (address in resolved) {
        if (!MudScriptStore.isIpLiteral(address)) {
            throw IOException("Refusing to connect to $host: the resolved address is malformed")
        }
        if (loopbackOptIn) {
            if (!MudScriptStore.isLoopback(address)) {
                throw IOException("Refusing to connect to $host: it resolves to $address, which is not a loopback address")
            }
        } else if (!(allowLoopback && MudScriptStore.isLoopback(address))) {
            MudScriptStore.unsafeHostReason(address)?.let {
                throw IOException("Refusing to connect to $host: it resolves to $address, which is $it")
            }
        }
    }
    return resolved
}

internal expect suspend fun resolveHostAddresses(host: String): List<String>

/**
 * Fetches a MUD's script over HTTPS, refusing anything larger than a script has any business
 * being, and not following redirects: the [httpClient] is made with redirects off, so that the
 * host checked by the store is the host connected to. It should be built with
 * [newMudScriptHttpClient], which also checks resolved addresses when opening the connection.
 */
class HttpMudScriptFetcher(
    private val httpClient: HttpClient,
) : MudScriptFetcher {
    override suspend fun fetch(url: String): String =
        httpClient.prepareGet(url).execute { response ->
            if (response.status.value in 300..399) throw IOException("HTTP ${response.status} (redirects are not followed)")
            if (!response.status.isSuccess()) throw IOException("HTTP ${response.status}")
            val length = response.contentLength()
            if (length != null && length > MAX_BYTES) throw IOException("the script is $length bytes, more than the $MAX_BYTES allowed")
            response.bodyAsChannel().readAtMost(MAX_BYTES).decodeToString()
        }

    companion object {
        const val MAX_BYTES = 1024 * 1024

        /** Reads the whole channel, or throws as soon as it has read more than [max] bytes. */
        suspend fun ByteReadChannel.readAtMost(max: Int): ByteArray {
            val chunk = ByteArray(8192)
            val out = Buffer()
            var total = 0L
            while (true) {
                val n = readAvailable(chunk, 0, chunk.size)
                if (n < 0) break
                total += n
                if (total > max) throw IOException("the script is more than the $max bytes allowed")
                out.write(chunk, 0, n)
            }
            return out.readByteArray()
        }
    }
}
