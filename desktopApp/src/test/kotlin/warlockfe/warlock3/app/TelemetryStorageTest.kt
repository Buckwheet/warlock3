package warlockfe.warlock3.app

import java.io.File
import java.io.FileFilter
import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TelemetryStorageTest {
    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("telemetry-storage-test").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `missing or malformed preferences fall back to all off`() =
        withTempDir { dir ->
            val allOff = TelemetryPreferences(false, false, false, false)
            assertEquals(allOff, TelemetryPreferencesStore(dir).preferences.value)

            val malformed =
                listOf(
                    "{not valid json",
                    """{"performanceMetrics":TRUE,"interactionTiming":true,"systemProfile":false,"attachDiagnostics":true}""",
                    """{"performanceMetrics":"true","interactionTiming":true}""",
                    """{"performanceMetrics":true,"interactionTiming":nope}""",
                    """{"performanceMetrics":nope,"performanceMetrics":true}""",
                    """{"performanceMetrics":"nope","performanceMetrics":true}""",
                    """{"performanceMetrics":false,"performanceMetrics":true}""",
                    """{"performanceMetrics":true "interactionTiming":true}""",
                    """{"performanceMetrics":true,"extra":true}""",
                )
            for (text in malformed) {
                File(dir, "telemetry-preferences.json").writeText(text)
                assertEquals(allOff, TelemetryPreferencesStore(dir).preferences.value, text)
            }
        }

    @Test
    fun `round trip preserves each flag and all flags together`() =
        withTempDir { dir ->
            listOf(
                TelemetryPreferences(performanceMetrics = true),
                TelemetryPreferences(interactionTiming = true),
                TelemetryPreferences(systemProfile = true),
                TelemetryPreferences(attachDiagnostics = true),
                TelemetryPreferences(true, true, true, true),
            ).forEach { expected ->
                TelemetryPreferencesStore(dir).update { expected }
                assertEquals(expected, TelemetryPreferencesStore(dir).preferences.value)
            }
        }

    @Test
    fun `ring buffer prunes oldest batches to stay under maxBytes without overwriting repeated ids`() =
        withTempDir { dir ->
            val buffer = TelemetryBatchRingBuffer(dir, maxBytes = 512)
            val saved = listOf("x", "y", "z", "w").map { buffer.save("same-id", it.repeat(150)) }
            assertFalse(saved[0].exists(), "oldest batch should have been pruned")
            assertTrue(saved.drop(1).all { it.exists() })
            val total = dir.listFiles()!!.sumOf { it.length() }
            assertTrue(total <= 512, "directory bytes $total exceeded cap")
            assertEquals(saved.drop(1).reversed(), buffer.list())
            assertEquals(listOf("y", "z", "w").map { it.repeat(150) }, saved.drop(1).map { buffer.read(it) })
        }

    @Test
    fun `buffers on the same directory allocate distinct sequences`() =
        withTempDir { dir ->
            val firstBuffer = TelemetryBatchRingBuffer(dir)
            val secondBuffer = TelemetryBatchRingBuffer(dir)
            val saved =
                listOf(
                    firstBuffer.save("same-id", "one"),
                    secondBuffer.save("same-id", "two"),
                    firstBuffer.save("same-id", "three"),
                )
            assertEquals(saved.reversed(), firstBuffer.list())
            assertEquals(listOf("one", "two", "three"), saved.map { firstBuffer.read(it) })
        }

    @Test
    fun `batch larger than the cap is rejected without writing or evicting`() =
        withTempDir { dir ->
            val buffer = TelemetryBatchRingBuffer(dir, maxBytes = 300)
            val first = buffer.save("a", "a".repeat(140))
            val second = buffer.save("b", "b".repeat(140))
            assertFailsWith<IllegalArgumentException> { buffer.save("big", "z".repeat(400)) }
            assertEquals(listOf(second, first), buffer.list())
            assertTrue(dir.listFiles()!!.sumOf { it.length() } <= 300)
            val empty = TelemetryBatchRingBuffer(File(dir, "empty"), maxBytes = 100)
            assertFailsWith<IllegalArgumentException> { empty.save("big", "x".repeat(500)) }
            assertTrue(empty.list().isEmpty())
        }

    @Test
    fun `save fails and drops the new copy when pruning cannot free space`() =
        withTempDir { dir ->
            val first = TelemetryBatchRingBuffer(dir, maxBytes = 300).save("a", "a".repeat(140))
            assertFailsWith<IOException> {
                TelemetryBatchRingBuffer(FaultyDir(dir, allowDelete = false), maxBytes = 300).save("b", "b".repeat(250))
            }
            assertEquals(listOf(first), dir.listFiles()!!.toList())
        }

    @Test
    fun `deleteAll empties the directory and reports entries it cannot delete`() =
        withTempDir { dir ->
            val buffer = TelemetryBatchRingBuffer(dir)
            buffer.save("a", "{}")
            buffer.save("b", "{}")
            assertTrue(buffer.deleteAll().isEmpty())
            assertTrue(dir.listFiles()!!.isEmpty())
            val first = buffer.save("a", "{}")
            val failed = TelemetryBatchRingBuffer(FaultyDir(dir, allowDelete = false)).deleteAll()
            assertEquals(listOf(first.name), failed.map { it.name })
            assertTrue(first.exists(), "failed deletion must not be reported as deleted")

            assertTrue(TelemetryBatchRingBuffer(File(dir, "missing")).deleteAll().isEmpty())
            assertTrue(dir.listFiles()!!.isNotEmpty(), "missing-dir no-op must not touch other dirs")
            assertFailsWith<IOException> {
                TelemetryBatchRingBuffer(FaultyDir(dir, failListAfter = 0)).deleteAll()
            }
            assertTrue(first.exists(), "unlistable directory must not look cleared")
        }

    @Test
    fun `save rejects sequence exhaustion instead of reusing an earlier prefix`() =
        withTempDir { dir ->
            val last = File(dir, "9999999999-same-id.json")
            last.writeText("last")
            val buffer = TelemetryBatchRingBuffer(dir)
            assertFailsWith<IOException> { buffer.save("same-id", "overflow") }
            assertEquals(listOf(last), dir.listFiles()!!.toList())
            assertEquals("last", last.readText())
        }

    @Test
    fun `save rejects existing prefix beyond the filename format`() =
        withTempDir { dir ->
            val overflow = File(dir, "10000000000-same-id.json")
            overflow.writeText("overflow")
            assertFailsWith<IOException> { TelemetryBatchRingBuffer(dir).save("same-id", "new") }
            assertEquals(listOf(overflow), dir.listFiles()!!.toList())
            assertEquals("overflow", overflow.readText())
        }

    @Test
    fun `save fails without writing when directory listing fails`() =
        withTempDir { dir ->
            val first = TelemetryBatchRingBuffer(dir, maxBytes = 300).save("same-id", "one")
            for (after in listOf(0, 1)) {
                assertFailsWith<IOException> {
                    TelemetryBatchRingBuffer(FaultyDir(dir, failListAfter = after), maxBytes = 300).save("same-id", "two")
                }
            }
            assertEquals(listOf(first), dir.listFiles()!!.toList())
            assertEquals("one", first.readText())
        }

    private class StuckFile(
        file: File,
    ) : File(file.path) {
        override fun delete() = false
    }

    /** Directory wrapper that simulates unreadable listings or undeletable entries. */
    private class FaultyDir(
        path: File,
        private val failListAfter: Int = Int.MAX_VALUE,
        private val allowDelete: Boolean = true,
    ) : File(path.path) {
        private var calls = 0

        private fun wrap(files: Array<File>?): Array<File>? {
            if (calls++ >= failListAfter) return null
            return if (allowDelete) files else files?.map(::StuckFile)?.toTypedArray()
        }

        override fun listFiles(): Array<File>? = wrap(super.listFiles())

        override fun listFiles(filter: FileFilter?): Array<File>? = wrap(super.listFiles(filter))
    }
}
