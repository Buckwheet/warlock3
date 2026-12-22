package warlockfe.warlock3.core.lichvm

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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

    private fun TestScope.writer(
        forcePathBased: Boolean,
        afterRootPinned: ((Path) -> Unit)? = null,
    ) = LichVmLogFileWriter(
        ioDispatcher = StandardTestDispatcher(testScheduler),
        forcePathBased = forcePathBased,
        afterRootPinned = afterRootPinned,
    )

    @Test
    fun appendsChunksAndCreatesSubdirectories() =
        runTest {
            for (forcePathBased in listOf(false, true)) {
                val currentLogsDir = root.resolve("logs-append-$forcePathBased")
                val writer = writer(forcePathBased)
                val relative = "GS3-Arlend/2026/12/2026-12-22_06-15-00.xml"

                val first = writer.write(currentLogsDir.toString(), relative, encode("<log>first</log>".encodeToByteArray()))
                val second = writer.write(currentLogsDir.toString(), relative, encode("<log>second</log>".encodeToByteArray()))
                val target = currentLogsDir.resolve(relative)

                assertEquals(LichVmLogFileResult.Written, first, "strategy forcePathBased=$forcePathBased")
                assertEquals(LichVmLogFileResult.Written, second, "strategy forcePathBased=$forcePathBased")
                assertContentEquals(
                    "<log>first</log><log>second</log>".encodeToByteArray(),
                    Files.readAllBytes(target),
                )
            }
        }

    @Test
    fun pathBasedStrategyWritesWithoutSecureDirectoryStreams() =
        runTest {
            val writer = writer(forcePathBased = true)
            val relative = "GS3-Arlend/2026/12/2026-12-22_06-15-00.log"
            val payload = "path based append".encodeToByteArray()

            val result = writer.write(logsDir.toString(), relative, encode(payload))

            assertEquals(LichVmLogFileResult.Written, result)
            assertContentEquals(payload, Files.readAllBytes(logsDir.resolve(relative)))
        }

    @Test
    fun acceptsCaseInsensitiveAllowedExtensions() =
        runTest {
            for (forcePathBased in listOf(false, true)) {
                val currentLogsDir = root.resolve("logs-ext-$forcePathBased")
                val writer = writer(forcePathBased)

                val a = writer.write(currentLogsDir.toString(), "GS3-Arlend/2026/12/a.LOG", encode("a".encodeToByteArray()))
                val b = writer.write(currentLogsDir.toString(), "GS3-Arlend/2026/12/b.XML", encode("b".encodeToByteArray()))
                val c = writer.write(currentLogsDir.toString(), "GS3-Arlend/2026/12/c.Gz", encode("c".encodeToByteArray()))

                assertEquals(LichVmLogFileResult.Written, a)
                assertEquals(LichVmLogFileResult.Written, b)
                assertEquals(LichVmLogFileResult.Written, c)
                assertContentEquals("a".encodeToByteArray(), Files.readAllBytes(currentLogsDir.resolve("GS3-Arlend/2026/12/a.LOG")))
                assertContentEquals("b".encodeToByteArray(), Files.readAllBytes(currentLogsDir.resolve("GS3-Arlend/2026/12/b.XML")))
                assertContentEquals("c".encodeToByteArray(), Files.readAllBytes(currentLogsDir.resolve("GS3-Arlend/2026/12/c.Gz")))
            }
        }

    @Test
    fun blankLogsDirectoryIsIgnored() =
        runTest {
            val writer = writer(forcePathBased = false)

            val result = writer.write("   ", "GS3-Arlend/2026/12/a.xml", encode("data".encodeToByteArray()))

            assertEquals(LichVmLogFileResult.Skipped, result)
            assertFalse(Files.exists(logsDir))
        }

    @Test
    fun rejectsTraversalAndUnsafePaths() =
        runTest {
            for (forcePathBased in listOf(false, true)) {
                val currentLogsDir = root.resolve("logs-traversal-$forcePathBased")
                val writer = writer(forcePathBased)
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
                    val result = writer.write(currentLogsDir.toString(), path, payload)
                    assertIs<LichVmLogFileResult.Rejected>(result, "path should be rejected: $path")
                }

                assertFalse(Files.exists(root.resolve("evil.xml")))
                assertFalse(Files.exists(currentLogsDir.resolve("evil.xml")))
            }
        }

    @Test
    fun rejectsDisallowedExtensions() =
        runTest {
            for (forcePathBased in listOf(false, true)) {
                val currentLogsDir = root.resolve("logs-disallowed-$forcePathBased")
                val writer = writer(forcePathBased)
                val payload = encode("data".encodeToByteArray())

                assertIs<LichVmLogFileResult.Rejected>(
                    writer.write(currentLogsDir.toString(), "GS3-Arlend/2026/12/evil.exe", payload),
                )
                assertIs<LichVmLogFileResult.Rejected>(
                    writer.write(currentLogsDir.toString(), "GS3-Arlend/2026/12/evil.sh", payload),
                )
                assertFalse(Files.exists(currentLogsDir.resolve("GS3-Arlend/2026/12/evil.exe")))
                assertFalse(Files.exists(currentLogsDir.resolve("GS3-Arlend/2026/12/evil.sh")))
            }
        }

    @Test
    fun rejectsInvalidAndOversizedPayloads() =
        runTest {
            val writer = writer(forcePathBased = false)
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
    fun rejectsSymlinkedParentWithoutCreatingDirectoriesOutsideRoot() =
        runTest {
            for (forcePathBased in listOf(false, true)) {
                val base = Files.createDirectories(root.resolve("symlink-dir-$forcePathBased"))
                val currentLogsDir = Files.createDirectories(base.resolve("logs"))
                val outside = Files.createDirectories(base.resolve("outside"))
                val linkedDirectory = currentLogsDir.resolve("GS3-Arlend")
                if (runCatching { Files.createSymbolicLink(linkedDirectory, outside) }.isFailure) {
                    continue
                }
                val writer = writer(forcePathBased)

                val result =
                    writer.write(
                        currentLogsDir.toString(),
                        "GS3-Arlend/2026/12/a.xml",
                        encode("data".encodeToByteArray()),
                    )

                assertIs<LichVmLogFileResult.Rejected>(result)
                assertFalse(Files.exists(outside.resolve("2026")))
                assertFalse(Files.exists(outside.resolve("2026/12/a.xml")))
            }
        }

    @Test
    fun rejectsSymlinkedTargetWithoutChangingFileOutsideRoot() =
        runTest {
            for (forcePathBased in listOf(false, true)) {
                val base = Files.createDirectories(root.resolve("symlink-file-$forcePathBased"))
                val currentLogsDir = Files.createDirectories(base.resolve("logs/GS3-Arlend/2026/12"))
                val outside = Files.createDirectories(base.resolve("outside"))
                val outsideFile = Files.write(outside.resolve("outside.xml"), "original".encodeToByteArray())
                val linkedTarget = currentLogsDir.resolve("link.xml")
                if (runCatching { Files.createSymbolicLink(linkedTarget, outsideFile) }.isFailure) {
                    continue
                }
                val writer = writer(forcePathBased)

                val result =
                    writer.write(
                        base.resolve("logs").toString(),
                        "GS3-Arlend/2026/12/link.xml",
                        encode("written".encodeToByteArray()),
                    )

                assertIs<LichVmLogFileResult.Rejected>(result)
                assertContentEquals("original".encodeToByteArray(), Files.readAllBytes(outsideFile))
            }
        }

    @Test
    fun rejectsSymlinkedLogsRoot() =
        runTest {
            val real = Files.createDirectories(root.resolve("real-logs"))
            val link = root.resolve("logs-link")
            if (runCatching { Files.createSymbolicLink(link, real) }.isFailure) return@runTest
            for (forcePathBased in listOf(false, true)) {
                val writer = writer(forcePathBased)

                assertIs<LichVmLogFileResult.Rejected>(
                    writer.write(link.toString(), "GS3-Arlend/2026/12/a.xml", encode("data".encodeToByteArray())),
                )
                assertFalse(Files.exists(real.resolve("GS3-Arlend")))
            }
        }

    @Test
    fun pinnedRootKeepsWritesInsideTheVerifiedRootAfterPathReplacement() =
        runTest {
            for (forcePathBased in listOf(false, true)) {
                val base = Files.createDirectories(root.resolve("pinned-existing-$forcePathBased"))
                val currentLogsDir = Files.createDirectories(base.resolve("logs"))
                val outside = Files.createDirectories(base.resolve("outside"))
                val movedRoot = base.resolve("pinned-logs")
                val probe = base.resolve("probe-link")
                if (runCatching { Files.createSymbolicLink(probe, outside) }.isFailure) {
                    return@runTest
                }
                Files.delete(probe)

                val relative = "GS3-Arlend/2026/12/2026-12-22_06-15-00.xml"
                Files.createDirectories(currentLogsDir.resolve("GS3-Arlend/2026/12"))
                val writer =
                    writer(forcePathBased) { pinnedRoot ->
                        Files.move(pinnedRoot, movedRoot)
                        Files.createSymbolicLink(pinnedRoot, outside)
                    }
                val payload = "contained".encodeToByteArray()

                val result = writer.write(currentLogsDir.toString(), relative, encode(payload))

                if (forcePathBased || !supportsSecureDirectoryStreams()) {
                    assertIs<LichVmLogFileResult.Rejected>(result)
                    assertFalse(Files.exists(movedRoot.resolve(relative)))
                } else {
                    assertEquals(LichVmLogFileResult.Written, result)
                    assertContentEquals(payload, Files.readAllBytes(movedRoot.resolve(relative)))
                }
                assertFalse(Files.exists(outside.resolve(relative)))
                assertFalse(Files.exists(outside.resolve("GS3-Arlend")))
            }
        }

    @Test
    fun rejectsMissingSubdirCreationWhenRootIsReplacedBySymlink() =
        runTest {
            for (forcePathBased in listOf(false, true)) {
                val base = Files.createDirectories(root.resolve("pinned-missing-$forcePathBased"))
                val currentLogsDir = Files.createDirectories(base.resolve("logs"))
                val outside = Files.createDirectories(base.resolve("outside"))
                val movedRoot = base.resolve("pinned-logs")
                val probe = base.resolve("probe-link")
                if (runCatching { Files.createSymbolicLink(probe, outside) }.isFailure) {
                    return@runTest
                }
                Files.delete(probe)

                val writer =
                    writer(forcePathBased) { pinnedRoot ->
                        Files.move(pinnedRoot, movedRoot)
                        Files.createSymbolicLink(pinnedRoot, outside)
                    }
                val relative = "GS3-Arlend/2026/12/2026-12-22_06-15-00.xml"

                val result = writer.write(currentLogsDir.toString(), relative, encode("contained".encodeToByteArray()))

                assertIs<LichVmLogFileResult.Rejected>(result)
                assertFalse(Files.exists(outside.resolve("GS3-Arlend")))
                assertFalse(Files.exists(movedRoot.resolve("GS3-Arlend")))
            }
        }

    @Test
    fun rejectsContentUriAsLogsDirectory() =
        runTest {
            val writer = writer(forcePathBased = false)

            val result =
                writer.write(
                    "content://com.android.externalstorage.documents/tree/primary%3ALich",
                    "GS3-Arlend/2026/12/a.xml",
                    encode("data".encodeToByteArray()),
                )

            assertIs<LichVmLogFileResult.Rejected>(result)
        }

    @Test
    fun settingsHandlerSkipsWhenDirectoryIsBlank() =
        runTest {
            val writer = writer(forcePathBased = false)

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
