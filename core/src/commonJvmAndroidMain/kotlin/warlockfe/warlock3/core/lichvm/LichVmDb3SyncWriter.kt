package warlockfe.warlock3.core.lichvm

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import warlockfe.warlock3.core.util.SharedDispatchers
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Base64

/**
 * JVM/Android `lich.db3` sync-back writer. The remote payload is fully validated (strict standard
 * Base64, the 32 MiB service limit and the SQLite header) before anything on disk is touched.
 * Writes go to a temporary file beside the target and replace it atomically; an existing target is
 * first copied to `<target>.bak`. Any failure leaves the existing local file unchanged.
 */
class LichVmDb3SyncWriter internal constructor(
    private val ioDispatcher: CoroutineDispatcher,
    private val moveAtomic: (source: Path, destination: Path) -> Unit,
) : LichVmDb3SyncHandler {
    constructor(ioDispatcher: CoroutineDispatcher = SharedDispatchers.blockingIo) : this(ioDispatcher, ::moveAtomicFile)

    override suspend fun sync(
        settings: LichVmDb3SyncSettings,
        lichDb3Base64: String,
    ): LichVmDb3SyncResult {
        if (!settings.enabled) return LichVmDb3SyncResult.Skipped
        val path =
            settings.databasePath?.trim()?.takeIf { it.isNotEmpty() }
                ?: return LichVmDb3SyncResult.Skipped

        val bytes =
            when (val validation = validatePayload(lichDb3Base64)) {
                is PayloadValidation.Valid -> validation.bytes
                is PayloadValidation.Invalid -> return LichVmDb3SyncResult.Rejected(validation.message)
            }

        val target =
            try {
                Paths.get(path).toAbsolutePath().normalize()
            } catch (_: InvalidPathException) {
                return LichVmDb3SyncResult.Rejected("the configured lich.db3 path is invalid")
            } catch (_: SecurityException) {
                return LichVmDb3SyncResult.Failed("permission denied while resolving the lich.db3 path")
            }

        val mutex = lockFor(target)
        return mutex.withLock {
            withContext(ioDispatcher) {
                writeAtomically(target, bytes)
            }
        }
    }

    /** Convenience entry point for callers with a configured target path. */
    suspend fun write(
        databasePath: String,
        lichDb3Base64: String,
    ): LichVmDb3SyncResult =
        sync(
            LichVmDb3SyncSettings(enabled = true, databasePath = databasePath),
            lichDb3Base64,
        )

    private fun validatePayload(base64: String): PayloadValidation {
        if (base64.isBlank()) {
            return PayloadValidation.Invalid("the remote lich.db3 payload is empty")
        }
        if (base64.length > MAX_BASE64_LENGTH) {
            return PayloadValidation.Invalid(TOO_LARGE_MESSAGE)
        }
        val bytes =
            try {
                Base64.getDecoder().decode(base64)
            } catch (_: IllegalArgumentException) {
                return PayloadValidation.Invalid("the remote lich.db3 payload is not valid Base64")
            }
        if (bytes.size.toLong() > LichVmUploadLimits.MAX_SYNC_DATABASE_BYTES) {
            return PayloadValidation.Invalid(TOO_LARGE_MESSAGE)
        }
        if (bytes.size < SQLITE_HEADER.size || !SQLITE_HEADER.indices.all { bytes[it] == SQLITE_HEADER[it] }) {
            return PayloadValidation.Invalid("the remote lich.db3 is not a valid SQLite database")
        }
        return PayloadValidation.Valid(bytes)
    }

    private fun writeAtomically(
        target: Path,
        bytes: ByteArray,
    ): LichVmDb3SyncResult {
        val parent =
            target.parent
                ?: return LichVmDb3SyncResult.Rejected("the configured lich.db3 path has no parent directory")
        var temp: Path? = null
        try {
            val existing = attributesOrNull(target)
            if (existing != null && !existing.isRegularFile) {
                return LichVmDb3SyncResult.Rejected("the configured lich.db3 path is not a regular file")
            }
            Files.createDirectories(parent)

            val created =
                Files.createTempFile(parent, ".lich.db3-", ".tmp")
            temp = created
            Files.write(created, bytes)

            if (existing != null) {
                val backupName = target.fileName.toString() + ".bak"
                val backup = parent.resolve(backupName)
                val backupTemp = Files.createTempFile(parent, ".lich.db3-bak-", ".tmp")
                try {
                    Files.copy(target, backupTemp, StandardCopyOption.REPLACE_EXISTING)
                    moveAtomic(backupTemp, backup)
                } finally {
                    Files.deleteIfExists(backupTemp)
                }
            }

            moveAtomic(created, target)
            temp = null
            return LichVmDb3SyncResult.Written
        } catch (_: AtomicMoveNotSupportedException) {
            return LichVmDb3SyncResult.Failed("the filesystem does not support atomic replacement of lich.db3")
        } catch (_: IOException) {
            return LichVmDb3SyncResult.Failed("could not write the local lich.db3 file")
        } catch (_: SecurityException) {
            return LichVmDb3SyncResult.Failed("permission denied while writing the local lich.db3 file")
        } finally {
            temp?.let { leftover ->
                try {
                    Files.deleteIfExists(leftover)
                } catch (_: IOException) {
                }
            }
        }
    }

    private fun attributesOrNull(path: Path): BasicFileAttributes? =
        try {
            Files.readAttributes(
                path,
                BasicFileAttributes::class.java,
                NOFOLLOW_LINKS,
            )
        } catch (_: NoSuchFileException) {
            null
        }

    private sealed interface PayloadValidation {
        class Valid(
            val bytes: ByteArray,
        ) : PayloadValidation

        class Invalid(
            val message: String,
        ) : PayloadValidation
    }

    private companion object {
        val SQLITE_HEADER = "SQLite format 3\u0000".encodeToByteArray()
        val MAX_BASE64_LENGTH: Int =
            (((LichVmUploadLimits.MAX_SYNC_DATABASE_BYTES + 2) / 3) * 4).toInt()
        const val TOO_LARGE_MESSAGE = "the remote lich.db3 exceeds the 32 MiB sync limit"
        val destinationLocks = Array(64) { Mutex() }

        fun lockFor(target: Path): Mutex = destinationLocks[(target.hashCode() and Int.MAX_VALUE) % destinationLocks.size]
    }
}

/** Replaces [destination] atomically, or fails; a non-atomic fallback would break the guarantee. */
private fun moveAtomicFile(
    source: Path,
    destination: Path,
) {
    Files.move(
        source,
        destination,
        StandardCopyOption.ATOMIC_MOVE,
        StandardCopyOption.REPLACE_EXISTING,
    )
}
