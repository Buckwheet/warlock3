package warlockfe.warlock3.core.lichvm

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import warlockfe.warlock3.core.util.SharedDispatchers
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.OpenOption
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
 * Every chunk is validated before touching disk: the relative path must stay inside the canonical
 * logs root, must not contain traversal segments, backslashes, drive prefixes, NUL bytes or
 * symlinks, and must name a `.log`, `.xml` or `.gz` file. When the filesystem provider supports
 * [SecureDirectoryStream], traversal and file opens use the pinned directory handle directly;
 * providers without it verify canonical containment and directory identity at each step.
 */
class LichVmLogFileWriter internal constructor(
    private val ioDispatcher: CoroutineDispatcher,
    private val forcePathBased: Boolean,
    private val afterRootPinned: ((Path) -> Unit)?,
) : LichVmLogFileHandler {
    constructor(ioDispatcher: CoroutineDispatcher = SharedDispatchers.blockingIo) : this(ioDispatcher, false, null)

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

        validateRelativePath(path)?.let { return LichVmLogFileResult.Rejected(it) }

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
        val configuredRoot =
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
            val existingRoot = attributesOrNull(configuredRoot)
            if (existingRoot != null) {
                rejectInvalidDirectory(existingRoot, isRoot = true)?.let { return it }
            } else {
                Files.createDirectories(configuredRoot)
            }

            val canonicalRoot = configuredRoot.toRealPath()
            val rootAttributes =
                attributesOrNull(canonicalRoot)
                    ?: return LichVmLogFileResult.Rejected("the configured Lich logs directory is not a directory")
            rejectInvalidDirectory(rootAttributes, isRoot = true)?.let { return it }
            if (!identitiesMatch(rootAttributes, attributesOrNull(configuredRoot))) {
                return LichVmLogFileResult.Rejected("the configured Lich logs directory changed while resolving it")
            }

            val stream = Files.newDirectoryStream(canonicalRoot)
            val secure = if (forcePathBased) null else stream as? SecureDirectoryStream<Path>
            if (secure == null) {
                stream.close()
                afterRootPinned?.invoke(canonicalRoot)
                if (!verifyDirectory(canonicalRoot, rootAttributes)) {
                    return LichVmLogFileResult.Rejected("the configured Lich logs directory changed")
                }
                return appendWithPaths(canonicalRoot, rootAttributes, parentNames, fileName, bytes)
            }

            secure.use { handle ->
                val handleAttributes = handleAttributes(handle)
                if (handleAttributes == null ||
                    rejectInvalidDirectory(handleAttributes, isRoot = true) != null ||
                    !identitiesMatch(rootAttributes, handleAttributes)
                ) {
                    return LichVmLogFileResult.Rejected("the configured Lich logs directory changed while opening it")
                }
                afterRootPinned?.invoke(canonicalRoot)
                appendInHandleDirectory(handle, canonicalRoot, parentNames, fileName, bytes)
            }
        } catch (_: InvalidPathException) {
            LichVmLogFileResult.Rejected("the log file path is invalid")
        } catch (_: IOException) {
            LichVmLogFileResult.Failed("could not write the local Lich log file")
        } catch (_: SecurityException) {
            LichVmLogFileResult.Failed("permission denied while writing the local Lich log file")
        } catch (_: UnsupportedOperationException) {
            LichVmLogFileResult.Failed("the local filesystem cannot safely anchor the Lich log file write")
        }
    }

    private fun appendWithPaths(
        canonicalRoot: Path,
        rootAttributes: BasicFileAttributes,
        parentNames: List<String>,
        fileName: String,
        bytes: ByteArray,
    ): LichVmLogFileResult {
        var directory = canonicalRoot
        var directoryAttributes = rootAttributes
        for (name in parentNames) {
            val child = directory.resolve(name)
            val existing = attributesOrNull(child)
            if (existing != null) {
                rejectInvalidDirectory(existing)?.let { return it }
                if (!isContained(child, canonicalRoot)) {
                    return LichVmLogFileResult.Rejected("the log file path resolves outside the Lich logs directory")
                }
                directory = child
                directoryAttributes = existing
                continue
            }

            if (!verifyDirectory(directory, directoryAttributes) || !isContained(directory, canonicalRoot)) {
                return LichVmLogFileResult.Rejected("the configured Lich logs directory changed")
            }
            try {
                Files.createDirectory(child)
            } catch (_: FileAlreadyExistsException) {
                // Another process created it; the checks below validate what is actually there.
            } catch (_: IOException) {
                return LichVmLogFileResult.Failed("could not create the local Lich log directory")
            }
            val created =
                attributesOrNull(child)
                    ?: return LichVmLogFileResult.Failed("could not create the local Lich log directory")
            rejectInvalidDirectory(created)?.let { return it }
            if (!isContained(child, canonicalRoot)) {
                return LichVmLogFileResult.Rejected("the log file path resolves outside the Lich logs directory")
            }
            if (!identitiesMatch(directoryAttributes, attributesOrNull(directory))) {
                return LichVmLogFileResult.Failed("the local Lich log directory changed while it was created")
            }
            directory = child
            directoryAttributes = created
        }

        if (!verifyDirectory(directory, directoryAttributes) || !isContained(directory, canonicalRoot)) {
            return LichVmLogFileResult.Rejected("the configured Lich logs directory changed")
        }
        val target = directory.resolve(fileName)
        rejectInvalidTarget(attributesOrNull(target))?.let { return it }
        if (!isContained(directory, canonicalRoot)) {
            return LichVmLogFileResult.Rejected("the log file path resolves outside the Lich logs directory")
        }

        val channel =
            try {
                Files.newByteChannel(target, APPEND_OPTIONS)
            } catch (_: IOException) {
                return LichVmLogFileResult.Failed("could not open the local Lich log file")
            }
        return writeBytes(channel, bytes)
    }

    private fun appendInHandleDirectory(
        directory: SecureDirectoryStream<Path>,
        directoryPath: Path,
        parentNames: List<String>,
        fileName: String,
        bytes: ByteArray,
    ): LichVmLogFileResult {
        if (parentNames.isEmpty()) {
            rejectInvalidTarget(attributesIn(directory, fileName))?.let { return it }
            val channel =
                try {
                    directory.newByteChannel(Paths.get(fileName), APPEND_OPTIONS)
                } catch (_: IOException) {
                    return LichVmLogFileResult.Failed("could not open the local Lich log file")
                }
            return writeBytes(channel, bytes)
        }

        val name = parentNames.first()
        val childPath = directoryPath.resolve(name)
        val existing = attributesIn(directory, name)
        if (existing != null) {
            rejectInvalidDirectory(existing)?.let { return it }
        } else {
            // SecureDirectoryStream has no mkdir call; verify the path still matches the pinned
            // handle before creating the child directory, then re-open it through the handle.
            val handleAttrs = handleAttributes(directory)
            val pathAttrs = attributesOrNull(directoryPath)
            if (pathAttrs == null ||
                pathAttrs.isSymbolicLink ||
                !pathAttrs.isDirectory ||
                (handleAttrs != null && !identitiesMatch(handleAttrs, pathAttrs))
            ) {
                return LichVmLogFileResult.Rejected("the configured Lich logs directory changed")
            }
            try {
                Files.createDirectory(childPath)
            } catch (_: FileAlreadyExistsException) {
                // Another process created it; the handle check below validates it.
            } catch (_: IOException) {
                return LichVmLogFileResult.Failed("could not create the local Lich log directory")
            }
            val created =
                attributesIn(directory, name)
                    ?: return LichVmLogFileResult.Failed("could not create the local Lich log directory")
            rejectInvalidDirectory(created)?.let { return it }
            if (!identitiesMatch(created, attributesOrNull(childPath))) {
                return LichVmLogFileResult.Failed("the local Lich log directory changed while it was created")
            }
        }

        val child =
            try {
                directory.newDirectoryStream(Paths.get(name), NOFOLLOW_LINKS)
            } catch (_: IOException) {
                return LichVmLogFileResult.Failed("could not open the local Lich log directory")
            }
        return child.use { childHandle ->
            appendInHandleDirectory(childHandle, childPath, parentNames.drop(1), fileName, bytes)
        }
    }

    private fun rejectInvalidDirectory(
        attributes: BasicFileAttributes,
        isRoot: Boolean = false,
    ): LichVmLogFileResult? =
        when {
            attributes.isSymbolicLink -> {
                LichVmLogFileResult.Rejected(
                    if (isRoot) "the configured Lich logs directory must not be a symlink" else "the log file path contains a symlink",
                )
            }

            !attributes.isDirectory -> {
                LichVmLogFileResult.Rejected(
                    if (isRoot) "the configured Lich logs directory is not a directory" else "the log file path parent is not a directory",
                )
            }

            else -> {
                null
            }
        }

    private fun rejectInvalidTarget(attributes: BasicFileAttributes?): LichVmLogFileResult? {
        if (attributes == null) return null
        if (attributes.isSymbolicLink) return LichVmLogFileResult.Rejected("the log file target must not be a symlink")
        if (!attributes.isRegularFile) return LichVmLogFileResult.Rejected("the log file target is not a regular file")
        return null
    }

    private fun verifyDirectory(
        path: Path,
        pinnedAttributes: BasicFileAttributes,
    ): Boolean {
        val current = attributesOrNull(path) ?: return false
        return !current.isSymbolicLink && current.isDirectory && identitiesMatch(pinnedAttributes, current)
    }

    private fun isContained(
        path: Path,
        canonicalRoot: Path,
    ): Boolean =
        try {
            path.toRealPath().startsWith(canonicalRoot)
        } catch (_: IOException) {
            false
        }

    private fun writeBytes(
        channel: SeekableByteChannel,
        bytes: ByteArray,
    ): LichVmLogFileResult {
        try {
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) {
                if (channel.write(buffer) <= 0) {
                    return LichVmLogFileResult.Failed("could not write the local Lich log file")
                }
            }
        } catch (_: IOException) {
            return LichVmLogFileResult.Failed("could not write the local Lich log file")
        } finally {
            try {
                channel.close()
            } catch (_: IOException) {
            }
        }
        return LichVmLogFileResult.Written
    }

    private fun handleAttributes(directory: SecureDirectoryStream<Path>): BasicFileAttributes? =
        try {
            directory.getFileAttributeView(BasicFileAttributeView::class.java)?.readAttributes()
        } catch (_: IOException) {
            null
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

    private fun identitiesMatch(
        first: BasicFileAttributes?,
        second: BasicFileAttributes?,
    ): Boolean {
        if (first == null || second == null || first.isSymbolicLink || second.isSymbolicLink) return false
        val firstKey = first.fileKey()
        val secondKey = second.fileKey()
        if (firstKey != null || secondKey != null) return firstKey == secondKey
        return true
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
        private val APPEND_OPTIONS: Set<OpenOption> =
            setOf(
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND,
                NOFOLLOW_LINKS,
            )
        private const val TOO_LARGE_MESSAGE = "the log chunk exceeds the 256 KiB limit"
        private val MAX_BASE64_LENGTH: Int =
            ((LichVmLogFileLimits.MAX_CHUNK_BYTES + 2) / 3) * 4
    }
}

internal object LichVmLogFileLimits {
    const val MAX_CHUNK_BYTES: Int = 256 * 1024
}
