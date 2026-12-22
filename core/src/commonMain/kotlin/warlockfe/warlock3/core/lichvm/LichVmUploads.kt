package warlockfe.warlock3.core.lichvm

import kotlinx.io.files.Path
import warlockfe.warlock3.core.prefs.LichVmSettings

/** Inclusive bounds for what one session-start upload may copy into the MicroVM agent. */
internal object LichVmUploadLimits {
    const val MAX_SCRIPT_BYTES = 64L * 1024 * 1024
    const val MAX_SCRIPT_ENTRIES = 5_000
    const val MAX_DATABASE_BYTES = 32L * 1024 * 1024
}

/**
 * Resolved runtime settings for the optional pre-connection upload. A null path means nothing is
 * configured for that upload; it does not fall back to the process working directory.
 */
data class LichVmUploadSettings(
    val uploadScripts: Boolean = false,
    val uploadDatabase: Boolean = false,
    val scriptsDirectory: String? = null,
    val databasePath: String? = null,
)

/**
 * Prepared payloads for one connection attempt. Either field is null when its upload is disabled,
 * missing, or empty. [toString] names only their presence so logs cannot capture file contents.
 */
class LichVmUploads(
    scriptsTarGzB64: String? = null,
    lichDb3B64: String? = null,
) {
    val scriptsTarGzB64: String? = scriptsTarGzB64?.takeIf { it.isNotEmpty() }
    val lichDb3B64: String? = lichDb3B64?.takeIf { it.isNotEmpty() }

    val hasScripts: Boolean
        get() = scriptsTarGzB64 != null

    val hasDatabase: Boolean
        get() = lichDb3B64 != null

    override fun toString(): String = "LichVmUploads(hasScripts=$hasScripts, hasDatabase=$hasDatabase)"
}

interface LichVmUploadPreparer {
    val isSupported: Boolean get() = true

    suspend fun prepare(settings: LichVmUploadSettings): LichVmUploads

    companion object {
        /** The no-op preparer for platforms without local-file upload support. */
        val NONE: LichVmUploadPreparer =
            object : LichVmUploadPreparer {
                override val isSupported: Boolean get() = false

                override suspend fun prepare(settings: LichVmUploadSettings): LichVmUploads = LichVmUploads()
            }
    }
}

class LichVmUploadException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Resolves the runtime upload settings for a connection attempt. Explicit MicroVM overrides win;
 * when [lichHome] is available, `<lichHome>/scripts` and `<lichHome>/data/lich.db3` fill the gaps.
 * A blank override or missing home yields a null path rather than a relative one, so an empty path
 * can never resolve to the process working directory.
 */
fun resolveLichVmUploadSettings(
    lichHome: String?,
    uploadScripts: Boolean,
    uploadDatabase: Boolean,
    scriptsDirectoryOverride: String?,
    databasePathOverride: String?,
): LichVmUploadSettings {
    val home = lichHome?.trim()?.takeIf { it.isNotEmpty() }?.let { Path(it) }
    return LichVmUploadSettings(
        uploadScripts = uploadScripts,
        uploadDatabase = uploadDatabase,
        scriptsDirectory =
            scriptsDirectoryOverride?.trim()?.takeIf { it.isNotEmpty() }
                ?: home?.let { Path(it, "scripts").toString() },
        databasePath =
            databasePathOverride?.trim()?.takeIf { it.isNotEmpty() }
                ?: home?.let { Path(Path(it, "data"), "lich.db3").toString() },
    )
}

fun LichVmSettings.toLichVmUploadSettings(lichHome: String? = null): LichVmUploadSettings =
    resolveLichVmUploadSettings(
        lichHome = lichHome,
        uploadScripts = uploadScripts,
        uploadDatabase = uploadDatabase,
        scriptsDirectoryOverride = scriptsDirectoryOverride,
        databasePathOverride = databasePathOverride,
    )
