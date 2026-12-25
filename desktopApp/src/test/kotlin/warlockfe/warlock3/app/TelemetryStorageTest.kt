package warlockfe.warlock3.app

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TelemetryStorageTest {
    private fun tempDir(): File = Files.createTempDirectory("telemetry-storage-test").toFile()

    @Test
    fun `missing preferences file defaults to all off`() {
        val dir = tempDir()
        try {
            val store = TelemetryPreferencesStore(dir)
            assertEquals(
                TelemetryPreferences(
                    performanceMetrics = false,
                    interactionTiming = false,
                    systemProfile = false,
                    attachDiagnostics = false,
                ),
                store.preferences.value,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `corrupt preferences file falls back to all off`() {
        val dir = tempDir()
        try {
            val file = File(dir, "telemetry-preferences.json")
            file.writeText("{not valid json")
            val store = TelemetryPreferencesStore(dir)
            assertEquals(TelemetryPreferences(), store.preferences.value)
            assertFalse(store.preferences.value.performanceMetrics)
            assertFalse(store.preferences.value.interactionTiming)
            assertFalse(store.preferences.value.systemProfile)
            assertFalse(store.preferences.value.attachDiagnostics)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `non-literal boolean flag falls back to all off`() {
        val dir = tempDir()
        try {
            val file = File(dir, "telemetry-preferences.json")
            file.writeText(
                """{"performanceMetrics":TRUE,"interactionTiming":true,"systemProfile":false,"attachDiagnostics":true}""",
            )
            val store = TelemetryPreferencesStore(dir)
            assertEquals(TelemetryPreferences(), store.preferences.value)
            assertFalse(store.preferences.value.performanceMetrics)
            assertFalse(store.preferences.value.interactionTiming)
            assertFalse(store.preferences.value.systemProfile)
            assertFalse(store.preferences.value.attachDiagnostics)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `string boolean flag falls back to all off`() {
        val dir = tempDir()
        try {
            val file = File(dir, "telemetry-preferences.json")
            file.writeText("""{"performanceMetrics":"true","interactionTiming":true}""")
            val store = TelemetryPreferencesStore(dir)
            assertEquals(TelemetryPreferences(), store.preferences.value)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `save then reload preserves all four flags`() {
        val dir = tempDir()
        try {
            val store = TelemetryPreferencesStore(dir)
            store.update {
                it.copy(
                    performanceMetrics = true,
                    interactionTiming = true,
                    systemProfile = true,
                    attachDiagnostics = true,
                )
            }
            assertTrue(store.preferences.value == TelemetryPreferences(true, true, true, true))

            val reloaded = TelemetryPreferencesStore(dir)
            assertEquals(TelemetryPreferences(true, true, true, true), reloaded.preferences.value)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `ring buffer saves, lists newest first, and enforces max bytes`() {
        val dir = tempDir()
        try {
            val buffer = TelemetryBatchRingBuffer(dir, maxBytes = 512)
            val first = buffer.save("a", "x".repeat(150))
            val second = buffer.save("b", "y".repeat(150))
            val third = buffer.save("c", "z".repeat(150))
            val fourth = buffer.save("d", "w".repeat(150))

            assertFalse(first.exists(), "oldest batch should have been pruned")
            assertTrue(second.exists())
            assertTrue(third.exists())
            assertTrue(fourth.exists())

            val total = dir.listFiles()!!.sumOf { it.length() }
            assertTrue(total <= 512, "directory bytes $total exceeded cap")

            assertEquals(listOf(fourth, third, second), buffer.list())
            assertEquals("w".repeat(150), buffer.read(fourth))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `batch larger than the cap is rejected without writing or evicting`() {
        val dir = tempDir()
        try {
            val buffer = TelemetryBatchRingBuffer(dir, maxBytes = 300)
            val first = buffer.save("a", "a".repeat(140))
            val second = buffer.save("b", "b".repeat(140))

            assertFailsWith<IllegalArgumentException> {
                buffer.save("big", "z".repeat(400))
            }

            assertTrue(first.exists(), "existing batch must be preserved on rejection")
            assertTrue(second.exists(), "existing batch must be preserved on rejection")
            assertEquals(listOf(second, first), buffer.list())
            val total = dir.listFiles()!!.sumOf { it.length() }
            assertTrue(total <= 300, "directory bytes $total exceeded cap")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `oversized batch on an empty directory writes nothing`() {
        val dir = tempDir()
        try {
            val buffer = TelemetryBatchRingBuffer(dir, maxBytes = 100)
            assertFailsWith<IllegalArgumentException> {
                buffer.save("big", "x".repeat(500))
            }
            assertTrue(buffer.list().isEmpty())
            assertTrue(dir.listFiles()?.isEmpty() ?: true)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `repeated ids do not overwrite earlier batches`() {
        val dir = tempDir()
        try {
            val buffer = TelemetryBatchRingBuffer(dir, maxBytes = 5L * 1024L * 1024L)
            val first = buffer.save("same-id", "one")
            val second = buffer.save("same-id", "two")
            val third = TelemetryBatchRingBuffer(dir, maxBytes = 5L * 1024L * 1024L).save("same-id", "three")

            assertEquals(3, buffer.list().size)
            assertEquals("one", buffer.read(first))
            assertEquals("two", buffer.read(second))
            assertEquals("three", buffer.read(third))
            assertEquals(listOf(third, second, first), buffer.list())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `two already-open buffers on the same empty directory do not overwrite each other`() {
        val dir = tempDir()
        try {
            val firstBuffer = TelemetryBatchRingBuffer(dir, maxBytes = 5L * 1024L * 1024L)
            val secondBuffer = TelemetryBatchRingBuffer(dir, maxBytes = 5L * 1024L * 1024L)

            val first = firstBuffer.save("same-id", "one")
            val second = secondBuffer.save("same-id", "two")
            val third = firstBuffer.save("same-id", "three")

            assertEquals(listOf(third, second, first), firstBuffer.list())
            assertEquals(3, secondBuffer.list().size)
            assertEquals("one", firstBuffer.read(first))
            assertEquals("two", secondBuffer.read(second))
            assertEquals("three", secondBuffer.read(third))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `deleteAll empties the directory`() {
        val dir = tempDir()
        try {
            val buffer = TelemetryBatchRingBuffer(dir)
            buffer.save("a", "{}")
            buffer.save("b", "{}")
            assertTrue(buffer.list().isNotEmpty())
            buffer.deleteAll()
            assertTrue(buffer.list().isEmpty())
            assertTrue(dir.listFiles()!!.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }
}
