package warlockfe.warlock3.core.lichvm

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.zip.GZIPInputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JvmLichVmUploadPreparerTest {
    private lateinit var root: Path

    @BeforeTest
    fun setUp() {
        root = Files.createTempDirectory("lichvm-upload-test")
    }

    @AfterTest
    fun tearDown() {
        root.toFile().deleteRecursively()
    }

    @Test
    fun nestedScriptsUseNormalizedRelativePaths() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))

            val scripts = Files.createDirectories(root.resolve("scripts"))
            val nested = Files.createDirectories(scripts.resolve("custom"))

            Files.write(scripts.resolve("main.lic"), "echo 'main'".encodeToByteArray())
            Files.write(nested.resolve("helper.lic"), "echo 'helper'".encodeToByteArray())

            val uploads = preparer.prepare(scriptsSettings(scripts))

            assertNull(uploads.lichDb3B64)
            assertTrue(uploads.hasScripts)
            val entries = extract(assertNotNull(uploads.scriptsTarGzB64))

            assertEquals(
                setOf(
                    "./main.lic",
                    "./custom/",
                    "./custom/helper.lic",
                ),
                entries.keys,
            )

            assertContentEquals(
                "echo 'helper'".encodeToByteArray(),
                entries.getValue("./custom/helper.lic"),
            )

            entries.keys.forEach { name ->
                assertTrue(name.startsWith("./"))
                assertTrue('\\' !in name)
                assertTrue(".." !in name.split('/'))
            }
        }

    @Test
    fun missingScriptsDirectoryIsOmitted() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))

            val uploads = preparer.prepare(scriptsSettings(root.resolve("missing")))

            assertNull(uploads.scriptsTarGzB64)
            assertFalse(uploads.hasScripts)
        }

    @Test
    fun emptyScriptsDirectoryIsOmitted() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))

            val uploads = preparer.prepare(scriptsSettings(root))

            assertNull(uploads.scriptsTarGzB64)
        }

    @Test
    fun blankPathsAreOmitted() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))

            val uploads =
                preparer.prepare(
                    LichVmUploadSettings(
                        uploadScripts = true,
                        uploadDatabase = true,
                        scriptsDirectory = "   ",
                        databasePath = "   ",
                    ),
                )

            assertNull(uploads.scriptsTarGzB64)
            assertNull(uploads.lichDb3B64)
        }

    @Test
    fun disabledUploadsDoNotInspectInvalidFiles() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))

            val invalid = Files.write(root.resolve("invalid"), "invalid".encodeToByteArray())

            val uploads =
                preparer.prepare(
                    LichVmUploadSettings(
                        uploadScripts = false,
                        uploadDatabase = false,
                        scriptsDirectory = invalid.toString(),
                        databasePath = invalid.toString(),
                    ),
                )

            assertNull(uploads.scriptsTarGzB64)
            assertNull(uploads.lichDb3B64)
        }

    @Test
    fun scriptsPathThatIsAFileIsRejected() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))
            val file = Files.write(root.resolve("not-a-directory"), "x".encodeToByteArray())

            val error =
                assertFailsWith<LichVmUploadException> {
                    preparer.prepare(scriptsSettings(file))
                }

            assertTrue(error.message.orEmpty().contains("not a directory"))
        }

    @Test
    fun scriptsPathWithInvalidCharactersIsRejected() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))

            assertFailsWith<LichVmUploadException> {
                preparer.prepare(
                    LichVmUploadSettings(
                        uploadScripts = true,
                        scriptsDirectory = "bad\u0000path",
                    ),
                )
            }
        }

    @Test
    fun symbolicLinksAreExcludedFromScriptsArchive() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))

            val scripts = Files.createDirectory(root.resolve("scripts"))
            val outside = Files.write(root.resolve("outside"), "private".encodeToByteArray())
            val outsideDirectory = Files.createDirectory(root.resolve("outside-dir"))
            Files.write(outsideDirectory.resolve("secret.lic"), "secret".encodeToByteArray())
            Files.write(scripts.resolve("safe.lic"), "safe".encodeToByteArray())

            val fileLink =
                runCatching {
                    Files.createSymbolicLink(scripts.resolve("linked.lic"), outside)
                }.isSuccess
            val directoryLink =
                runCatching {
                    Files.createSymbolicLink(scripts.resolve("linked-dir"), outsideDirectory)
                }.isSuccess
            if (!fileLink || !directoryLink) return@runTest

            val uploads = preparer.prepare(scriptsSettings(scripts))
            val entries = extract(assertNotNull(uploads.scriptsTarGzB64))

            assertEquals(setOf("./safe.lic"), entries.keys)
        }

    @Test
    fun symlinkedScriptsRootIsOmitted() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))
            val real = Files.createDirectory(root.resolve("real-scripts"))
            Files.write(real.resolve("main.lic"), "main".encodeToByteArray())
            val link = root.resolve("scripts-link")
            if (!runCatching { Files.createSymbolicLink(link, real) }.isSuccess) return@runTest

            val uploads = preparer.prepare(scriptsSettings(link))

            assertNull(uploads.scriptsTarGzB64)
        }

    @Test
    fun specialFilesAreExcluded() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))
            val scripts = Files.createDirectory(root.resolve("scripts"))
            Files.write(scripts.resolve("safe.lic"), "safe".encodeToByteArray())
            val fifo = scripts.resolve("pipe")
            val created =
                runCatching {
                    ProcessBuilder("mkfifo", fifo.toString()).start().waitFor() == 0
                }.getOrDefault(false)
            if (!created) return@runTest

            val uploads = preparer.prepare(scriptsSettings(scripts))
            val entries = extract(assertNotNull(uploads.scriptsTarGzB64))

            assertEquals(setOf("./safe.lic"), entries.keys)
        }

    @Test
    fun unicodeAndLongNamesRoundTrip() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))
            val scripts = Files.createDirectory(root.resolve("scripts"))
            Files.write(scripts.resolve("héllo-世界.lic"), "unicode".encodeToByteArray())
            val longName = "l".repeat(160) + ".lic"
            Files.write(scripts.resolve(longName), "long".encodeToByteArray())

            val uploads = preparer.prepare(scriptsSettings(scripts))
            val entries = extract(assertNotNull(uploads.scriptsTarGzB64))

            assertContentEquals(
                "unicode".encodeToByteArray(),
                entries.getValue("./héllo-世界.lic"),
            )
            assertContentEquals(
                "long".encodeToByteArray(),
                entries.getValue("./$longName"),
            )
        }

    @Test
    fun filenameContainingBackslashIsRejected() =
        runTest {
            if (System.getProperty("os.name").orEmpty().startsWith("Windows")) return@runTest
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))
            val scripts = Files.createDirectory(root.resolve("scripts"))
            if (!runCatching { Files.write(scripts.resolve("back\\slash.lic"), "x".encodeToByteArray()) }.isSuccess) {
                return@runTest
            }

            assertFailsWith<LichVmUploadException> {
                preparer.prepare(scriptsSettings(scripts))
            }
        }

    @Test
    fun hardlinkedSourceFilesAreArchivedAsRegularFiles() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))
            val scripts = Files.createDirectory(root.resolve("scripts"))
            val original = Files.write(scripts.resolve("original.lic"), "content".encodeToByteArray())
            if (!runCatching { Files.createLink(scripts.resolve("hardlink.lic"), original) }.isSuccess) {
                return@runTest
            }

            val uploads = preparer.prepare(scriptsSettings(scripts))
            val entries = extract(assertNotNull(uploads.scriptsTarGzB64))

            assertEquals(setOf("./original.lic", "./hardlink.lic"), entries.keys)
            assertContentEquals("content".encodeToByteArray(), entries.getValue("./original.lic"))
            assertContentEquals("content".encodeToByteArray(), entries.getValue("./hardlink.lic"))
        }

    @Test
    fun exactScriptContentLimitIsAccepted() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))
            val scripts = Files.createDirectory(root.resolve("scripts"))
            val file = scripts.resolve("exact.lic")
            RandomAccessFile(file.toFile(), "rw").use {
                it.setLength(LichVmUploadLimits.MAX_SCRIPT_BYTES)
            }

            val uploads = preparer.prepare(scriptsSettings(scripts))

            assertNotNull(uploads.scriptsTarGzB64)
        }

    @Test
    fun scriptsExceedingExpandedSizeLimitAreRejected() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))
            val file = root.resolve("large.lic")
            RandomAccessFile(file.toFile(), "rw").use {
                it.setLength(LichVmUploadLimits.MAX_SCRIPT_BYTES + 1)
            }

            val error =
                assertFailsWith<LichVmUploadException> {
                    preparer.prepare(scriptsSettings(root))
                }

            assertTrue(error.message.orEmpty().contains("64 MiB"))
        }

    @Test
    fun scriptContentOverLimitAcrossFilesIsRejected() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))
            val scripts = Files.createDirectory(root.resolve("scripts"))
            val half = LichVmUploadLimits.MAX_SCRIPT_BYTES / 2
            RandomAccessFile(scripts.resolve("first.lic").toFile(), "rw").use {
                it.setLength(half)
            }
            RandomAccessFile(scripts.resolve("second.lic").toFile(), "rw").use {
                it.setLength(half + 1)
            }

            val error =
                assertFailsWith<LichVmUploadException> {
                    preparer.prepare(scriptsSettings(scripts))
                }

            assertTrue(error.message.orEmpty().contains("64 MiB"))
        }

    @Test
    fun exactEntryLimitIsAccepted() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))
            val scripts = Files.createDirectory(root.resolve("scripts"))
            repeat(LichVmUploadLimits.MAX_SCRIPT_ENTRIES) { index ->
                Files.createFile(scripts.resolve("$index.lic"))
            }

            val uploads = preparer.prepare(scriptsSettings(scripts))

            assertNotNull(uploads.scriptsTarGzB64)
        }

    @Test
    fun filesAndDirectoryWithinEntryLimitAreAccepted() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))
            val scripts = Files.createDirectory(root.resolve("scripts"))
            repeat(LichVmUploadLimits.MAX_SCRIPT_ENTRIES - 1) { index ->
                Files.createFile(scripts.resolve("$index.lic"))
            }
            Files.createDirectory(scripts.resolve("nested"))

            val uploads = preparer.prepare(scriptsSettings(scripts))

            assertNotNull(uploads.scriptsTarGzB64)
        }

    @Test
    fun moreThanMaxArchiveEntriesAreRejected() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))
            val scripts = Files.createDirectory(root.resolve("scripts"))
            repeat(LichVmUploadLimits.MAX_SCRIPT_ENTRIES) { index ->
                Files.createFile(scripts.resolve("$index.lic"))
            }
            Files.createDirectory(scripts.resolve("nested"))

            val error =
                assertFailsWith<LichVmUploadException> {
                    preparer.prepare(scriptsSettings(scripts))
                }

            assertTrue(error.message.orEmpty().contains("5,000"))
        }

    @Test
    fun validDatabaseRoundTripsWithoutModification() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))
            val database = root.resolve("lich.db3")
            val bytes =
                "SQLite format 3\u0000".encodeToByteArray() +
                    ByteArray(256) { it.toByte() }
            Files.write(database, bytes)

            val uploads = preparer.prepare(databaseSettings(database))

            assertNull(uploads.scriptsTarGzB64)
            assertContentEquals(
                bytes,
                Base64.getDecoder().decode(assertNotNull(uploads.lichDb3B64)),
            )
        }

    @Test
    fun wrongSqliteHeaderIsRejected() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))
            val database = Files.write(root.resolve("lich.db3"), "not a SQLite database".encodeToByteArray())

            val error =
                assertFailsWith<LichVmUploadException> {
                    preparer.prepare(databaseSettings(database))
                }

            assertTrue(error.message.orEmpty().contains("SQLite"))
        }

    @Test
    fun sqliteHeaderWithoutTerminatingNullIsRejected() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))
            val database = Files.write(root.resolve("lich.db3"), "SQLite format 3X".encodeToByteArray())

            assertFailsWith<LichVmUploadException> {
                preparer.prepare(databaseSettings(database))
            }
        }

    @Test
    fun emptyAndShortDatabasesAreRejected() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))
            val empty = Files.createFile(root.resolve("empty.db3"))
            assertFailsWith<LichVmUploadException> {
                preparer.prepare(databaseSettings(empty))
            }
            val short = Files.write(root.resolve("short.db3"), "SQLite".encodeToByteArray())
            assertFailsWith<LichVmUploadException> {
                preparer.prepare(databaseSettings(short))
            }
        }

    @Test
    fun directoryAsDatabaseIsRejected() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))
            val directory = Files.createDirectory(root.resolve("lich.db3"))

            val error =
                assertFailsWith<LichVmUploadException> {
                    preparer.prepare(databaseSettings(directory))
                }

            assertTrue(error.message.orEmpty().contains("regular file"))
        }

    @Test
    fun exactDatabaseLimitIsAccepted() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))
            val database = root.resolve("lich.db3")
            RandomAccessFile(database.toFile(), "rw").use {
                it.write("SQLite format 3\u0000".encodeToByteArray())
                it.setLength(LichVmUploadLimits.MAX_DATABASE_BYTES)
            }

            val uploads = preparer.prepare(databaseSettings(database))

            assertNotNull(uploads.lichDb3B64)
        }

    @Test
    fun oversizedDatabaseIsRejected() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))
            val database = root.resolve("lich.db3")
            RandomAccessFile(database.toFile(), "rw").use {
                it.write("SQLite format 3\u0000".encodeToByteArray())
                it.setLength(LichVmUploadLimits.MAX_DATABASE_BYTES + 1)
            }

            val error =
                assertFailsWith<LichVmUploadException> {
                    preparer.prepare(databaseSettings(database))
                }

            assertTrue(error.message.orEmpty().contains("32 MiB"))
        }

    @Test
    fun missingDatabaseIsOmitted() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))

            val uploads = preparer.prepare(databaseSettings(root.resolve("missing.db3")))

            assertNull(uploads.lichDb3B64)
        }

    @Test
    fun bothUploadsCanBePreparedTogether() =
        runTest {
            val preparer = JvmLichVmUploadPreparer(StandardTestDispatcher(testScheduler))
            val scripts = Files.createDirectory(root.resolve("scripts"))
            Files.write(scripts.resolve("main.lic"), "main".encodeToByteArray())
            val database = root.resolve("lich.db3")
            val dbBytes = "SQLite format 3\u0000".encodeToByteArray() + ByteArray(16)
            Files.write(database, dbBytes)

            val uploads =
                preparer.prepare(
                    LichVmUploadSettings(
                        uploadScripts = true,
                        uploadDatabase = true,
                        scriptsDirectory = scripts.toString(),
                        databasePath = database.toString(),
                    ),
                )

            assertNotNull(uploads.scriptsTarGzB64)
            assertContentEquals(
                dbBytes,
                Base64.getDecoder().decode(assertNotNull(uploads.lichDb3B64)),
            )
        }

    private fun scriptsSettings(path: Path) =
        LichVmUploadSettings(
            uploadScripts = true,
            scriptsDirectory = path.toString(),
        )

    private fun databaseSettings(path: Path) =
        LichVmUploadSettings(
            uploadDatabase = true,
            databasePath = path.toString(),
        )

    private fun extract(encoded: String): Map<String, ByteArray> {
        val bytes = Base64.getDecoder().decode(encoded)
        val entries = mutableMapOf<String, ByteArray>()

        TarArchiveInputStream(
            GZIPInputStream(ByteArrayInputStream(bytes)),
        ).use { tar ->
            while (true) {
                val entry = tar.nextEntry ?: break

                assertTrue(entry.isFile || entry.isDirectory)
                assertTrue(!entry.isSymbolicLink)
                assertTrue(!entry.isLink)
                assertTrue(entry.name !in entries)

                val content = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = tar.read(buffer)
                    if (count < 0) break
                    content.write(buffer, 0, count)
                }
                entries[entry.name] = content.toByteArray()
            }
        }

        return entries
    }
}
