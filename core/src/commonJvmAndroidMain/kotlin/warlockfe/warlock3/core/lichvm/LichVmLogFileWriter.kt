package warlockfe.warlock3.core.lichvm

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Base64

/**
 * JVM/Android local writer for Lich log files streamed from a MicroVM session.
 *
 * Every chunk is validated before touching disk: the relative path must stay inside the
 * canonical logs root, must not contain traversal segments, backslashes, drive prefixes, NUL
 * bytes or symlinks, and must name a `.log`, `.xml` or `.gz` file. Accepted chunks are appended
 * byte-for-byte on [ioDispatcher], creating parent directories as needed. Native Warlock logging
 * is unrelated and untouched.
 */
class LichVmLogFileWriter(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : LichVmLogFileHandler {
    private val writeMutex = Mutex()

    override suspend fun write(
        settings: LichVmLogFileSettings,
        path: String,
        dataB64: String,
    ): LichVmLogFileResult = write(settings.logsDir, path, dataB64)

    /** Appends one decoded [dataB64] chunk to [path] under [logsDir]. */
    suspend fun write(
        logsDir: String,
        path: String,
        dataB64: String,
    ): LichVmLogFileResult {
        if (logsDir.isBlank()) return LichVmLogFileResult.Skipped

        validateRelativePath(path)?.let { message ->
            return LichVmLogFileResult.Rejected(message)
        }

        val bytes =
            when (val decoded = decodePayload(dataB64)) {
                is Payload.Valid -> decoded.bytes
                is Payload.Invalid -> return LichVmLogFileResult.Rejected(decoded.message)
            }

        return withContext(ioDispatcher) {
            writeMutex.withLock {
                appendToDisk(logsDir, path, bytes)
            }
        }
    }

    private fun validateRelativePath(path: String): String? {
        if (path.isEmpty()) return "the log file path is empty"
        if (path.indexOf('\u0000') >= 0) return "the log file path contains a NUL byte"
        if (path.startsWith('/')) return "the log file path must be relative"
        if (path.contains('\\')) return "the log file path must use forward slashes"
        if (path.indexOf(':') >= 0) return "the log file path must not include a drive prefix"

        val segments = path.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
            return "the log file path contains an invalid segment"
        }

        val fileName = segments.last()
        if (ALLOWED_EXTENSIONS.none { fileName.endsWith(it, ignoreCase = true) }) {
            return "the log file extension is not allowed"
        }
        return null
    }

    private fun decodePayload(dataB64: String): Payload {
        if (dataB64.length > MAX_BASE64_LENGTH) {
            return Payload.Invalid(TOO_LARGE_MESSAGE)
        }
        val bytes =
            try {
                Base64.getDecoder().decode(dataB64)
            } catch (_: IllegalArgumentException) {
                return Payload.Invalid("the log chunk is not valid Base64")
            }
        if (bytes.size > LichVmLogFileLimits.MAX_CHUNK_BYTES) {
            return Payload.Invalid(TOO_LARGE_MESSAGE)
        }
        return Payload.Valid(bytes)
    }

    private fun appendToDisk(
        logsDir: String,
        path: String,
        bytes: ByteArray,
    ): LichVmLogFileResult {
        val root =
            try {
                Paths.get(logsDir).toAbsolutePath().normalize()
            } catch (_: InvalidPathException) {
                return LichVmLogFileResult.Rejected("the configured Lich logs directory is invalid")
            } catch (_: SecurityException) {
                return LichVmLogFileResult.Failed("permission denied while resolving the Lich logs directory")
            }

        val segments = path.split('/')
        val fileName = segments.last()
        val parentNames = segments.dropLast(1)

        return try {
            val rootAttributes = attributesOrNull(root)
            if (rootAttributes != null) {
                if (rootAttributes.isSymbolicLink) {
                    return LichVmLogFileResult.Rejected("the configured Lich logs directory must not be a symlink")
                }
                if (!rootAttributes.isDirectory) {
                    return LichVmLogFileResult.Rejected("the configured Lich logs directory is not a directory")
                }
            }
            Files.createDirectories(root)
            val canonicalRoot = root.toRealPath()
            if (!Files.isDirectory(canonicalRoot)) {
                return LichVmLogFileResult.Rejected("the configured Lich logs directory is not a directory")
            }

            var directory = canonicalRoot
            for (name in parentNames) {
                directory = directory.resolve(name)
                var attributes = attributesOrNull(directory)
                if (attributes == null) {
                    try {
                        Files.createDirectory(directory)
                    } catch (_: FileAlreadyExistsException) {
                        // Another process created it between the check and the create.
                    }
                    attributes = attributesOrNull(directory)
                }
                if (attributes == null) {
                    return LichVmLogFileResult.Failed("could not create the local Lich log directory")
                }
                if (attributes.isSymbolicLink) {
                    return LichVmLogFileResult.Rejected("the log file path contains a symlink")
                }
                if (!attributes.isDirectory) {
                    return LichVmLogFileResult.Rejected("the log file path parent is not a directory")
                }
            }

            val canonicalParent = directory.toRealPath()
            if (!canonicalParent.startsWith(canonicalRoot)) {
                return LichVmLogFileResult.Rejected("the log file path resolves outside the Lich logs directory")
            }
            val target = canonicalParent.resolve(fileName).normalize()
            if (!target.startsWith(canonicalRoot) || target == canonicalRoot) {
                return LichVmLogFileResult.Rejected("the log file path resolves outside the Lich logs directory")
            }

            val targetAttributes = attributesOrNull(target)
            if (targetAttributes != null) {
                if (targetAttributes.isSymbolicLink) {
                    return LichVmLogFileResult.Rejected("the log file target must not be a symlink")
                }
                if (!targetAttributes.isRegularFile) {
                    return LichVmLogFileResult.Rejected("the log file target is not a regular file")
                }
            }

            Files.write(
                target,
                bytes,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND,
                NOFOLLOW_LINKS,
            )
            LichVmLogFileResult.Written
        } catch (_: InvalidPathException) {
            LichVmLogFileResult.Rejected("the log file path is invalid")
        } catch (_: IOException) {
            LichVmLogFileResult.Failed("could not write the local Lich log file")
        } catch (_: SecurityException) {
            LichVmLogFileResult.Failed("permission denied while writing the local Lich log file")
        } catch (_: UnsupportedOperationException) {
            LichVmLogFileResult.Failed("local filesystem cannot safely append the Lich log file")
        }
    }

    private fun attributesOrNull(path: Path): BasicFileAttributes? =
        try {
            Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            null
        }

    private sealed interface Payload {
        class Valid(
            val bytes: ByteArray,
        ) : Payload

        class Invalid(
            val message: String,
        ) : Payload
    }

    companion object {
        private val ALLOWED_EXTENSIONS = listOf(".log", ".xml", ".gz")
        private const val TOO_LARGE_MESSAGE = "the log chunk exceeds the 256 KiB limit"
        private val MAX_BASE64_LENGTH: Int =
            ((LichVmLogFileLimits.MAX_CHUNK_BYTES + 2) / 3) * 4
    }
}

internal object LichVmLogFileLimits {
    const val MAX_CHUNK_BYTES: Int = 256 * 1024
}
