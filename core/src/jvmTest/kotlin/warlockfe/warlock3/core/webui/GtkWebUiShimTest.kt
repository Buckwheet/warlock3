package warlockfe.warlock3.core.webui

import java.nio.file.Files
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
}
