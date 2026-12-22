package warlockfe.warlock3.core.prefs

import io.ktor.http.Url

/**
 * Device-local settings for connecting through a Lich MicroVM control plane. Both values are
 * redacted from [toString] because the URL can name a private deployment and the token can start
 * billable sessions.
 */
data class LichVmSettings(
    val baseUrl: String = "",
    val controlToken: String = "",
    val uploadScripts: Boolean = false,
    val uploadDatabase: Boolean = false,
    val scriptsDirectoryOverride: String? = null,
    val databasePathOverride: String? = null,
    val syncBackDb3: Boolean = true,
    val lichLogsDir: String = "",
) {
    /** Whether both a control-plane URL and a token are present. Presence only, not URL validation. */
    val isConfigured: Boolean
        get() = baseUrl.isNotBlank() && controlToken.isNotBlank()

    /** The configured local `lich.db3` path, or null when none is set. */
    val lichDb3Path: String?
        get() = databasePathOverride?.trim()?.takeIf { it.isNotEmpty() }

    override fun toString(): String =
        "LichVmSettings(baseUrl=<redacted>, controlToken=<redacted>, " +
            "uploadScripts=$uploadScripts, uploadDatabase=$uploadDatabase, " +
            "scriptsDirectoryOverride=<redacted>, databasePathOverride=<redacted>, " +
            "syncBackDb3=$syncBackDb3, lichLogsDir=<redacted>)"
}

private val URL_SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")

/**
 * Validates [raw] as a control-plane base URL and returns its normalized form: an absolute
 * `https://` URL with a host, no embedded credentials, no query or fragment, and no trailing path
 * slash. Path prefixes are kept. Plain `http://` is accepted only for loopback hosts (local
 * development); anything else is rejected rather than corrected.
 */
fun normalizeLichVmBaseUrl(raw: String): Result<String> {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) {
        return Result.failure(IllegalArgumentException("Enter a Lich MicroVM control-plane URL."))
    }
    if (trimmed.any { it.isWhitespace() || it.isISOControl() }) {
        return Result.failure(IllegalArgumentException("Enter a valid https:// control-plane URL."))
    }
    if (!URL_SCHEME.containsMatchIn(trimmed)) {
        return Result.failure(IllegalArgumentException("Enter a valid https:// control-plane URL."))
    }
    val remainder = trimmed.substringAfter("://")
    val authority = remainder.substringBefore('/').substringBefore('?').substringBefore('#')
    if (!authorityHasHost(authority)) {
        return Result.failure(IllegalArgumentException("The control-plane URL must include a host name."))
    }
    val parsed =
        runCatching { Url(trimmed) }.getOrNull()
            ?: return Result.failure(IllegalArgumentException("Enter a valid https:// control-plane URL."))
    val scheme = parsed.protocol.name.lowercase()
    val host = parsed.host.lowercase()
    val allowedScheme =
        when (scheme) {
            "https" -> true
            "http" -> isLoopbackHost(host)
            else -> false
        }
    if (!allowedScheme) {
        return Result.failure(IllegalArgumentException("The control-plane URL must use https://."))
    }
    if (host.isBlank()) {
        return Result.failure(IllegalArgumentException("The control-plane URL must include a host name."))
    }
    if (
        parsed.user?.isNotEmpty() == true ||
        parsed.password?.isNotEmpty() == true ||
        parsed.encodedUser?.isNotEmpty() == true ||
        parsed.encodedPassword?.isNotEmpty() == true ||
        authority.contains('@')
    ) {
        return Result.failure(
            IllegalArgumentException("The control-plane URL must not include a user name or password."),
        )
    }
    if (
        parsed.encodedQuery.isNotEmpty() ||
        parsed.trailingQuery ||
        parsed.encodedFragment.isNotEmpty() ||
        trimmed.contains('?') ||
        trimmed.contains('#')
    ) {
        return Result.failure(
            IllegalArgumentException("The control-plane URL must not include a query string or fragment."),
        )
    }
    val path = parsed.encodedPath.trimEnd('/')
    val port = if (parsed.specifiedPort != 0 && parsed.specifiedPort != -1) ":${parsed.specifiedPort}" else ""
    return Result.success("$scheme://$host$port$path")
}

/**
 * Validates [settings] for saving: the URL is required to be a valid URL when present and is
 * normalized; the token is trimmed. Either value may be blank so a user can clear their settings.
 */
fun validateLichVmSettings(settings: LichVmSettings): Result<LichVmSettings> {
    val rawUrl = settings.baseUrl.trim()
    val normalizedUrl =
        if (rawUrl.isEmpty()) {
            ""
        } else {
            normalizeLichVmBaseUrl(rawUrl).getOrElse { return Result.failure(it) }
        }
    val rawLogsDir = settings.lichLogsDir.trim()
    if (rawLogsDir.isNotEmpty() && URL_SCHEME.containsMatchIn(rawLogsDir)) {
        // A platform tree/scheme URI (such as Android's content:// picker result) cannot be used
        // as a filesystem path by the local log writer.
        return Result.failure(
            IllegalArgumentException("Enter a local filesystem folder for Lich logs."),
        )
    }
    return Result.success(
        LichVmSettings(
            baseUrl = normalizedUrl,
            controlToken = settings.controlToken.trim(),
            uploadScripts = settings.uploadScripts,
            uploadDatabase = settings.uploadDatabase,
            scriptsDirectoryOverride = settings.scriptsDirectoryOverride?.trim()?.ifBlank { null },
            databasePathOverride = settings.databasePathOverride?.trim()?.ifBlank { null },
            syncBackDb3 = settings.syncBackDb3,
            lichLogsDir = rawLogsDir,
        ),
    )
}

/**
 * The deployment origin (`scheme://host:port`) of [raw], or null when it cannot be parsed. Used to
 * decide whether a saved token belongs to the deployment a new URL names.
 */
internal fun deploymentOriginOrNull(raw: String): String? {
    val trimmed = raw.trim()
    if (!URL_SCHEME.containsMatchIn(trimmed)) return null
    val authority =
        trimmed
            .substringAfter("://")
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
    if (!authorityHasHost(authority)) return null
    val parsed = runCatching { Url(trimmed) }.getOrNull() ?: return null
    val host = parsed.host.lowercase()
    if (host.isBlank()) return null
    return "${parsed.protocol.name.lowercase()}://$host:${parsed.port}"
}

private fun authorityHasHost(authority: String): Boolean {
    val hostSegment = authority.substringAfterLast('@')
    if (hostSegment.isEmpty()) return false
    if (hostSegment.startsWith("[")) {
        val closeBracket = hostSegment.indexOf(']')
        return closeBracket > 1
    }
    return hostSegment.substringBefore(':').isNotEmpty()
}

private fun isLoopbackHost(host: String): Boolean {
    val name =
        host
            .trim()
            .lowercase()
            .removePrefix("[")
            .removeSuffix("]")
    if (name == "localhost" || name.endsWith(".localhost")) return true
    if (name == "::1") return true
    val parts = name.split('.')
    if (parts.size != 4) return false
    return parts.all { part -> part.toIntOrNull()?.let { it in 0..255 } == true } &&
        parts.first().toIntOrNull() == 127
}
