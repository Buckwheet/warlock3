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

        val ignoreRules = readIgnoreRules(root.resolve(IGNORE_FILE_NAME))
        val requiredDirectories = mutableSetOf<String>()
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

            Files.walk(root).use { paths ->
                val iterator = paths.iterator()

                while (iterator.hasNext()) {
                    currentCoroutineContext().ensureActive()

                    val path = iterator.next()

                    if (path == root) {
                        continue
                    }

                    val attributes =
                        Files.readAttributes(
                            path,
                            BasicFileAttributes::class.java,
                            NOFOLLOW_LINKS,
                        )

                    if (!attributes.isDirectory && !attributes.isRegularFile) {
                        continue
                    }

                    val relative = root.relativize(path).joinToString("/") { it.toString() }

                    if (relative == IGNORE_FILE_NAME) {
                        continue
                    }

                    val directory = attributes.isDirectory
                    val excluded = isExcluded(relative, directory, ignoreRules)

                    if (directory) {
                        if (!excluded && ++candidateCount > LichVmUploadLimits.MAX_SCRIPT_ENTRIES) {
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
                                included = !excluded,
                            )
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
                    addAncestors(relative, requiredDirectories)
                    pendingEntries +=
                        PendingEntry(
                            path = path,
                            relative = relative,
                            directory = false,
                            size = size,
                            included = true,
                        )
                }
            }

            var entryCount = 0

            for (pending in pendingEntries) {
                currentCoroutineContext().ensureActive()

                if (pending.directory && !pending.included && pending.relative !in requiredDirectories) {
                    continue
                }

                if (++entryCount > LichVmUploadLimits.MAX_SCRIPT_ENTRIES) {
                    throw LichVmUploadException(
                        "Lich scripts exceed the 5,000-entry upload limit.",
                    )
                }

                val name = archiveName(root, pending.path)
                val size = if (pending.directory) 0L else pending.size

                val entry =
                    TarArchiveEntry(
                        if (pending.directory) "$name/" else name,
                    ).apply {
                        this.size = size
                        // Decimal 493 and 420 are Unix 0755 and 0644; Kotlin has no octal literals.
                        mode = if (pending.directory) 493 else 420
                        setModTime(0L)
                    }

                tar.putArchiveEntry(entry)

                if (!pending.directory) {
                    Files.newInputStream(pending.path, NOFOLLOW_LINKS).use { input ->
                        copyFile(input, tar, size)
                    }
                }

                tar.closeArchiveEntry()
            }

            if (entryCount == 0) {
                return null
            }
        }

        return output.toString("ISO-8859-1")
    }

    private fun addAncestors(
        relative: String,
        requiredDirectories: MutableSet<String>,
    ) {
        var slash = relative.lastIndexOf('/')
        while (slash > 0) {
            requiredDirectories += relative.substring(0, slash)
            slash = relative.lastIndexOf('/', slash - 1)
        }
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

    private fun readIgnoreRules(file: Path): List<IgnoreRule> {
        val attributes = attributesOrNull(file) ?: return emptyList()
        if (!attributes.isRegularFile) {
            return emptyList()
        }

        return Files.readAllLines(file, Charsets.UTF_8).mapNotNull { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                return@mapNotNull null
            }

            val negated = trimmed.startsWith("!")
            var raw = (if (negated) trimmed.substring(1) else trimmed).trim()
            if (raw.isEmpty()) {
                return@mapNotNull null
            }

            raw = raw.replace('\\', '/')
            val directoryOnly = raw.endsWith("/")
            raw = raw.trimEnd('/')
            while (raw.startsWith("./")) {
                raw = raw.removePrefix("./")
            }
            raw = raw.trimStart('/')
            if (raw.isEmpty()) {
                return@mapNotNull null
            }

            IgnoreRule(
                segments = raw.split('/'),
                negated = negated,
                directoryOnly = directoryOnly,
            )
        }
    }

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
        val included: Boolean,
    )

    private class IgnoreRule(
        val segments: List<String>,
        val negated: Boolean,
        val directoryOnly: Boolean,
    ) {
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
