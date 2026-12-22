package warlockfe.warlock3.core.lichvm

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LichVmLogFileWriterTest {
    private lateinit var root: Path
    private lateinit var logsDir: Path

    private fun supportsSecureDirectoryStreams(): Boolean = Files.newDirectoryStream(root).use { it is SecureDirectoryStream<*> }

    @BeforeTest
    fun setUp() {
        root = Files.createTempDirectory("lichvm-log-file-writer-test")
        logsDir = root.resolve("logs")
    }

    @AfterTest
    fun tearDown() {
        root.toFile().deleteRecursively()
    }

    @Test
    fun appendsChunksAndCreatesSubdirectories() =
        runTest {
            val writer = LichVmLogFileWriter(StandardTestDispatcher(testScheduler))
            val relative = "GS3-Arlend/2026/12/2026-12-22_06-15-00.xml"

            val first = writer.write(logsDir.toString(), relative, encode("<log>first</log>".encodeToByteArray()))
            val second = writer.write(logsDir.toString(), relative, encode("<log>second</log>".encodeToByteArray()))
            val target = logsDir.resolve(relative)

            if (!supportsSecureDirectoryStreams()) {
                assertIs<LichVmLogFileResult.Failed>(first)
                assertIs<LichVmLogFileResult.Failed>(second)
                assertFalse(Files.exists(target))
                return@runTest
            }

            assertEquals(LichVmLogFileResult.Written, first)
            assertEquals(LichVmLogFileResult.Written, second)
            assertContentEquals(
                "<log>first</log><log>second</log>".encodeToByteArray(),
                Files.readAllBytes(target),
            )
        }

    @Test
    fun acceptsCaseInsensitiveAllowedExtensions() =
        runTest {
            val writer = LichVmLogFileWriter(StandardTestDispatcher(testScheduler))

            val a = writer.write(logsDir.toString(), "GS3-Arlend/2026/12/a.LOG", encode("a".encodeToByteArray()))
            val b = writer.write(logsDir.toString(), "GS3-Arlend/2026/12/b.XML", encode("b".encodeToByteArray()))
            val c = writer.write(logsDir.toString(), "GS3-Arlend/2026/12/c.Gz", encode("c".encodeToByteArray()))

            if (!supportsSecureDirectoryStreams()) {
                assertIs<LichVmLogFileResult.Failed>(a)
                assertIs<LichVmLogFileResult.Failed>(b)
                assertIs<LichVmLogFileResult.Failed>(c)
                return@runTest
            }

            assertEquals(LichVmLogFileResult.Written, a)
            assertEquals(LichVmLogFileResult.Written, b)
            assertEquals(LichVmLogFileResult.Written, c)
            assertContentEquals("a".encodeToByteArray(), Files.readAllBytes(logsDir.resolve("GS3-Arlend/2026/12/a.LOG")))
            assertContentEquals("b".encodeToByteArray(), Files.readAllBytes(logsDir.resolve("GS3-Arlend/2026/12/b.XML")))
            assertContentEquals("c".encodeToByteArray(), Files.readAllBytes(logsDir.resolve("GS3-Arlend/2026/12/c.Gz")))
        }

    @Test
    fun blankLogsDirectoryIsIgnored() =
        runTest {
            val writer = LichVmLogFileWriter(StandardTestDispatcher(testScheduler))

            val result = writer.write("   ", "GS3-Arlend/2026/12/a.xml", encode("data".encodeToByteArray()))

            assertEquals(LichVmLogFileResult.Skipped, result)
            assertFalse(Files.exists(logsDir))
        }

    @Test
    fun rejectsTraversalAndUnsafePaths() =
        runTest {
            val writer = LichVmLogFileWriter(StandardTestDispatcher(testScheduler))
            val payload = encode("data".encodeToByteArray())
            val paths =
                listOf(
                    "../evil.xml",
                    "GS3-Arlend/../../evil.xml",
                    "/abs/path.xml",
                    "C:\\evil.xml",
                    "C:/evil.xml",
                    "a\\b.xml",
                    "GS3-Arlend/2026/12/evil\u0000.xml",
                    "",
                )

            for (path in paths) {
                val result = writer.write(logsDir.toString(), path, payload)
                assertIs<LichVmLogFileResult.Rejected>(result, "path should be rejected: $path")
            }

            assertFalse(Files.exists(root.resolve("evil.xml")))
            assertFalse(Files.exists(logsDir.resolve("evil.xml")))
        }

    @Test
    fun rejectsDisallowedExtensions() =
        runTest {
            val writer = LichVmLogFileWriter(StandardTestDispatcher(testScheduler))
            val payload = encode("data".encodeToByteArray())

            assertIs<LichVmLogFileResult.Rejected>(
                writer.write(logsDir.toString(), "GS3-Arlend/2026/12/evil.exe", payload),
            )
            assertIs<LichVmLogFileResult.Rejected>(
                writer.write(logsDir.toString(), "GS3-Arlend/2026/12/evil.sh", payload),
            )
            assertFalse(Files.exists(logsDir.resolve("GS3-Arlend/2026/12/evil.exe")))
            assertFalse(Files.exists(logsDir.resolve("GS3-Arlend/2026/12/evil.sh")))
        }

    @Test
    fun rejectsInvalidAndOversizedPayloads() =
        runTest {
            val writer = LichVmLogFileWriter(StandardTestDispatcher(testScheduler))
            val relative = "GS3-Arlend/2026/12/a.xml"

            assertIs<LichVmLogFileResult.Rejected>(
                writer.write(logsDir.toString(), relative, "not*valid*base64"),
            )
            val oversized = ByteArray(LichVmLogFileLimits.MAX_CHUNK_BYTES + 1)
            assertIs<LichVmLogFileResult.Rejected>(
                writer.write(logsDir.toString(), relative, encode(oversized)),
            )
            assertFalse(Files.exists(logsDir.resolve(relative)))
        }

    @Test
    fun rejectsSymlinkedDirectoriesAndTargets() =
        runTest {
            val writer = LichVmLogFileWriter(StandardTestDispatcher(testScheduler))
            Files.createDirectories(logsDir)
            val outside = Files.createDirectories(root.resolve("outside"))
            val payload = encode("data".encodeToByteArray())
            val linkedDirectory = logsDir.resolve("GS3-Arlend")
            val linkedTarget = logsDir.resolve("GS3-Arlend/2026/12/link.xml")
            val directoryLinked = runCatching { Files.createSymbolicLink(linkedDirectory, outside) }.isSuccess
            val targetLinked =
                if (directoryLinked) {
                    false
                } else {
                    Files.createDirectories(logsDir.resolve("GS3-Arlend/2026/12"))
                    runCatching {
                        Files.write(outside.resolve("outside.xml"), "original".encodeToByteArray())
                        Files.createSymbolicLink(linkedTarget, outside.resolve("outside.xml"))
                    }.isSuccess
                }
            if (!directoryLinked && !targetLinked) return@runTest

            val secure = supportsSecureDirectoryStreams()
            if (directoryLinked) {
                val result = writer.write(logsDir.toString(), "GS3-Arlend/2026/12/a.xml", payload)
                if (secure) assertIs<LichVmLogFileResult.Rejected>(result) else assertIs<LichVmLogFileResult.Failed>(result)
                assertFalse(Files.exists(outside.resolve("2026/12/a.xml")))
            } else {
                val result = writer.write(logsDir.toString(), "GS3-Arlend/2026/12/link.xml", payload)
                if (secure) assertIs<LichVmLogFileResult.Rejected>(result) else assertIs<LichVmLogFileResult.Failed>(result)
                assertContentEquals("original".encodeToByteArray(), Files.readAllBytes(outside.resolve("outside.xml")))
            }
        }

    @Test
    fun rejectsSymlinkedLogsRoot() =
        runTest {
            val writer = LichVmLogFileWriter(StandardTestDispatcher(testScheduler))
            val real = Files.createDirectories(root.resolve("real-logs"))
            val link = root.resolve("logs-link")
            if (!runCatching { Files.createSymbolicLink(link, real) }.isSuccess) return@runTest

            assertIs<LichVmLogFileResult.Rejected>(
                writer.write(link.toString(), "GS3-Arlend/2026/12/a.xml", encode("data".encodeToByteArray())),
            )
            assertFalse(Files.exists(real.resolve("GS3-Arlend")))
        }

    @Test
    fun rejectsContentUriAsLogsDirectory() =
        runTest {
            val writer = LichVmLogFileWriter(StandardTestDispatcher(testScheduler))

            val result =
                writer.write(
                    "content://com.android.externalstorage.documents/tree/primary%3ALich",
                    "GS3-Arlend/2026/12/a.xml",
                    encode("data".encodeToByteArray()),
                )

            assertIs<LichVmLogFileResult.Rejected>(result)
        }

    @Test
    fun failsSafelyWithoutSecureDirectoryHandles() =
        runTest {
            if (supportsSecureDirectoryStreams()) return@runTest
            val writer = LichVmLogFileWriter(StandardTestDispatcher(testScheduler))
            val relative = "GS3-Arlend/2026/12/a.xml"

            val result = writer.write(logsDir.toString(), relative, encode("data".encodeToByteArray()))

            assertIs<LichVmLogFileResult.Failed>(result)
            assertFalse(Files.exists(logsDir.resolve(relative)))
        }

    @Test
    fun settingsHandlerSkipsWhenDirectoryIsBlank() =
        runTest {
            val writer = LichVmLogFileWriter(StandardTestDispatcher(testScheduler))

            assertEquals(
                LichVmLogFileResult.Skipped,
                writer.write(
                    LichVmLogFileSettings(),
                    "GS3-Arlend/2026/12/a.xml",
                    encode("data".encodeToByteArray()),
                ),
            )
        }

    private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
}
