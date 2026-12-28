package warlockfe.warlock3.app

import kotlinx.coroutines.Dispatchers
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import warlockfe.warlock3.compose.crash.CrashReporter
import warlockfe.warlock3.compose.crash.CrashReporting
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DesktopCrashGuardTest {
    private val previousHandler = Thread.getDefaultUncaughtExceptionHandler()

    private fun withDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("crash-guard-test").toFile()
        runCatching { block(dir) }.also { dir.deleteRecursively() }.getOrThrow()
    }

    private fun crash(
        dir: File,
        optedIn: Boolean,
    ): Pair<List<Throwable>, String?> {
        val config = File(dir, "config").apply { mkdirs() }
        val prefs = TelemetryPreferencesStore(config).apply { if (optedIn) update { it.copy(systemProfile = true) } }
        val batches = TelemetryBatchRingBuffer(File(dir, "batches"))
        var uploaded: String? = null
        val client =
            PostHogTelemetryClient(
                batches,
                { prefs.preferences.value },
                "1.2.3",
                transport = { _, body ->
                    uploaded = String(GZIPInputStream(ByteArrayInputStream(body)).readAllBytes())
                    true
                },
                preferenceLock = prefs.lock,
            )
        val reported = mutableListOf<Throwable>()
        val crashReporting =
            CrashReporting(
                config.path,
                dir.path,
                SystemFileSystem,
                object : CrashReporter {
                    override fun start(onReport: (eventId: String, json: String) -> Unit) = Unit

                    override fun stop() = Unit

                    override fun report(error: Throwable) {
                        reported += error
                    }
                },
                Dispatchers.Unconfined,
            )
        crashReporting.setConsent(optedIn)
        val guard = DesktopCrashGuard().apply { attachCrashReporting(crashReporting::reportCrash) }
        val monitor = PerformanceMonitor(initialEnabled = false)
        try {
            val thrown =
                assertFailsWith<IllegalStateException> {
                    runWithDesktopCleanups(onUncaught = guard::handle) { cleanups, cleanExit ->
                        val end =
                            registerTelemetryCleanups(TelemetryServices(prefs, batches, client), monitor, { 0 to 0 }, cleanups, cleanExit)
                        guard.attachTelemetry(end)
                        guard.start()
                        cleanups += guard::stop
                        throw IllegalStateException("boom")
                    }
                }
            if (optedIn) assertSame(thrown, reported.single()) else assertTrue(reported.isEmpty())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        }
        return reported to uploaded
    }

    @Test
    fun `uncaught exception reports the crash and flushes an opted-in session end`() =
        withDir { dir ->
            val (reported, uploaded) = crash(dir, optedIn = true)
            assertEquals(1, reported.size)
            val events = (Json.parseToJsonElement(checkNotNull(uploaded)).jsonObject["batch"] as JsonArray).map { it as JsonObject }
            val event = events.single()
            assertEquals("app_session_end", event.getValue("event").jsonPrimitive.content)
            assertEquals(
                "false",
                event
                    .getValue("properties")
                    .jsonObject
                    .getValue("clean_exit")
                    .jsonPrimitive.content,
            )
        }

    @Test
    fun `uncaught exception is a no-op when opted out`() =
        withDir { dir ->
            val (reported, uploaded) = crash(dir, optedIn = false)
            assertTrue(reported.isEmpty())
            assertNull(uploaded)
        }
}
