package warlockfe.warlock3.core.lichvm

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.DirectoryNotEmptyException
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
 * The verified root is pinned before any descendant is mutated. Where the provider supports secure
 * directory handles (the Unix default providers) every containment check and every append or
 * directory creation uses those handles directly, so replacing an ancestor with a symlink after
 * validation cannot redirect a write outside the root. Providers without secure handles (Windows,
 * and Android when its provider lacks them) use the same canonical root with no-follow checks and
 * real-path containment at each step, opening the root directly instead of walking from `/`.
 */
class LichVmLogFileWriter internal constructor(
    private val ioDispatcher: CoroutineDispatcher,
    private val forcePathBased: Boolean,
    private val afterRootPinned: ((Path) -> Unit)?,
) : LichVmLogFileHandler {
    constructor(ioDispatcher: CoroutineDispatcher = Dispatchers.IO) : this(ioDispatcher, false, null)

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
                if (existingRoot.isSymbolicLink) {
                    return LichVmLogFileResult.Rejected("the configured Lich logs directory must not be a symlink")
                }
                if (!existingRoot.isDirectory) {
                    return LichVmLogFileResult.Rejected("the configured Lich logs directory is not a directory")
                }
            } else {
                Files.createDirectories(configuredRoot)
            }

            val canonicalRoot = configuredRoot.toRealPath()
            val rootAttributes =
                attributesOrNull(canonicalRoot)
                    ?: return LichVmLogFileResult.Rejected("the configured Lich logs directory is not a directory")
            if (rootAttributes.isSymbolicLink) {
                return LichVmLogFileResult.Rejected("the configured Lich logs directory must not be a symlink")
            }
            if (!rootAttributes.isDirectory) {
                return LichVmLogFileResult.Rejected("the configured Lich logs directory is not a directory")
            }
            val configuredAttributes = attributesOrNull(configuredRoot)
            if (configuredAttributes == null ||
                configuredAttributes.isSymbolicLink ||
                !configuredAttributes.isDirectory ||
                !identitiesMatch(rootAttributes, configuredAttributes)
            ) {
                return LichVmLogFileResult.Rejected("the configured Lich logs directory changed while resolving it")
            }

            val rootHandle =
                if (forcePathBased) {
                    null
                } else {
                    when (val opened = openRootHandle(canonicalRoot, rootAttributes)) {
                        is RootHandle.Opened -> {
                            opened.handle
                        }

                        RootHandle.Unsupported -> {
                            null
                        }

                        is RootHandle.Rejected -> {
                            return LichVmLogFileResult.Rejected(opened.message)
                        }

                        is RootHandle.Failed -> {
                            return LichVmLogFileResult.Failed(opened.message)
                        }
                    }
                }

            if (rootHandle == null) {
                afterRootPinned?.invoke(canonicalRoot)
                verifyPathRoot(canonicalRoot, rootAttributes)
                    ?: return LichVmLogFileResult.Rejected("the configured Lich logs directory changed")
                appendWithPaths(canonicalRoot, rootAttributes, parentNames, fileName, bytes)
            } else {
                afterRootPinned?.invoke(canonicalRoot)
                rootHandle.use { handle ->
                    appendInHandleDirectory(
                        directory = handle,
                        directoryPath = canonicalRoot,
                        parentNames = parentNames,
                        fileName = fileName,
                        bytes = bytes,
                    )
                }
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
     * Opens the canonical root once as a [SecureDirectoryStream] and verifies the opened handle
     * still has the identity of the root we just validated. Returns null when the provider does
     * not offer handle-relative operations, or when [forcePathBased] selected the path strategy.
     */
    private fun openRootHandle(
        canonicalRoot: Path,
        expectedAttributes: BasicFileAttributes,
    ): RootHandle {
        val stream =
            try {
                Files.newDirectoryStream(canonicalRoot)
            } catch (_: IOException) {
                return RootHandle.Failed("could not open the local Lich logs directory")
            } catch (_: SecurityException) {
                return RootHandle.Failed("permission denied while opening the local Lich logs directory")
            }
        val secure = stream as? SecureDirectoryStream<Path>
        if (secure == null) {
            try {
                stream.close()
            } catch (_: IOException) {
            }
            return RootHandle.Unsupported
        }
        val handleAttributes =
            try {
                secure
                    .getFileAttributeView(BasicFileAttributeView::class.java)
                    ?.readAttributes()
            } catch (_: IOException) {
                try {
                    secure.close()
                } catch (_: IOException) {
                }
                return RootHandle.Failed("could not verify the local Lich logs directory")
            }
        if (handleAttributes == null ||
            handleAttributes.isSymbolicLink ||
            !handleAttributes.isDirectory ||
            !identitiesMatch(expectedAttributes, handleAttributes)
        ) {
            try {
                secure.close()
            } catch (_: IOException) {
            }
            return RootHandle.Rejected("the configured Lich logs directory changed while opening it")
        }
        return RootHandle.Opened(secure)
    }

    private fun verifyPathRoot(
        canonicalRoot: Path,
        pinnedAttributes: BasicFileAttributes,
    ): BasicFileAttributes? {
        val current =
            try {
                attributesOrNull(canonicalRoot)
            } catch (_: IOException) {
                return null
            } ?: return null
        if (current.isSymbolicLink || !current.isDirectory || !identitiesMatch(pinnedAttributes, current)) {
            return null
        }
        return current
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
                if (existing.isSymbolicLink) {
                    return LichVmLogFileResult.Rejected("the log file path contains a symlink")
                }
                if (!existing.isDirectory) {
                    return LichVmLogFileResult.Rejected("the log file path parent is not a directory")
                }
                if (!isContained(child, canonicalRoot)) {
                    return LichVmLogFileResult.Rejected("the log file path resolves outside the Lich logs directory")
                }
                directory = child
                directoryAttributes = existing
                continue
            }

            val parentAttributes =
                verifyPathRoot(directory, directoryAttributes)
                    ?: return LichVmLogFileResult.Rejected("the configured Lich logs directory changed")
            if (!isContained(directory, canonicalRoot)) {
                return LichVmLogFileResult.Rejected("the log file path resolves outside the Lich logs directory")
            }
            try {
                Files.createDirectory(child)
            } catch (_: FileAlreadyExistsException) {
                // Another process created it; the checks below validate what is actually there.
            } catch (_: IOException) {
                return LichVmLogFileResult.Failed("could not create the local Lich log directory")
            }
            val created = attributesOrNull(child)
            if (created == null) {
                return LichVmLogFileResult.Failed("could not create the local Lich log directory")
            }
            if (created.isSymbolicLink) {
                return LichVmLogFileResult.Rejected("the log file path contains a symlink")
            }
            if (!created.isDirectory) {
                return LichVmLogFileResult.Rejected("the log file path parent is not a directory")
            }
            if (!isContained(child, canonicalRoot)) {
                return LichVmLogFileResult.Rejected("the log file path resolves outside the Lich logs directory")
            }
            if (!identitiesMatch(parentAttributes, attributesOrNull(directory))) {
                return LichVmLogFileResult.Failed("the local Lich log directory changed while it was created")
            }
            directory = child
            directoryAttributes = created
        }

        verifyPathRoot(directory, directoryAttributes)
            ?: return LichVmLogFileResult.Rejected("the configured Lich logs directory changed")
        if (!isContained(directory, canonicalRoot)) {
            return LichVmLogFileResult.Rejected("the log file path resolves outside the Lich logs directory")
        }
        val target = directory.resolve(fileName)
        val targetAttributes = attributesOrNull(target)
        if (targetAttributes != null) {
            if (targetAttributes.isSymbolicLink) {
                return LichVmLogFileResult.Rejected("the log file target must not be a symlink")
            }
            if (!targetAttributes.isRegularFile) {
                return LichVmLogFileResult.Rejected("the log file target is not a regular file")
            }
        }
        if (!isContained(directory, canonicalRoot)) {
            return LichVmLogFileResult.Rejected("the log file path resolves outside the Lich logs directory")
        }

        val channel =
            try {
                Files.newByteChannel(
                    target,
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
        return writeBytes(channel, bytes)
    }

    private fun isContained(
        path: Path,
        canonicalRoot: Path,
    ): Boolean =
        try {
            val real = path.toRealPath()
            real.startsWith(canonicalRoot)
        } catch (_: IOException) {
            false
        }

    private fun appendInHandleDirectory(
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
            when (val created = createHandleRelativeDirectory(directory, directoryPath, name)) {
                DirectoryCreation.Ready -> {
                    Unit
                }

                is DirectoryCreation.Rejected -> {
                    return LichVmLogFileResult.Rejected(created.message)
                }

                is DirectoryCreation.Failed -> {
                    return LichVmLogFileResult.Failed(created.message)
                }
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
            return appendInHandleDirectory(childHandle, childPath, remaining, fileName, bytes)
        }
    }

    /**
     * Creates the missing child directory relative to the pinned parent handle. The preferred
     * path creates a temporary directory in the system temp directory and moves it into the
     * parent through [SecureDirectoryStream.move], so the mutation itself is handle-relative.
     * When that is unavailable (for example a separate temporary filesystem), the child is
     * created by path only after verifying the parent path still has the identity of the pinned
     * parent handle, and the new entry is then verified through that handle.
     */
    private fun createHandleRelativeDirectory(
        directory: SecureDirectoryStream<Path>,
        directoryPath: Path,
        name: String,
    ): DirectoryCreation {
        val moved = moveDirectoryIntoHandle(directory, name)
        if (moved != null) return moved

        val existing = attributesIn(directory, name)
        if (existing != null) {
            return validateDirectoryEntry(existing)
        }
        return createChildDirectoryByPath(directory, directoryPath, name)
    }

    private fun moveDirectoryIntoHandle(
        directory: SecureDirectoryStream<Path>,
        name: String,
    ): DirectoryCreation? {
        val tempBaseValue = System.getProperty("java.io.tmpdir")?.takeIf { it.isNotBlank() } ?: return null
        val tempBase =
            try {
                Paths.get(tempBaseValue).toAbsolutePath().normalize()
            } catch (_: InvalidPathException) {
                return null
            }
        val tempBaseStream =
            try {
                openSecureDirectory(tempBase)
            } catch (_: IOException) {
                return null
            } catch (_: SecurityException) {
                return null
            } ?: return null

        return tempBaseStream.use { base ->
            val tempDirectory =
                try {
                    Files.createTempDirectory(tempBase, ".lichvm-log-dir-")
                } catch (_: IOException) {
                    return@use null
                } catch (_: SecurityException) {
                    return@use null
                }
            val tempName = tempDirectory.fileName ?: return@use null
            var moved = false
            try {
                base.move(tempName, directory, Paths.get(name))
                moved = true
            } catch (_: FileAlreadyExistsException) {
                // Fall through to validate the existing entry.
            } catch (_: DirectoryNotEmptyException) {
                // Fall through to validate the existing entry.
            } catch (_: IOException) {
                // Fall back to the identity-checked path creation below.
            } catch (_: UnsupportedOperationException) {
                // Fall back to the identity-checked path creation below.
            }
            if (!moved) {
                deleteDirectoryQuietly(base, tempName)
                return@use null
            }
            val created =
                attributesIn(directory, name)
                    ?: return@use DirectoryCreation.Failed("could not create the local Lich log directory")
            validateDirectoryEntry(created)
        }
    }

    private fun deleteDirectoryQuietly(
        base: SecureDirectoryStream<Path>,
        name: Path,
    ) {
        try {
            base.deleteDirectory(name)
        } catch (_: IOException) {
        }
    }

    private fun validateDirectoryEntry(attributes: BasicFileAttributes): DirectoryCreation =
        when {
            attributes.isSymbolicLink -> {
                DirectoryCreation.Rejected("the log file path contains a symlink")
            }

            !attributes.isDirectory -> {
                DirectoryCreation.Rejected("the log file path parent is not a directory")
            }

            else -> {
                DirectoryCreation.Ready
            }
        }

    private fun createChildDirectoryByPath(
        directory: SecureDirectoryStream<Path>,
        directoryPath: Path,
        name: String,
    ): DirectoryCreation {
        val handleAttributes =
            try {
                directory
                    .getFileAttributeView(BasicFileAttributeView::class.java)
                    ?.readAttributes()
            } catch (_: IOException) {
                null
            }
        val pathAttributes =
            try {
                attributesOrNull(directoryPath)
            } catch (_: IOException) {
                return DirectoryCreation.Failed("could not resolve the local Lich log directory")
            } ?: return DirectoryCreation.Failed("could not resolve the local Lich log directory")
        if (pathAttributes.isSymbolicLink) {
            return DirectoryCreation.Rejected("the log file path contains a symlink")
        }
        if (!pathAttributes.isDirectory) {
            return DirectoryCreation.Rejected("the log file path parent is not a directory")
        }
        if (handleAttributes != null && !identitiesMatch(handleAttributes, pathAttributes)) {
            return DirectoryCreation.Rejected("the configured Lich logs directory changed")
        }

        val childPath = directoryPath.resolve(name)
        try {
            Files.createDirectory(childPath)
        } catch (_: FileAlreadyExistsException) {
            // Another process created it; the handle check below validates it.
        } catch (_: IOException) {
            return DirectoryCreation.Failed("could not create the local Lich log directory")
        }
        val created =
            attributesIn(directory, name)
                ?: return DirectoryCreation.Failed("could not create the local Lich log directory")
        val pathCreated =
            try {
                attributesOrNull(childPath)
            } catch (_: IOException) {
                null
            } ?: return DirectoryCreation.Failed("could not create the local Lich log directory")
        if (!identitiesMatch(created, pathCreated)) {
            return DirectoryCreation.Failed("the local Lich log directory changed while it was created")
        }
        return validateDirectoryEntry(created)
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
        return writeBytes(channel, bytes)
    }

    private fun writeBytes(
        channel: java.nio.channels.SeekableByteChannel,
        bytes: ByteArray,
    ): LichVmLogFileResult {
        try {
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) {
                val written = channel.write(buffer)
                if (written <= 0) {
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

    private fun openSecureDirectory(directory: Path): SecureDirectoryStream<Path>? {
        val stream = Files.newDirectoryStream(directory)
        val secure = stream as? SecureDirectoryStream<Path>
        if (secure == null) stream.close()
        return secure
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
        if (first == null || second == null) return false
        val firstKey = first.fileKey()
        val secondKey = second.fileKey()
        if (firstKey != null || secondKey != null) return firstKey == secondKey
        return true
    }

    private sealed interface DirectoryCreation {
        data object Ready : DirectoryCreation

        data class Rejected(
            val message: String,
        ) : DirectoryCreation

        data class Failed(
            val message: String,
        ) : DirectoryCreation
    }

    private sealed interface RootHandle {
        class Opened(
            val handle: SecureDirectoryStream<Path>,
        ) : RootHandle

        data object Unsupported : RootHandle

        data class Rejected(
            val message: String,
        ) : RootHandle

        data class Failed(
            val message: String,
        ) : RootHandle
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
