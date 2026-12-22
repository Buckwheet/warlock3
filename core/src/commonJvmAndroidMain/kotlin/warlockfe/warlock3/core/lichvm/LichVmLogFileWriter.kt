package warlockfe.warlock3.core.lichvm

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributeView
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
 *
 * Containment is anchored to verified directory handles ([SecureDirectoryStream]) while walking
 * the parent chain and opening the target, so replacing an ancestor directory with a symlink after
 * validation cannot redirect an append outside the root. On a filesystem that cannot provide
 * secure directory handles the write fails safely instead of falling back to a racy path.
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
        if (URI_SCHEME.containsMatchIn(logsDir)) {
            return LichVmLogFileResult.Rejected("the configured Lich logs directory must be a local filesystem folder")
        }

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

            val rootHandle = openVerifiedDirectory(canonicalRoot)
            if (rootHandle == null) {
                return LichVmLogFileResult.Failed(UNSUPPORTED_FILESYSTEM_MESSAGE)
            }
            rootHandle.use { handle ->
                appendInDirectory(handle, canonicalRoot, parentNames, fileName, bytes)
            }
        } catch (_: InvalidPathException) {
            LichVmLogFileResult.Rejected("the log file path is invalid")
        } catch (_: IOException) {
            LichVmLogFileResult.Failed("could not write the local Lich log file")
        } catch (_: SecurityException) {
            LichVmLogFileResult.Failed("permission denied while writing the local Lich log file")
        } catch (_: UnsupportedOperationException) {
            LichVmLogFileResult.Failed(UNSUPPORTED_FILESYSTEM_MESSAGE)
        }
    }

    /**
     * Opens [directory] as a [SecureDirectoryStream] by walking from the filesystem root with
     * handle-relative, no-follow steps. This anchors every ancestor, not just the final component.
     * Returns null when the provider cannot give handle-relative operations.
     */
    private fun openVerifiedDirectory(directory: Path): SecureDirectoryStream<Path>? {
        val rootPath = directory.root ?: return null
        val names = rootPath.relativize(directory).map { it.toString() }.filter { it.isNotEmpty() }
        var handle = openSecureDirectory(rootPath) ?: return null
        try {
            for (name in names) {
                val next = handle.newDirectoryStream(Paths.get(name), NOFOLLOW_LINKS)
                try {
                    handle.close()
                } catch (e: IOException) {
                    try {
                        next.close()
                    } catch (_: IOException) {
                    }
                    throw e
                }
                handle = next
            }
            return handle
        } catch (e: Throwable) {
            try {
                handle.close()
            } catch (_: IOException) {
            }
            throw e
        }
    }

    private fun openSecureDirectory(directory: Path): SecureDirectoryStream<Path>? {
        val stream = Files.newDirectoryStream(directory)
        val secure = stream as? SecureDirectoryStream<Path>
        if (secure == null) stream.close()
        return secure
    }

    private fun appendInDirectory(
        directory: SecureDirectoryStream<Path>,
        directoryPath: Path,
        parentNames: List<String>,
        fileName: String,
        bytes: ByteArray,
    ): LichVmLogFileResult {
        if (parentNames.isEmpty()) {
            return appendFile(directory, fileName, bytes)
        }
        val name = parentNames.first()
        val remaining = parentNames.drop(1)
        val childPath = directoryPath.resolve(name)

        val existing = attributesIn(directory, name)
        if (existing != null) {
            if (existing.isSymbolicLink) {
                return LichVmLogFileResult.Rejected("the log file path contains a symlink")
            }
            if (!existing.isDirectory) {
                return LichVmLogFileResult.Rejected("the log file path parent is not a directory")
            }
        } else {
            // SecureDirectoryStream has no directory-creation call relative to a handle. Create
            // through the path, then verify through the pinned parent handle that the new
            // directory is the one we actually opened; a raced creation fails this check.
            try {
                Files.createDirectory(childPath)
            } catch (_: FileAlreadyExistsException) {
                // Another process created it; the handle-relative checks below validate it.
            } catch (_: IOException) {
                return LichVmLogFileResult.Failed("could not create the local Lich log directory")
            }
            val created = attributesIn(directory, name)
            if (created == null) {
                return LichVmLogFileResult.Failed("could not create the local Lich log directory")
            }
            if (created.isSymbolicLink) {
                return LichVmLogFileResult.Rejected("the log file path contains a symlink")
            }
            if (!created.isDirectory) {
                return LichVmLogFileResult.Rejected("the log file path parent is not a directory")
            }
        }

        val child =
            try {
                directory.newDirectoryStream(Paths.get(name), NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                return LichVmLogFileResult.Failed("could not open the local Lich log directory")
            } catch (_: IOException) {
                return LichVmLogFileResult.Failed("could not open the local Lich log directory")
            }
        child.use { childHandle ->
            return appendInDirectory(childHandle, childPath, remaining, fileName, bytes)
        }
    }

    private fun appendFile(
        directory: SecureDirectoryStream<Path>,
        fileName: String,
        bytes: ByteArray,
    ): LichVmLogFileResult {
        val existing = attributesIn(directory, fileName)
        if (existing != null) {
            if (existing.isSymbolicLink) {
                return LichVmLogFileResult.Rejected("the log file target must not be a symlink")
            }
            if (!existing.isRegularFile) {
                return LichVmLogFileResult.Rejected("the log file target is not a regular file")
            }
        }

        val channel =
            try {
                directory.newByteChannel(
                    Paths.get(fileName),
                    setOf(
                        StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE,
                        StandardOpenOption.APPEND,
                        NOFOLLOW_LINKS,
                    ),
                )
            } catch (_: IOException) {
                return LichVmLogFileResult.Failed("could not open the local Lich log file")
            }
        try {
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) {
                val written = channel.write(buffer)
                if (written <= 0) {
                    return LichVmLogFileResult.Failed("could not write the local Lich log file")
                }
            }
        } finally {
            try {
                channel.close()
            } catch (_: IOException) {
            }
        }
        return LichVmLogFileResult.Written
    }

    private fun attributesIn(
        directory: SecureDirectoryStream<Path>,
        name: String,
    ): BasicFileAttributes? =
        try {
            directory
                .getFileAttributeView(Paths.get(name), BasicFileAttributeView::class.java, NOFOLLOW_LINKS)
                ?.readAttributes()
        } catch (_: NoSuchFileException) {
            null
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
        private val URI_SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")
        private const val UNSUPPORTED_FILESYSTEM_MESSAGE =
            "the local filesystem cannot safely anchor the Lich log file write"
        private const val TOO_LARGE_MESSAGE = "the log chunk exceeds the 256 KiB limit"
        private val MAX_BASE64_LENGTH: Int =
            ((LichVmLogFileLimits.MAX_CHUNK_BYTES + 2) / 3) * 4
    }
}

internal object LichVmLogFileLimits {
    const val MAX_CHUNK_BYTES: Int = 256 * 1024
}
