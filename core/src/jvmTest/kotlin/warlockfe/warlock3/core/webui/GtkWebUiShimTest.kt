package warlockfe.warlock3.core.webui

import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GtkWebUiShimTest {
    @Test
    fun extractShimToWritesShimResource() {
        val directory = Files.createTempDirectory("gtk-webui-shim-test")
        try {
            val shim = GtkWebUiShim.extractShimTo(directory)
            assertEquals(directory.resolve("gtk_webui_shim.rb"), shim)
            val content = String(Files.readAllBytes(shim))
            assertTrue(content.isNotEmpty())
            assertTrue(content.contains("module Gtk"))
            assertTrue(content.contains("class Builder"))
            assertTrue(content.contains("WARLOCK_WEBUI_URL="))
        } finally {
            Files.walk(directory).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun extractShimToDefinesMapRenderingClasses() {
        val content =
            GtkWebUiShim::class.java
                .getResourceAsStream("/warlock/gtk_webui_shim.rb")!!
                .use { it.readBytes().toString(Charsets.UTF_8) }
        assertTrue(content.contains("module Cairo"))
        assertTrue(content.contains("class ImageSurface"))
        assertTrue(content.contains("module GdkPixbuf"))
        assertTrue(content.contains("class Pixbuf"))
        assertTrue(content.contains("class Layout"))
        assertTrue(content.contains("class EventBox"))
    }

    @Test
    fun extractShimToOverwritesStaleCopy() {
        val directory = Files.createTempDirectory("gtk-webui-shim-test")
        try {
            val stale = directory.resolve("gtk_webui_shim.rb")
            Files.write(stale, "stale".toByteArray())
            val shim = GtkWebUiShim.extractShimTo(directory)
            assertEquals(stale, shim)
            assertTrue(String(Files.readAllBytes(shim)).contains("module Gtk"))
        } finally {
            Files.walk(directory).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun parseWebUiUrlAcceptsLoopbackEndpoint() {
        assertEquals(
            "ws://127.0.0.1:54321/ws",
            GtkWebUiShim.parseWebUiUrl("WARLOCK_WEBUI_URL=ws://127.0.0.1:54321/ws"),
        )
        assertEquals(
            "ws://localhost:9000/ws",
            GtkWebUiShim.parseWebUiUrl("WARLOCK_WEBUI_URL=ws://localhost:9000/ws\n"),
        )
    }

    @Test
    fun parseWebUiUrlRejectsNonLoopbackAndUnrelatedLines() {
        assertNull(GtkWebUiShim.parseWebUiUrl("WARLOCK_WEBUI_URL=ws://evil.example.com/ws"))
        assertNull(GtkWebUiShim.parseWebUiUrl("hello"))
    }

    @Test
    fun extractShimToAtomicallyPublishesUnderConcurrentCalls() {
        val expectedBytes =
            GtkWebUiShim::class.java
                .getResourceAsStream("/warlock/gtk_webui_shim.rb")!!
                .use { it.readBytes() }
        val staleBytes = "stale".toByteArray()
        val executor = Executors.newFixedThreadPool(6)
        try {
            repeat(15) {
                val directory = Files.createTempDirectory("gtk-webui-shim-concurrent")
                try {
                    val target = directory.resolve("gtk_webui_shim.rb")
                    Files.write(target, staleBytes)
                    val startGate = CountDownLatch(1)
                    val done = AtomicBoolean(false)
                    val failures = CopyOnWriteArrayList<Throwable>()

                    val writers =
                        List(4) {
                            executor.submit {
                                try {
                                    startGate.await()
                                    val shim = GtkWebUiShim.extractShimTo(directory)
                                    assertEquals(target, shim)
                                } catch (t: Throwable) {
                                    failures += t
                                }
                            }
                        }
                    val readers =
                        List(2) {
                            executor.submit {
                                try {
                                    startGate.await()
                                    while (!done.get()) {
                                        val bytes = Files.readAllBytes(target)
                                        assertTrue(
                                            bytes.contentEquals(staleBytes) || bytes.contentEquals(expectedBytes),
                                            "Observed incomplete shim of ${bytes.size} bytes",
                                        )
                                    }
                                } catch (t: Throwable) {
                                    failures += t
                                }
                            }
                        }

                    startGate.countDown()
                    writers.forEach { it.get(5, TimeUnit.SECONDS) }
                    done.set(true)
                    readers.forEach { it.get(5, TimeUnit.SECONDS) }
                    assertTrue(failures.isEmpty(), "Concurrent extraction failed: $failures")

                    val entries = Files.list(directory).use { stream -> stream.toList() }
                    assertEquals(listOf(target), entries)
                    assertTrue(Files.readAllBytes(target).contentEquals(expectedBytes))
                } finally {
                    Files.walk(directory).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
