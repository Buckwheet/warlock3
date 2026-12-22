package warlockfe.warlock3.core.lichvm

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes
import java.util.Base64
import java.util.zip.GZIPOutputStream

/**
 * JVM/Android upload preparation: builds a gzip-compressed POSIX tar of the local scripts tree and
 * reads `lich.db3`, encoding each as standard Base64 on [ioDispatcher]. Symlinks and special files
 * are skipped without following them; unsafe archive paths, invalid databases and anything over
 * the upload limits fail with a message the user can act on. VCS/log directories and large
 * non-script assets are excluded by default, and an optional root `.lichvmignore` file can add
 * directory, glob and exact-path rules as well as `!` negations.
 */
class JvmLichVmUploadPreparer(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : LichVmUploadPreparer {
    override suspend fun prepare(settings: LichVmUploadSettings): LichVmUploads =
        withContext(ioDispatcher) {
            try {
                val scripts =
                    if (settings.uploadScripts) {
                        settings.scriptsDirectory
                            ?.takeIf { it.isNotBlank() }
                            ?.let { buildScriptsArchive(Paths.get(it)) }
                    } else {
                        null
                    }

                val database =
                    if (settings.uploadDatabase) {
                        settings.databasePath
                            ?.takeIf { it.isNotBlank() }
                            ?.let { readDatabase(Paths.get(it)) }
                    } else {
                        null
                    }

                LichVmUploads(
                    scriptsTarGzB64 = scripts,
                    lichDb3B64 = database,
                )
            } catch (exception: IOException) {
                throw unreadableFiles(exception)
            } catch (exception: UncheckedIOException) {
                throw unreadableFiles(exception.cause ?: exception)
            } catch (exception: IllegalArgumentException) {
                throw LichVmUploadException("The configured Lich upload path or archive entry is invalid.", exception)
            } catch (exception: SecurityException) {
                throw LichVmUploadException("Permission denied while reading local Lich files.", exception)
            }
        }

    private fun unreadableFiles(cause: Throwable): LichVmUploadException =
        LichVmUploadException(
            "Unable to read local Lich files. Check the configured paths and permissions.",
            cause,
        )

    private suspend fun buildScriptsArchive(root: Path): String? {
        val rootAttributes = attributesOrNull(root) ?: return null

        if (rootAttributes.isSymbolicLink) {
            return null
        }

        if (!rootAttributes.isDirectory) {
            throw LichVmUploadException(
                "The configured Lich scripts path is not a directory.",
            )
        }

        var ignoreEntry: Path? = null
        var ignoreRules: List<IgnoreRule> = emptyList()
        val pendingEntries = mutableListOf<PendingEntry>()
        var candidateCount = 0
        var expandedBytes = 0L

        val output = ByteArrayOutputStream()

        TarArchiveOutputStream(
            GZIPOutputStream(Base64.getEncoder().wrap(output)),
            Charsets.UTF_8.name(),
        ).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)

            suspend fun visitDirectory(
                directory: Path,
                relativePrefix: String,
            ) {
                currentCoroutineContext().ensureActive()

                val children =
                    Files.newDirectoryStream(directory).use { stream ->
                        stream.toList().sortedBy { it.fileName.toString() }
                    }

                val rules =
                    if (relativePrefix.isEmpty()) {
                        val entry =
                            children.firstOrNull { it.fileName.toString() == IGNORE_FILE_NAME }
                                ?: children.firstOrNull {
                                    it.fileName.toString().equals(IGNORE_FILE_NAME, ignoreCase = true)
                                }
                        if (entry != null) {
                            ignoreEntry = entry
                            readIgnoreRules(entry).also { ignoreRules = it }
                        } else {
                            emptyList()
                        }
                    } else {
                        ignoreRules
                    }

                for (path in children) {
                    currentCoroutineContext().ensureActive()

                    val attributes =
                        Files.readAttributes(
                            path,
                            BasicFileAttributes::class.java,
                            NOFOLLOW_LINKS,
                        )

                    if (!attributes.isDirectory && !attributes.isRegularFile) {
                        continue
                    }

                    val name = path.fileName.toString()
                    val relative = if (relativePrefix.isEmpty()) name else "$relativePrefix/$name"

                    if (path == ignoreEntry) {
                        continue
                    }

                    val isDirectory = attributes.isDirectory
                    val excluded = isExcluded(relative, isDirectory, rules)

                    if (isDirectory) {
                        if (excluded) {
                            // Only descend into excluded directories when a negation rule could
                            // re-include one of their descendants. Pruning avoids opening (and
                            // walking) VCS, log and otherwise skippable trees.
                            if (negationMayMatchDescendant(relative, rules)) {
                                visitDirectory(path, relative)
                            }
                            continue
                        }
                        if (++candidateCount > LichVmUploadLimits.MAX_SCRIPT_ENTRIES) {
                            throw LichVmUploadException(
                                "Lich scripts exceed the 5,000-entry upload limit.",
                            )
                        }
                        pendingEntries +=
                            PendingEntry(
                                path = path,
                                relative = relative,
                                directory = true,
                                size = 0L,
                            )
                        visitDirectory(path, relative)
                        continue
                    }

                    if (excluded) {
                        continue
                    }

                    if (++candidateCount > LichVmUploadLimits.MAX_SCRIPT_ENTRIES) {
                        throw LichVmUploadException(
                            "Lich scripts exceed the 5,000-entry upload limit.",
                        )
                    }

                    val size = attributes.size()
                    if (size > LichVmUploadLimits.MAX_SCRIPT_BYTES - expandedBytes) {
                        throw LichVmUploadException(
                            "Lich scripts exceed the 16 MiB upload limit.",
                        )
                    }

                    expandedBytes += size
                    pendingEntries +=
                        PendingEntry(
                            path = path,
                            relative = relative,
                            directory = false,
                            size = size,
                        )
                }
            }

            visitDirectory(root, "")

            var entryCount = 0
            val emittedDirectories = mutableSetOf<String>()

            for (pending in pendingEntries) {
                currentCoroutineContext().ensureActive()

                if (!pending.directory) {
                    for (ancestor in missingAncestors(pending.relative, emittedDirectories)) {
                        if (++entryCount > LichVmUploadLimits.MAX_SCRIPT_ENTRIES) {
                            throw LichVmUploadException(
                                "Lich scripts exceed the 5,000-entry upload limit.",
                            )
                        }
                        writeEntry(
                            tar = tar,
                            root = root,
                            path = root.resolve(ancestor),
                            directory = true,
                            size = 0L,
                        )
                        emittedDirectories += ancestor
                    }
                }

                if (++entryCount > LichVmUploadLimits.MAX_SCRIPT_ENTRIES) {
                    throw LichVmUploadException(
                        "Lich scripts exceed the 5,000-entry upload limit.",
                    )
                }

                if (pending.directory) {
                    emittedDirectories += pending.relative
                }

                writeEntry(
                    tar = tar,
                    root = root,
                    path = pending.path,
                    directory = pending.directory,
                    size = pending.size,
                )
            }

            if (entryCount == 0) {
                return null
            }
        }

        return output.toString("ISO-8859-1")
    }

    private suspend fun writeEntry(
        tar: TarArchiveOutputStream,
        root: Path,
        path: Path,
        directory: Boolean,
        size: Long,
    ) {
        val name = archiveName(root, path)

        val entry =
            TarArchiveEntry(
                if (directory) "$name/" else name,
            ).apply {
                this.size = size
                // Decimal 493 and 420 are Unix 0755 and 0644; Kotlin has no octal literals.
                mode = if (directory) 493 else 420
                setModTime(0L)
            }

        tar.putArchiveEntry(entry)

        if (!directory) {
            Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
                copyFile(input, tar, size)
            }
        }

        tar.closeArchiveEntry()
    }

    private fun missingAncestors(
        relative: String,
        emittedDirectories: Set<String>,
    ): List<String> {
        val ancestors = mutableListOf<String>()
        var slash = relative.lastIndexOf('/')
        while (slash > 0) {
            val ancestor = relative.substring(0, slash)
            if (ancestor !in emittedDirectories) {
                ancestors += ancestor
            }
            slash = relative.lastIndexOf('/', slash - 1)
        }
        ancestors.reverse()
        return ancestors
    }

    private fun isExcluded(
        relative: String,
        directory: Boolean,
        rules: List<IgnoreRule>,
    ): Boolean {
        var excluded = excludedByDefault(relative, directory)
        for (rule in rules) {
            if (rule.matches(relative, directory)) {
                excluded = !rule.negated
            }
        }
        return excluded
    }

    private fun excludedByDefault(
        relative: String,
        directory: Boolean,
    ): Boolean {
        val segments = relative.split('/')
        val directorySegments = if (directory) segments else segments.dropLast(1)
        if (directorySegments.any { it in DEFAULT_EXCLUDED_DIRECTORIES }) {
            return true
        }
        if (!directory) {
            val name = segments.last().lowercase()
            if (DEFAULT_EXCLUDED_EXTENSIONS.any { name.endsWith(it) }) {
                return true
            }
        }
        return false
    }

    private fun negationMayMatchDescendant(
        relative: String,
        rules: List<IgnoreRule>,
    ): Boolean {
        val directorySegments = relative.split('/')
        return rules.any { it.negated && it.mayMatchDescendant(directorySegments) }
    }

    private suspend fun readIgnoreRules(file: Path): List<IgnoreRule> {
        val attributes = attributesOrNull(file) ?: return emptyList()
        if (!attributes.isRegularFile) {
            return emptyList()
        }
        if (attributes.size() > MAX_IGNORE_FILE_BYTES) {
            throw ignoreFileTooLarge()
        }

        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        Files.newInputStream(file, NOFOLLOW_LINKS).use { input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) {
                    break
                }
                if (bytes.size().toLong() + count > MAX_IGNORE_FILE_BYTES) {
                    throw ignoreFileTooLarge()
                }
                bytes.write(buffer, 0, count)
            }
        }

        val rules = mutableListOf<IgnoreRule>()
        for (line in bytes.toString(Charsets.UTF_8).lineSequence()) {
            currentCoroutineContext().ensureActive()
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue
            }

            val negated = trimmed.startsWith("!")
            var raw = (if (negated) trimmed.substring(1) else trimmed).trim()
            if (raw.isEmpty()) {
                continue
            }

            raw = raw.replace('\\', '/')
            val directoryOnly = raw.endsWith("/")
            raw = raw.trimEnd('/')
            while (raw.startsWith("./")) {
                raw = raw.removePrefix("./")
            }
            raw = raw.trimStart('/')
            if (raw.isEmpty()) {
                continue
            }

            rules +=
                IgnoreRule(
                    segments = raw.split('/'),
                    negated = negated,
                    directoryOnly = directoryOnly,
                )
        }
        return rules
    }

    private fun ignoreFileTooLarge(): LichVmUploadException =
        LichVmUploadException(
            "The .lichvmignore file exceeds the 64 KiB upload limit.",
        )

    private fun archiveName(
        root: Path,
        path: Path,
    ): String {
        val relative = root.relativize(path)
        val segments = relative.map { it.toString() }
        val unsafe =
            relative.isAbsolute ||
                segments.isEmpty() ||
                segments.any { segment ->
                    segment.isEmpty() || segment == "." || segment == ".." ||
                        '\\' in segment || '/' in segment || '\u0000' in segment
                }
        if (unsafe) {
            throw LichVmUploadException(
                "A Lich script has an unsafe archive path.",
            )
        }
        return "./${segments.joinToString("/")}"
    }

    private suspend fun copyFile(
        input: InputStream,
        output: TarArchiveOutputStream,
        expectedSize: Long,
    ) {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var remaining = expectedSize

        while (remaining > 0) {
            currentCoroutineContext().ensureActive()

            val count =
                input.read(
                    buffer,
                    0,
                    minOf(buffer.size.toLong(), remaining).toInt(),
                )

            if (count < 0) {
                throw LichVmUploadException(
                    "A Lich script changed while preparing the upload. Please retry.",
                )
            }

            output.write(buffer, 0, count)
            remaining -= count
        }

        if (input.read() != -1) {
            throw LichVmUploadException(
                "A Lich script changed while preparing the upload. Please retry.",
            )
        }
    }

    private suspend fun readDatabase(path: Path): String? {
        val attributes = attributesOrNull(path) ?: return null

        if (!attributes.isRegularFile) {
            throw LichVmUploadException(
                "The configured lich.db3 must be a regular file.",
            )
        }

        if (attributes.size() > LichVmUploadLimits.MAX_DATABASE_BYTES) {
            throw databaseTooLarge()
        }

        val output = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)

        Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
            val header = ByteArray(SQLITE_HEADER.size)
            var headerRead = 0
            while (headerRead < header.size) {
                currentCoroutineContext().ensureActive()

                val count = input.read(header, headerRead, header.size - headerRead)

                if (count < 0) {
                    throw invalidDatabase()
                }

                headerRead += count
            }
            if (!header.contentEquals(SQLITE_HEADER)) {
                throw invalidDatabase()
            }

            Base64.getEncoder().wrap(output).use { base64 ->
                base64.write(header)
                var total = headerRead.toLong()
                while (true) {
                    currentCoroutineContext().ensureActive()

                    val count = input.read(buffer)

                    if (count < 0) {
                        break
                    }

                    total += count
                    if (total > LichVmUploadLimits.MAX_DATABASE_BYTES) {
                        throw databaseTooLarge()
                    }

                    base64.write(buffer, 0, count)
                }
            }
        }

        return output.toString("ISO-8859-1")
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

    private fun databaseTooLarge(): LichVmUploadException =
        LichVmUploadException(
            "The local lich.db3 exceeds the 8 MiB upload limit.",
        )

    private fun invalidDatabase(): LichVmUploadException =
        LichVmUploadException(
            "The configured lich.db3 is not a valid SQLite database.",
        )

    private class PendingEntry(
        val path: Path,
        val relative: String,
        val directory: Boolean,
        val size: Long,
    )

    private class IgnoreRule(
        val segments: List<String>,
        val negated: Boolean,
        val directoryOnly: Boolean,
    ) {
        fun mayMatchDescendant(directorySegments: List<String>): Boolean {
            if (segments.size == 1) {
                return true
            }
            val overlap = minOf(segments.size, directorySegments.size)
            for (index in 0 until overlap) {
                if (!globMatches(segments[index], directorySegments[index])) {
                    return false
                }
            }
            return true
        }

        fun matches(
            relative: String,
            directory: Boolean,
        ): Boolean {
            val pathSegments = relative.split('/')
            if (directoryOnly) {
                if (segments.size == 1) {
                    val directorySegments = if (directory) pathSegments else pathSegments.dropLast(1)
                    return directorySegments.any { globMatches(segments[0], it) }
                }
                if (pathSegments.size < segments.size) {
                    return false
                }
                if (!segments.indices.all { globMatches(segments[it], pathSegments[it]) }) {
                    return false
                }
                return pathSegments.size > segments.size || directory
            }

            if (segments.size == 1) {
                return pathSegments.any { globMatches(segments[0], it) }
            }
            if (pathSegments.size < segments.size) {
                return false
            }
            return segments.indices.all { globMatches(segments[it], pathSegments[it]) }
        }
    }

    private companion object {
        val SQLITE_HEADER = "SQLite format 3\u0000".encodeToByteArray()
        const val IGNORE_FILE_NAME = ".lichvmignore"
        const val MAX_IGNORE_FILE_BYTES = 64L * 1024
        val DEFAULT_EXCLUDED_DIRECTORIES = setOf(".git", ".hg", ".svn", "logs")
        val DEFAULT_EXCLUDED_EXTENSIONS =
            listOf(".zip", ".png", ".jpg", ".jpeg", ".gif", ".old", ".pack", ".idx", ".rev")

        fun globMatches(
            pattern: String,
            text: String,
        ): Boolean {
            var patternIndex = 0
            var textIndex = 0
            var starIndex = -1
            var starTextIndex = 0
            while (textIndex < text.length) {
                if (patternIndex < pattern.length &&
                    (pattern[patternIndex] == '?' || pattern[patternIndex] == text[textIndex])
                ) {
                    patternIndex++
                    textIndex++
                } else if (patternIndex < pattern.length && pattern[patternIndex] == '*') {
                    starIndex = patternIndex++
                    starTextIndex = textIndex
                } else if (starIndex >= 0) {
                    patternIndex = starIndex + 1
                    textIndex = ++starTextIndex
                } else {
                    return false
                }
            }
            while (patternIndex < pattern.length && pattern[patternIndex] == '*') {
                patternIndex++
            }
            return patternIndex == pattern.length
        }
    }
}
