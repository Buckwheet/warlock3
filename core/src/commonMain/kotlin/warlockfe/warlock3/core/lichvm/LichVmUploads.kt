package warlockfe.warlock3.core.lichvm

import warlockfe.warlock3.core.prefs.LichVmSettings

/** Inclusive bounds for what one session-start upload may copy into the MicroVM agent. */
internal object LichVmUploadLimits {
    const val MAX_SCRIPT_BYTES = 16L * 1024 * 1024
    const val MAX_SCRIPT_ENTRIES = 5_000
    const val MAX_DATABASE_BYTES = 8L * 1024 * 1024

    /** Maximum size of a remote `lich.db3` that may be synchronized back to local disk. */
    const val MAX_SYNC_DATABASE_BYTES = 32L * 1024 * 1024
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

    override fun toString(): String = "LichVmUploads(hasScripts=${scriptsTarGzB64 != null}, hasDatabase=${lichDb3B64 != null})"
}

interface LichVmUploadPreparer {
    suspend fun prepare(settings: LichVmUploadSettings): LichVmUploads

    companion object {
        /** The no-op preparer for platforms without local-file upload support. */
        val NONE: LichVmUploadPreparer =
            object : LichVmUploadPreparer {
                override suspend fun prepare(settings: LichVmUploadSettings): LichVmUploads = LichVmUploads()
            }
    }
}

class LichVmUploadException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

fun LichVmSettings.toLichVmUploadSettings(): LichVmUploadSettings =
    LichVmUploadSettings(
        uploadScripts = uploadScripts,
        uploadDatabase = uploadDatabase,
        scriptsDirectory = scriptsDirectoryOverride?.trim()?.takeIf { it.isNotEmpty() },
        databasePath = databasePathOverride?.trim()?.takeIf { it.isNotEmpty() },
    )

/**
 * Resolved runtime settings for syncing the remote `lich.db3` back to the configured local path.
 * Sync-back is enabled by default when a local `lich.db3` path is configured; a null or blank path
 * disables it instead of falling back to the process working directory.
 */
data class LichVmDb3SyncSettings(
    val enabled: Boolean = true,
    val databasePath: String? = null,
) {
    override fun toString(): String = "LichVmDb3SyncSettings(enabled=$enabled, databasePath=<redacted>)"
}

sealed interface LichVmDb3SyncResult {
    data object Written : LichVmDb3SyncResult

    data object Skipped : LichVmDb3SyncResult

    data class Rejected(
        val message: String,
    ) : LichVmDb3SyncResult

    data class Failed(
        val message: String,
    ) : LichVmDb3SyncResult
}

/** Writes a validated remote `lich.db3` payload to the configured local path. */
interface LichVmDb3SyncHandler {
    suspend fun sync(
        settings: LichVmDb3SyncSettings,
        lichDb3Base64: String,
    ): LichVmDb3SyncResult

    companion object {
        /** The no-op handler for platforms without local-file sync support. */
        val NONE: LichVmDb3SyncHandler =
            object : LichVmDb3SyncHandler {
                override suspend fun sync(
                    settings: LichVmDb3SyncSettings,
                    lichDb3Base64: String,
                ): LichVmDb3SyncResult = LichVmDb3SyncResult.Skipped
            }
    }
}

fun LichVmSettings.toLichVmDb3SyncSettings(): LichVmDb3SyncSettings {
    val path = databasePathOverride?.trim()?.takeIf { it.isNotEmpty() }
    return LichVmDb3SyncSettings(
        enabled = syncBackDb3 && path != null,
        databasePath = path,
    )
}
