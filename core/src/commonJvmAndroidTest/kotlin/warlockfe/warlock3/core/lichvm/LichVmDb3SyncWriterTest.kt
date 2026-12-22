package warlockfe.warlock3.core.lichvm

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LichVmDb3SyncWriterTest {
    private lateinit var root: Path

    @BeforeTest
    fun setUp() {
        root = Files.createTempDirectory("lichvm-sync-writer-test")
    }

    @AfterTest
    fun tearDown() {
        root.toFile().deleteRecursively()
    }

    @Test
    fun createsMissingTargetAndParentDirectories() =
        runTest {
            val writer = LichVmDb3SyncWriter(StandardTestDispatcher(testScheduler))
            val target = root.resolve("nested/data/lich.db3")
            val payload = sqliteBytes("remote")

            val result = writer.sync(settings(target), encode(payload))

            assertEquals(LichVmDb3SyncResult.Written, result)
            assertContentEquals(payload, Files.readAllBytes(target))
            assertFalse(Files.exists(target.resolveSibling("lich.db3.bak")))
        }

    @Test
    fun replacesExistingTargetAtomicallyAndBacksItUp() =
        runTest {
            val writer = LichVmDb3SyncWriter(StandardTestDispatcher(testScheduler))
            val target = root.resolve("lich.db3")
            val original = sqliteBytes("original")
            val replacement = sqliteBytes("replacement")
            Files.write(target, original)

            val result = writer.sync(settings(target), encode(replacement))

            assertEquals(LichVmDb3SyncResult.Written, result)
            assertContentEquals(replacement, Files.readAllBytes(target))
            assertContentEquals(original, Files.readAllBytes(target.resolveSibling("lich.db3.bak")))
            val leftovers =
                Files
                    .list(root)
                    .use { paths ->
                        paths.map { it.fileName.toString() }.toList()
                    }.filter { it.endsWith(".tmp") }
            assertTrue(leftovers.isEmpty(), "temporary files left behind: $leftovers")
        }

    @Test
    fun rejectsInvalidBase64WithoutTouchingTarget() =
        runTest {
            val writer = LichVmDb3SyncWriter(StandardTestDispatcher(testScheduler))
            val target = root.resolve("lich.db3")
            val original = sqliteBytes("original")
            Files.write(target, original)

            val result = writer.sync(settings(target), "not*valid*base64!")

            assertIs<LichVmDb3SyncResult.Rejected>(result)
            assertContentEquals(original, Files.readAllBytes(target))
            assertFalse(Files.exists(target.resolveSibling("lich.db3.bak")))
        }

    @Test
    fun rejectsNonSqlitePayloadWithoutTouchingTarget() =
        runTest {
            val writer = LichVmDb3SyncWriter(StandardTestDispatcher(testScheduler))
            val target = root.resolve("lich.db3")
            val original = sqliteBytes("original")
            Files.write(target, original)

            val result =
                writer.sync(
                    settings(target),
                    encode("this is not a sqlite database".encodeToByteArray()),
                )

            val rejected = assertIs<LichVmDb3SyncResult.Rejected>(result)
            assertTrue(rejected.message.contains("SQLite"))
            assertContentEquals(original, Files.readAllBytes(target))
            assertFalse(Files.exists(target.resolveSibling("lich.db3.bak")))
        }

    @Test
    fun rejectsPayloadOver32MiBWithoutTouchingTarget() =
        runTest {
            val writer = LichVmDb3SyncWriter(StandardTestDispatcher(testScheduler))
            val target = root.resolve("lich.db3")
            val original = sqliteBytes("original")
            Files.write(target, original)
            val oversized = ByteArray((LichVmUploadLimits.MAX_SYNC_DATABASE_BYTES + 1).toInt())
            SQLITE_HEADER.copyInto(oversized)

            val result = writer.sync(settings(target), encode(oversized))

            val rejected = assertIs<LichVmDb3SyncResult.Rejected>(result)
            assertTrue(rejected.message.contains("32 MiB"))
            assertContentEquals(original, Files.readAllBytes(target))
            assertFalse(Files.exists(target.resolveSibling("lich.db3.bak")))
        }

    @Test
    fun failsAndPreservesExistingTargetWhenAtomicReplacementIsUnsupported() =
        runTest {
            val target = root.resolve("lich.db3")
            val original = sqliteBytes("original")
            val replacement = sqliteBytes("replacement")
            Files.write(target, original)
            val absoluteTarget = target.toAbsolutePath()
            val writer =
                LichVmDb3SyncWriter(
                    ioDispatcher = StandardTestDispatcher(testScheduler),
                    moveAtomic = { source, destination ->
                        if (destination == absoluteTarget) {
                            throw AtomicMoveNotSupportedException(
                                source.toString(),
                                destination.toString(),
                                "atomic move unsupported",
                            )
                        }
                        Files.move(
                            source,
                            destination,
                            StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING,
                        )
                    },
                )

            val result = writer.sync(settings(target), encode(replacement))

            val failed = assertIs<LichVmDb3SyncResult.Failed>(result)
            assertTrue(failed.message.contains("atomic", ignoreCase = true))
            assertContentEquals(original, Files.readAllBytes(target))
            val leftovers =
                Files
                    .list(root)
                    .use { paths ->
                        paths.map { it.fileName.toString() }.toList()
                    }.filter { it.endsWith(".tmp") }
            assertTrue(leftovers.isEmpty(), "temporary files left behind: $leftovers")
        }

    @Test
    fun concurrentSyncsBackUpTheVersionActuallyReplaced() =
        runTest {
            val target = root.resolve("lich.db3")
            val original = sqliteBytes("original")
            val first = sqliteBytes("first-session")
            val second = sqliteBytes("second-session")
            Files.write(target, original)
            val writer =
                LichVmDb3SyncWriter(
                    ioDispatcher = Dispatchers.IO,
                    moveAtomic = { source, destination ->
                        // Widen the window between reading the existing file and replacing it so
                        // unsynchronized writers race here instead of differing only by chance.
                        Thread.sleep(200)
                        Files.move(
                            source,
                            destination,
                            StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING,
                        )
                    },
                )
            val start = CompletableDeferred<Unit>()
            val firstWrite =
                async(Dispatchers.Default) {
                    start.await()
                    writer.write(target.toString(), encode(first))
                }
            val secondWrite =
                async(Dispatchers.Default) {
                    start.await()
                    writer.write(target.toString(), encode(second))
                }
            start.complete(Unit)

            assertEquals(LichVmDb3SyncResult.Written, firstWrite.await())
            assertEquals(LichVmDb3SyncResult.Written, secondWrite.await())
            val finalBytes = Files.readAllBytes(target)
            val backupBytes = Files.readAllBytes(target.resolveSibling("lich.db3.bak"))
            assertFalse(
                backupBytes.contentEquals(original),
                "a concurrent replacement was overwritten without being backed up",
            )
            assertTrue(
                (finalBytes.contentEquals(first) && backupBytes.contentEquals(second)) ||
                    (finalBytes.contentEquals(second) && backupBytes.contentEquals(first)),
                "target and .bak must hold the two replaced versions",
            )
        }

    @Test
    fun skipsWhenSyncIsDisabledOrPathIsBlank() =
        runTest {
            val writer = LichVmDb3SyncWriter(StandardTestDispatcher(testScheduler))
            val target = root.resolve("lich.db3")

            assertEquals(
                LichVmDb3SyncResult.Skipped,
                writer.sync(LichVmDb3SyncSettings(enabled = false, databasePath = target.toString()), encode(sqliteBytes("x"))),
            )
            assertEquals(
                LichVmDb3SyncResult.Skipped,
                writer.sync(LichVmDb3SyncSettings(enabled = true, databasePath = "   "), encode(sqliteBytes("x"))),
            )
            assertFalse(Files.exists(target))
        }

    private fun settings(path: Path) = LichVmDb3SyncSettings(enabled = true, databasePath = path.toString())

    private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun sqliteBytes(label: String): ByteArray = SQLITE_HEADER + label.encodeToByteArray()

    private companion object {
        val SQLITE_HEADER = "SQLite format 3\u0000".encodeToByteArray()
    }
}
