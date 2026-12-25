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
            dir.setWritable(true)
            dir.deleteRecursively()
        }
    }

    @Test
    fun `missing or malformed preferences fall back to all off`() =
        withTempDir { dir ->
            assertEquals(TelemetryPreferences(), TelemetryPreferencesStore(dir).preferences.value)

            val malformed =
                listOf(
                    "{not valid json",
                    """{"performanceMetrics":TRUE,"interactionTiming":true,"systemProfile":false,"attachDiagnostics":true}""",
                    """{"performanceMetrics":"true","interactionTiming":true}""",
                    """{"performanceMetrics":true,"interactionTiming":nope}""",
                    """{"performanceMetrics":true,"extra":true}""",
                )
            for (text in malformed) {
                File(dir, "telemetry-preferences.json").writeText(text)
                assertEquals(TelemetryPreferences(), TelemetryPreferencesStore(dir).preferences.value, text)
            }
        }

    @Test
    fun `round trip preserves each flag and all flags together`() =
        withTempDir { dir ->
            val expectedStates =
                listOf(
                    TelemetryPreferences(performanceMetrics = true),
                    TelemetryPreferences(interactionTiming = true),
                    TelemetryPreferences(systemProfile = true),
                    TelemetryPreferences(attachDiagnostics = true),
                    TelemetryPreferences(true, true, true, true),
                )
            for (expected in expectedStates) {
                TelemetryPreferencesStore(dir).update { expected }
                assertEquals(expected, TelemetryPreferencesStore(dir).preferences.value)
            }
        }

    @Test
    fun `ring buffer prunes oldest batches to stay under maxBytes without overwriting repeated ids`() =
        withTempDir { dir ->
            val buffer = TelemetryBatchRingBuffer(dir, maxBytes = 512)
            val first = buffer.save("same-id", "x".repeat(150))
            val second = buffer.save("same-id", "y".repeat(150))
            val third = buffer.save("same-id", "z".repeat(150))
            val fourth = buffer.save("same-id", "w".repeat(150))

            assertFalse(first.exists(), "oldest batch should have been pruned")
            assertTrue(second.exists() && third.exists() && fourth.exists())
            val total = dir.listFiles()!!.sumOf { it.length() }
            assertTrue(total <= 512, "directory bytes $total exceeded cap")
            assertEquals(listOf(fourth, third, second), buffer.list())
            assertEquals(listOf("y".repeat(150), "z".repeat(150), "w".repeat(150)), listOf(second, third, fourth).map { buffer.read(it) })
        }

    @Test
    fun `buffers on the same directory allocate distinct sequences`() =
        withTempDir { dir ->
            val firstBuffer = TelemetryBatchRingBuffer(dir)
            val secondBuffer = TelemetryBatchRingBuffer(dir)
            val first = firstBuffer.save("same-id", "one")
            val second = secondBuffer.save("same-id", "two")
            val third = firstBuffer.save("same-id", "three")

            assertEquals(listOf(third, second, first), firstBuffer.list())
            assertEquals(listOf("one", "two", "three"), listOf(first, second, third).map { firstBuffer.read(it) })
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
                TelemetryBatchRingBuffer(UndeletableFilesDir(dir), maxBytes = 300).save("b", "b".repeat(250))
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
            val failed = TelemetryBatchRingBuffer(UndeletableFilesDir(dir)).deleteAll()
            assertEquals(listOf(first.name), failed.map { it.name })
            assertTrue(first.exists(), "failed deletion must not be reported as deleted")
        }

    /** A directory view whose entries refuse deletion, for exercising failed-deletion reporting. */
    private class UndeletableFilesDir(
        path: File,
    ) : File(path.path) {
        private class Stuck(
            file: File,
        ) : File(file.path) {
            override fun delete(): Boolean = false
        }

        override fun listFiles(): Array<File>? = super.listFiles()?.map(::Stuck)?.toTypedArray()

        override fun listFiles(filter: FileFilter?): Array<File>? = super.listFiles(filter)?.map(::Stuck)?.toTypedArray()
    }
}
