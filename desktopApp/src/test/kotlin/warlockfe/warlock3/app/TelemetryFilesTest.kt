package warlockfe.warlock3.app

import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TelemetryFilesTest {
    @Test
    fun `writeAtomically replaces the content`() {
        val dir = Files.createTempDirectory("telemetry-files-test").toFile()
        try {
            val target = java.io.File(dir, "snapshot.json")
            writeAtomically(target, "a")
            writeAtomically(target, "b")
            assertEquals("b", target.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `writeAtomically leaves no temp file behind`() {
        val dir = Files.createTempDirectory("telemetry-files-test").toFile()
        try {
            val target = java.io.File(dir, "snapshot.json")
            writeAtomically(target, "x")
            val names = dir.listFiles()!!.map { it.name }.toList()
            assertEquals(listOf(target.name), names)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `writeAtomically retries while a reader holds the target open`() {
        val dir = Files.createTempDirectory("telemetry-files-test").toFile()
        try {
            val target = java.io.File(dir, "snapshot.json")
            writeAtomically(target, "old")
            val reader =
                thread(isDaemon = true) {
                    val input = java.io.FileInputStream(target)
                    try {
                        Thread.sleep(100)
                    } finally {
                        input.close()
                    }
                }
            Thread.sleep(20)
            writeAtomically(target, "new")
            reader.join(10_000)
            assertEquals("new", target.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a reader never sees a partial file`() {
        val dir = Files.createTempDirectory("telemetry-files-test").toFile()
        try {
            val target = java.io.File(dir, "snapshot.json")
            val pad = "x".repeat(1024 * 1024 - 16)
            writeAtomically(target, "{\"n\":0,\"pad\":\"$pad\"}")
            val stop = AtomicBoolean(false)
            val readerError = AtomicReference<Throwable?>(null)
            val successfulReads = AtomicInteger(0)
            val reader =
                thread(isDaemon = true) {
                    while (!stop.get()) {
                        try {
                            Json.parseToJsonElement(target.readText())
                            successfulReads.incrementAndGet()
                        } catch (ignored: java.io.IOException) {
                            // Windows: the file is briefly locked during the rename; a refused open is not a partial read
                        } catch (t: Throwable) {
                            readerError.compareAndSet(null, t)
                        }
                    }
                }
            repeat(200) { i ->
                writeAtomically(target, "{\"n\":$i,\"pad\":\"$pad\"}")
            }
            stop.set(true)
            reader.join(10_000)
            assertTrue(readerError.get() == null, "reader saw partial file: ${readerError.get()}")
            assertTrue(successfulReads.get() >= 1, "reader made no successful read")
        } finally {
            dir.deleteRecursively()
        }
    }
}
