package warlockfe.warlock3.core.webui

import org.junit.Assume.assumeTrue
import java.io.IOException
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

    @Test
    fun rubyShimSupportsWidgetMethodsAndNormalizedSignals() {
        runRubyShimScript(
            """
            load ARGV[0]
            failures = []
            check = ->(name, ok) { failures << name unless ok }

            label = Gtk::Label.new('x')
            label.set_sensitive(false)
            check.call('set_sensitive(false)', !label.sensitive?)
            label.set_sensitive(true)
            check.call('set_sensitive(true)', label.sensitive?)

            window = Gtk::Window.new('keep')
            check.call('keep_above defaults false', window.keep_above == false)
            window.keep_above = true
            check.call('keep_above=', window.keep_above == true)
            window.set_keep_above(false)
            check.call('set_keep_above(false)', window.keep_above == false)
            window.set_keep_above(1)
            check.call('set_keep_above(truthy)', window.keep_above == true)

            fired = []
            button = Gtk::Button.new
            button.signal_connect('delete_event') { fired << :delete }
            button.emit('delete-event')
            check.call('delete_event fires on delete-event', fired == [:delete])
            button.emit('focus-out-event')
            check.call('negative control stays silent', fired == [:delete])

            fired_hyphen = []
            hyphen = Gtk::Button.new
            hyphen.signal_connect('delete-event') { fired_hyphen << :delete }
            hyphen.emit('delete_event')
            check.call('delete-event fires on delete_event', fired_hyphen == [:delete])
            hyphen.emit('focus-out-event')
            check.call('hyphen negative control stays silent', fired_hyphen == [:delete])

            fired.clear
            other = Gtk::Button.new
            other.signal_connect('focus_out_event') { fired << :focus }
            other.emit('focus-out-event')
            check.call('focus_out_event fires on focus-out-event', fired == [:focus])
            other.emit('delete-event')
            check.call('other negative control stays silent', fired == [:focus])

            entry = Gtk::Entry.new
            activated = 0
            entry.signal_connect('activate') { activated += 1 }
            check.call('entry activate handled', entry.handle_webui_event('activate', nil, nil) == true)
            check.call('entry activate emitted', activated == 1)

            abort("FAILED: #{failures.join(', ')}") unless failures.empty?
            puts 'OK'
            """.trimIndent(),
        )
    }

    @Test
    fun rubyShimDestroysWindowWhenLastClientDetaches() {
        runRubyShimScript(
            """
            load ARGV[0]
            failures = []
            check = ->(name, ok) { failures << name unless ok }

            window = Gtk::Window.new('detach')
            window.show
            events = []
            window.signal_connect('delete_event') { events << :delete }
            window.signal_connect('destroy') { events << :destroy }

            conn1 = { socket: nil, mutex: Mutex.new, attached: {}, closed: false }
            conn2 = { socket: nil, mutex: Mutex.new, attached: {}, closed: false }
            connections = Gtk::Shim.instance_variable_get(:@connections)
            connections << conn1
            connections << conn2
            Gtk::Shim.handle_attach(conn1, { 'page' => window.address })
            Gtk::Shim.handle_attach(conn2, { 'page' => window.address })

            Gtk::Shim.handle_detach(conn1, { 'page' => window.address })
            check.call('window survives while another client attached', !window.destroyed? && events.empty?)

            Gtk::Shim.handle_detach(conn2, { 'page' => window.address })
            check.call('window destroyed on last detach', window.destroyed?)
            check.call('destroy emitted', events.include?(:destroy))
            check.call('delete-event emitted', events.include?(:delete))

            other = Gtk::Window.new('other')
            other.show
            check.call('unrelated window untouched', !other.destroyed?)

            abort("FAILED: #{failures.join(', ')}") unless failures.empty?
            puts 'OK'
            """.trimIndent(),
        )
    }

    @Test
    fun rubyShimNotebookEmitsTabsAndSelectTabUpdatesActivePage() {
        runRubyShimScript(
            """
            load ARGV[0]
            failures = []
            check = ->(name, ok) { failures << name unless ok }

            notebook = Gtk::Notebook.new
            notebook.append_page(Gtk::Label.new('First page'), Gtk::Label.new('One'))
            notebook.append_page(Gtk::Label.new('Second page'), 'Two')
            node = notebook.to_webui_node
            check.call('type notebook', node[:type] == 'notebook')
            check.call('tab labels', node[:props]['tab_labels'] == ['One', 'Two'])
            check.call('active tab defaults to 0', node[:props]['active_tab'] == 0)
            check.call('children preserved', node[:children].size == 2)

            switched = []
            notebook.signal_connect('switch-page') { |index| switched << index }
            check.call('select_tab handled', notebook.handle_webui_event('select_tab', 1, nil) == true)
            check.call('active tab updated', notebook.to_webui_node[:props]['active_tab'] == 1)
            check.call('switch-page emitted', switched == [1])

            notebook.handle_webui_event('select_tab', 99, nil)
            check.call('select_tab clamps high', notebook.to_webui_node[:props]['active_tab'] == 1)
            notebook.handle_webui_event('select_tab', -5, nil)
            check.call('select_tab clamps low', notebook.to_webui_node[:props]['active_tab'] == 0)
            check.call('switch-page emitted again', switched == [1, 1, 0])

            builder = Gtk::Builder.new
            builder.add_from_string(<<~XML)
              <interface>
                <object class="GtkNotebook" id="built">
                  <child>
                    <object class="GtkLabel" id="page1">
                      <property name="label">Page One</property>
                    </object>
                  </child>
                  <child type="tab">
                    <object class="GtkLabel" id="tab1">
                      <property name="label">Builder Tab</property>
                    </object>
                  </child>
                  <child>
                    <object class="GtkLabel" id="page2">
                      <property name="label">Page Two</property>
                    </object>
                  </child>
                  <child type="tab">
                    <object class="GtkLabel" id="tab2">
                      <property name="label">Second Tab</property>
                    </object>
                  </child>
                </object>
              </interface>
            XML
            built = builder['built'].to_webui_node
            check.call('builder type notebook', built[:type] == 'notebook')
            check.call('builder labels', built[:props]['tab_labels'] == ['Builder Tab', 'Second Tab'])
            check.call('builder excludes tab labels from pages', built[:children].size == 2)

            abort("FAILED: #{failures.join(', ')}") unless failures.empty?
            puts 'OK'
            """.trimIndent(),
        )
    }

    @Test
    fun rubyShimGridBuilderPackingEmitsGridPlacements() {
        runRubyShimScript(
            """
            load ARGV[0]
            failures = []
            check = ->(name, ok) { failures << name unless ok }

            builder = Gtk::Builder.new
            builder.add_from_string(<<~XML)
              <interface>
                <object class="GtkGrid" id="form">
                  <child>
                    <object class="GtkLabel" id="name_label">
                      <property name="label">Name</property>
                    </object>
                    <packing>
                      <property name="left-attach">0</property>
                      <property name="top-attach">0</property>
                      <property name="width">1</property>
                      <property name="height">1</property>
                    </packing>
                  </child>
                  <child>
                    <object class="GtkEntry" id="name_entry" />
                    <packing>
                      <property name="left_attach">1</property>
                      <property name="top_attach">0</property>
                    </packing>
                  </child>
                </object>
              </interface>
            XML
            node = builder['form'].to_webui_node
            check.call('grid type', node[:type] == 'grid')
            check.call('grid has two children', node[:children].size == 2)
            first = node[:children][0][:props]
            second = node[:children][1][:props]
            check.call('first grid_left', first['grid_left'] == 0)
            check.call('first grid_top', first['grid_top'] == 0)
            check.call('first grid_width', first['grid_width'] == 1)
            check.call('first grid_height', first['grid_height'] == 1)
            check.call('second hyphen left', second['grid_left'] == 1)
            check.call('second hyphen top', second['grid_top'] == 0)

            table = Gtk::Table.new
            label = Gtk::Label.new('Attached')
            table.attach(label, 2, 3, 4, 5)
            table_node = table.to_webui_node
            check.call('table emits grid', table_node[:type] == 'grid')
            attached = table_node[:children][0][:props]
            check.call('attach left', attached['grid_left'] == 2)
            check.call('attach top', attached['grid_top'] == 3)
            check.call('attach width', attached['grid_width'] == 4)
            check.call('attach height', attached['grid_height'] == 5)

            abort("FAILED: #{failures.join(', ')}") unless failures.empty?
            puts 'OK'
            """.trimIndent(),
        )
    }

    private fun runRubyShimScript(script: String) {
        val probe =
            try {
                ProcessBuilder("ruby", "--version").redirectErrorStream(true).start()
            } catch (e: IOException) {
                null
            }
        val rubyAvailable =
            if (probe == null) {
                false
            } else {
                try {
                    val finished = probe.waitFor(5, TimeUnit.SECONDS)
                    finished && probe.exitValue() == 0
                } finally {
                    if (probe.isAlive) probe.destroyForcibly()
                    probe.inputStream.close()
                    probe.errorStream.close()
                    probe.outputStream.close()
                }
            }
        assumeTrue("ruby is not available on PATH", rubyAvailable)

        val directory = Files.createTempDirectory("gtk-webui-shim-ruby-test")
        try {
            val shim = GtkWebUiShim.extractShimTo(directory)
            val process =
                ProcessBuilder("ruby", "-e", script, shim.toString())
                    .redirectErrorStream(true)
                    .start()
            try {
                val finished = process.waitFor(30, TimeUnit.SECONDS)
                if (!finished) {
                    process.destroyForcibly()
                    process.waitFor(5, TimeUnit.SECONDS)
                }
                val output =
                    if (process.isAlive) {
                        ""
                    } else {
                        process.inputStream.readBytes().toString(Charsets.UTF_8)
                    }
                assertTrue(finished, "ruby shim assertions timed out: $output")
                assertEquals(0, process.exitValue(), "ruby shim assertions failed: $output")
            } finally {
                if (process.isAlive) process.destroyForcibly()
                process.inputStream.close()
                process.errorStream.close()
                process.outputStream.close()
            }
        } finally {
            Files.walk(directory).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }
}
