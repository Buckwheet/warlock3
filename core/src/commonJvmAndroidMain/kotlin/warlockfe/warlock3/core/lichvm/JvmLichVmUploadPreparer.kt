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
 * the upload limits fail with a message the user can act on.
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

        var entryCount = 0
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

                    if (++entryCount > LichVmUploadLimits.MAX_SCRIPT_ENTRIES) {
                        throw LichVmUploadException(
                            "Lich scripts exceed the 5,000-entry upload limit.",
                        )
                    }

                    val name = archiveName(root, path)
                    val directory = attributes.isDirectory
                    val size = if (directory) 0L else attributes.size()

                    if (size > LichVmUploadLimits.MAX_SCRIPT_BYTES - expandedBytes) {
                        throw LichVmUploadException(
                            "Lich scripts exceed the 16 MiB upload limit.",
                        )
                    }

                    expandedBytes += size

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
            }
        }

        if (entryCount == 0) {
            return null
        }

        return output.toString("ISO-8859-1")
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

    private companion object {
        val SQLITE_HEADER = "SQLite format 3\u0000".encodeToByteArray()
    }
}
