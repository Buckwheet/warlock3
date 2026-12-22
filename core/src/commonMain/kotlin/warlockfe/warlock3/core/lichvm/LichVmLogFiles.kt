package warlockfe.warlock3.core.lichvm

import warlockfe.warlock3.core.prefs.LichVmSettings

/**
 * Resolved runtime settings for streaming Lich log files from a MicroVM session to a local
 * directory. A blank directory disables local log files instead of falling back to the process
 * working directory.
 */
data class LichVmLogFileSettings(
    val logsDir: String = "",
) {
    val isEnabled: Boolean
        get() = logsDir.isNotBlank()

    override fun toString(): String = "LichVmLogFileSettings(logsDir=<redacted>)"
}

sealed interface LichVmLogFileResult {
    data object Written : LichVmLogFileResult

    data object Skipped : LichVmLogFileResult

    data class Rejected(
        val message: String,
    ) : LichVmLogFileResult

    data class Failed(
        val message: String,
    ) : LichVmLogFileResult
}

/** Appends remote Lich log chunks to a configured local directory. */
interface LichVmLogFileHandler {
    suspend fun write(
        settings: LichVmLogFileSettings,
        path: String,
        dataB64: String,
    ): LichVmLogFileResult

    companion object {
        /** The no-op handler for platforms without local log file support. */
        val NONE: LichVmLogFileHandler =
            object : LichVmLogFileHandler {
                override suspend fun write(
                    settings: LichVmLogFileSettings,
                    path: String,
                    dataB64: String,
                ): LichVmLogFileResult = LichVmLogFileResult.Skipped
            }
    }
}

fun LichVmSettings.toLichVmLogFileSettings(): LichVmLogFileSettings = LichVmLogFileSettings(logsDir = lichLogsDir.trim())
