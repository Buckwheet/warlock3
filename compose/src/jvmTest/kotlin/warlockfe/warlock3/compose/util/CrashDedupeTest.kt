package warlockfe.warlock3.compose.util

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.io.files.SystemFileSystem
import warlockfe.warlock3.compose.crash.CrashReporting
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.time.LocalDate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** #272: every kind of crash reaches us once. The sink is in memory; nothing is sent. */
class CrashDedupeTest {
    private fun withDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("crash-dedupe-test").toFile()
        runCatching { block(dir) }.also { dir.deleteRecursively() }.getOrThrow()
    }

    private class Capture {
        val bodies = mutableListOf<String>()
        val transport: (String, ByteArray) -> Boolean = { _, body ->
            bodies += GZIPInputStream(body.inputStream()).bufferedReader().use { it.readText() }
            true
        }
    }

    private fun repeatedOf(json: String): Int? =
        Regex("\"repeated\":(\\d+)")
            .find(json)
            ?.groupValues
            ?.get(1)
            ?.toInt()

    @Test
    fun `the same crash a hundred times is sent once and the next launch carries the repeat count`() =
        withDir { dir ->
            val countFile = File(dir, "crash-reports/crash-daily-count")
            val cap = Capture()
            // One instance, so every crash has the same fingerprint: type and top frames included.
            val err = IllegalStateException("boom")
            val first = SentryCrashReporter("desktop", "1.2.3", true, crashCountFile = countFile, transport = cap.transport)
            var saved = 0
            repeat(100) { first.report(err) { _, _ -> saved++ } }
            assertEquals(100, saved, "every crash that is not sent is still saved on the computer")
            assertEquals(1, cap.bodies.size, "the same crash is sent once in a launch")

            val second = SentryCrashReporter("desktop", "1.2.3", true, crashCountFile = countFile, transport = cap.transport)
            second.report(err) { _, _ -> }
            assertEquals(2, cap.bodies.size)
            assertEquals(99, repeatedOf(cap.bodies[1]), "the next sent crash carries the number that was not")

            val third = SentryCrashReporter("desktop", "1.2.3", true, crashCountFile = countFile, transport = cap.transport)
            third.report(err) { _, _ -> }
            assertEquals(3, cap.bodies.size)
            assertFalse(cap.bodies[2].contains("\"repeated\""), "the count restarts after a send")

            val fourth = SentryCrashReporter("desktop", "1.2.3", true, crashCountFile = countFile, transport = cap.transport)
            var fourthSaved = 0
            fourth.report(err) { _, _ -> fourthSaved++ }
            assertEquals(3, cap.bodies.size, "at most 3 in a day from one computer")
            assertEquals(1, fourthSaved)
        }

    @Test
    fun `thirty different crashes send at most twenty in a day and save the rest`() =
        withDir { dir ->
            val countFile = File(dir, "crash-reports/crash-daily-count")
            val cap = Capture()
            val reporter = SentryCrashReporter("desktop", "1.2.3", true, crashCountFile = countFile, transport = cap.transport)
            val errors =
                listOf(
                    IllegalStateException("e"),
                    IllegalArgumentException("e"),
                    NullPointerException("e"),
                    ArithmeticException("e"),
                    IndexOutOfBoundsException("e"),
                    NumberFormatException("e"),
                    ClassCastException("e"),
                    UnsupportedOperationException("e"),
                    ConcurrentModificationException("e"),
                    NegativeArraySizeException("e"),
                    InterruptedException("e"),
                    CloneNotSupportedException("e"),
                    InstantiationException("e"),
                    IllegalAccessException("e"),
                    ClassNotFoundException("e"),
                    StackOverflowError("e"),
                    OutOfMemoryError("e"),
                    NoClassDefFoundError("e"),
                    ExceptionInInitializerError(Throwable("x")),
                    UnsatisfiedLinkError("e"),
                    java.io.FileNotFoundException("e"),
                    java.io.EOFException("e"),
                    java.io.InvalidObjectException("e"),
                    java.io.UnsupportedEncodingException("e"),
                    java.net.MalformedURLException("e"),
                    java.net.UnknownHostException("e"),
                    java.nio.file.InvalidPathException("p", "r"),
                    java.nio.file.FileSystemNotFoundException(),
                    java.nio.file.DirectoryNotEmptyException("p"),
                    java.nio.file.ProviderNotFoundException("p"),
                )
            assertEquals(30, errors.map { it::class.java.name }.distinct().size)
            var saved = 0
            errors.forEach { reporter.report(it) { _, _ -> saved++ } }
            assertEquals(30, saved)
            assertEquals(20, cap.bodies.size, "all kinds together: at most 20 in a day")
        }

    @Test
    fun `a broken, huge or locked count file still sends and never waits`() =
        withDir { dir ->
            val countFile = File(dir, "crash-reports/crash-daily-count").apply { parentFile?.mkdirs() }
            val cap = Capture()

            countFile.writeText("this is not a count file at all")
            SentryCrashReporter("desktop", "1.2.3", true, crashCountFile = countFile, transport = cap.transport)
                .report(IllegalStateException("broken")) { _, _ -> }
            assertEquals(1, cap.bodies.size, "a broken count file fails open")

            // Bigger than the bounded read: still sent, and the file work stays far under 100 ms.
            countFile.writeText("junk line that is not a count\n".repeat(20_000))
            val huge = SentryCrashReporter("desktop", "1.2.3", true, crashCountFile = countFile, transport = cap.transport)
            val elapsedMs =
                measure {
                    huge.report(IllegalStateException("huge")) { _, _ -> }
                }
            assertTrue(elapsedMs < 100, "the count file took $elapsedMs ms")
            assertEquals(2, cap.bodies.size)

            // Locked by another handle: the crash is sent at once, it never waits for the lock.
            RandomAccessFile(countFile, "rw").use { holder ->
                holder.channel.lock().use {
                    val locked = SentryCrashReporter("desktop", "1.2.3", true, crashCountFile = countFile, transport = cap.transport)
                    val lockedMs = measure { locked.report(IllegalStateException("locked")) { _, _ -> } }
                    assertTrue(lockedMs < 100, "a locked count file took $lockedMs ms")
                }
            }
            assertEquals(3, cap.bodies.size, "a locked count file fails open")
        }

    private inline fun measure(block: () -> Unit): Long {
        val t0 = System.nanoTime()
        block()
        return (System.nanoTime() - t0) / 1_000_000L
    }

    @Test
    fun `the next day starts fresh`() =
        withDir { dir ->
            val countFile = File(dir, "crash-reports/crash-daily-count").apply { parentFile?.mkdirs() }
            val cap = Capture()
            val err = IllegalStateException("boom")
            val today = LocalDate.now().toString()

            // Today's 20 are used up: nothing goes out.
            countFile.writeText("$today\ntotal 20\n")
            SentryCrashReporter("desktop", "1.2.3", true, crashCountFile = countFile, transport = cap.transport)
                .report(err) { _, _ -> }
            assertEquals(0, cap.bodies.size)

            // The same counts under yesterday's date: the day restarted at zero.
            countFile.writeText("${LocalDate.now().minusDays(1)}\ntotal 20\n")
            SentryCrashReporter("desktop", "1.2.3", true, crashCountFile = countFile, transport = cap.transport)
                .report(err) { _, _ -> }
            assertEquals(1, cap.bodies.size)
        }

    @Test
    fun `without consent nothing is sent and nothing is counted`() {
        withDir { dir ->
            val config = File(dir, "config").apply { mkdirs() }
            val data = File(dir, "data").apply { mkdirs() }
            val countFile = File(data, "crash-reports/crash-daily-count")
            val cap = Capture()
            val reporter = SentryCrashReporter("desktop", "1.2.3", true, crashCountFile = countFile, transport = cap.transport)
            val worker = Executors.newSingleThreadExecutor()
            try {
                val reporting = CrashReporting(config.path, data.path, SystemFileSystem, reporter, worker.asCoroutineDispatcher())
                reporting.setConsent(false)
                worker.submit {}.get(5, TimeUnit.SECONDS)
                val err = IllegalStateException("no consent")
                reporting.reportCrash(err, 1_000)
                assertEquals(0, cap.bodies.size)
                assertFalse(countFile.exists(), "nothing is counted without consent")

                reporting.setConsent(true)
                worker.submit {}.get(5, TimeUnit.SECONDS)
                reporting.reportCrash(err, 1_000)
                assertEquals(1, cap.bodies.size)
                assertTrue(countFile.exists())
            } finally {
                worker.shutdownNow()
            }
        }
    }
}
