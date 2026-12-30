package warlockfe.warlock3.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** #268: the hard limit on what one computer sends. Every sink here is in memory; nothing is sent. */
class PostHogTelemetryLimitTest {
    private val prefs = TelemetryPreferences(performanceMetrics = true, interactionTiming = true, systemProfile = true)

    /** In-memory sink: every uploaded batch is decoded and kept, nothing leaves the machine. */
    private inner class Sink {
        val sent: MutableList<JsonObject> = Collections.synchronizedList(mutableListOf())

        val transport: suspend (String, ByteArray) -> Boolean = { _, body ->
            val text = String(GZIPInputStream(ByteArrayInputStream(body)).readAllBytes())
            val batch = Json.parseToJsonElement(text).jsonObject.getValue("batch") as JsonArray
            batch.forEach { sent += it.jsonObject }
            true
        }
    }

    private fun dir(): File = Files.createTempDirectory("posthog-limit-test").toFile()

    private fun client(
        dir: File,
        sink: Sink,
        quotaFile: File? = null,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    ) = PostHogTelemetryClient(
        TelemetryBatchRingBuffer(File(dir, "batches")),
        { prefs },
        "1.2.3",
        transport = sink.transport,
        scope = scope,
        quotaFile = quotaFile,
    )

    private fun JsonObject.pr(key: String) = getValue(key).jsonPrimitive

    private fun names(events: List<JsonObject>) = events.map { it.pr("event").content }

    private fun drain(
        c: PostHogTelemetryClient,
        sink: Sink,
    ) = runBlocking { c.flushAsync().join() }.let { sink.sent.toList() }

    @Test
    fun `ten thousand interactions never exceed the launch limit`() =
        runBlocking {
            val dir = dir()
            try {
                val sink = Sink()
                val c = client(dir, sink, quotaFile = File(dir, "quota"))
                repeat(10_000) { c.recordProxyHandoff(2.0, 0, true) }
                c.recordSessionEnd(cleanExit = true)
                val events = drain(c, sink)
                assertTrue(events.size <= TELEMETRY_LAUNCH_LIMIT, "sent ${events.size} events in one launch")
                assertTrue(
                    events.count { it.pr("event").content == "proxy_handoff" } <= TELEMETRY_LAUNCH_LIMIT - TELEMETRY_RESERVED_SLOTS,
                )
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun `the session end still goes out and carries the dropped total`() =
        runBlocking {
            val dir = dir()
            try {
                val sink = Sink()
                val c = client(dir, sink)
                repeat(10_000) { c.recordProxyHandoff(2.0, 0, true) }
                c.recordSessionEnd(cleanExit = true)
                val end = drain(c, sink).single { it.pr("event").content == "app_session_end" }
                val dropped =
                    end
                        .getValue("properties")
                        .jsonObject
                        .getValue("dropped_events")
                        .jsonPrimitive.content
                        .toInt()
                assertTrue(dropped >= 10_000 - TELEMETRY_LAUNCH_LIMIT, "dropped_events was $dropped")
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun `reserved events survive noise that used up the ordinary slots`() =
        runBlocking {
            val dir = dir()
            try {
                val sink = Sink()
                val c = client(dir, sink)
                repeat(200) { c.recordProxyHandoff(2.0, 0, true) }
                c.recordSessionStart("jvm", 96)
                c.recordConnectionOutcome("direct", true, true, null, 1.0)
                c.recordUpdaterOutcome(true)
                c.recordAppStartup(100.0, 20.0)
                c.recordSessionEnd(cleanExit = true)
                val events = drain(c, sink)
                val sent = names(events).toSet()
                val reserved = setOf("app_session_start", "app_session_end", "connection_outcome", "updater_outcome", "app_startup")
                assertTrue(reserved.all { it in sent }, "reserved events missing: ${sent - setOf("proxy_handoff")}")
                assertTrue(events.size <= TELEMETRY_LAUNCH_LIMIT)
                assertTrue(
                    events.count { it.pr("event").content == "proxy_handoff" } <= TELEMETRY_LAUNCH_LIMIT - TELEMETRY_RESERVED_SLOTS,
                )
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun `two launches on one day share the day limit`() =
        runBlocking {
            val dir = dir()
            try {
                val quota = File(dir, "quota")
                val first = Sink()
                val a = client(dir, first, quotaFile = quota)
                repeat(100) { a.recordProxyHandoff(2.0, 0, true) }
                drain(a, first)
                assertEquals("${LocalDate.now()} 40", quota.readText())
                val second = Sink()
                val b = client(File(dir, "second"), second, quotaFile = quota)
                repeat(100) { b.recordProxyHandoff(2.0, 0, true) }
                drain(b, second)
                assertEquals("${LocalDate.now()} 80", quota.readText())

                // With only 5 left in the day, a third launch gets exactly those five.
                quota.writeText("${LocalDate.now()} 195")
                val third = Sink()
                val c = client(File(dir, "third"), third, quotaFile = quota)
                repeat(50) { c.recordProxyHandoff(2.0, 0, true) }
                assertEquals(5, drain(c, third).size)
                assertEquals("${LocalDate.now()} ${TELEMETRY_DAY_LIMIT}", quota.readText())
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun `the next day starts at zero`() =
        runBlocking {
            val dir = dir()
            try {
                val quota = File(dir, "quota")
                quota.writeText("${LocalDate.now().minusDays(1)} 199")
                val sink = Sink()
                val c = client(dir, sink, quotaFile = quota)
                repeat(100) { c.recordProxyHandoff(2.0, 0, true) }
                assertEquals(TELEMETRY_LAUNCH_LIMIT - TELEMETRY_RESERVED_SLOTS, drain(c, sink).size)
                assertEquals("${LocalDate.now()} 40", quota.readText())
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun `a broken count file falls back to the launch limit alone`() =
        runBlocking {
            val dir = dir()
            try {
                val quota = File(dir, "quota")
                quota.writeText("this is not a count")
                val sink = Sink()
                val c = client(dir, sink, quotaFile = quota)
                repeat(100) { c.recordProxyHandoff(2.0, 0, true) }
                assertEquals(TELEMETRY_LAUNCH_LIMIT - TELEMETRY_RESERVED_SLOTS, drain(c, sink).size)
                assertEquals("${LocalDate.now()} 40", quota.readText())
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun `a bug report goes out after the limit and does not count`() =
        runBlocking {
            val dir = dir()
            try {
                val quota = File(dir, "quota")
                val sink = Sink()
                val c = client(dir, sink, quotaFile = quota)
                repeat(100) { c.recordProxyHandoff(2.0, 0, true) }
                c.submitBugReport("the UI froze")
                c.recordSessionEnd(cleanExit = true)
                val events = drain(c, sink)
                assertTrue(events.any { it.pr("event").content == POSTHOG_BUG_REPORT_EVENT }, "the bug report was held back")
                val end = events.single { it.pr("event").content == "app_session_end" }
                val dropped =
                    end
                        .getValue("properties")
                        .jsonObject
                        .getValue("dropped_events")
                        .jsonPrimitive.content
                        .toInt()
                assertEquals(100 - (TELEMETRY_LAUNCH_LIMIT - TELEMETRY_RESERVED_SLOTS), dropped, "the bug report was counted")
                // The 40 interactions and the session end counted; the bug report did not.
                assertEquals("${LocalDate.now()} 41", quota.readText())
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun `two app processes at once share one count without losing or double-counting it`() =
        runBlocking<Unit> {
            val dir = dir()
            try {
                val quota = File(dir, "quota")
                val sink = Sink()
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val first = client(dir, sink, quotaFile = quota, scope = scope)
                val second = client(File(dir, "second"), sink, quotaFile = quota, scope = scope)
                val start = CountDownLatch(1)
                val workers =
                    listOf(first, second).flatMap { c ->
                        (1..4).map {
                            Thread {
                                start.await()
                                repeat(50) { c.recordProxyHandoff(2.0, 0, true) }
                            }
                        }
                    }
                workers.forEach(Thread::start)
                start.countDown()
                workers.forEach { it.join(30_000) }
                assertTrue(workers.none { it.isAlive })
                drain(first, sink)
                drain(second, sink)
                val admitted = sink.sent.size
                assertTrue(admitted <= 2 * TELEMETRY_LAUNCH_LIMIT, "two launches sent $admitted events")
                val counted =
                    assertNotNull(
                        quota
                            .readText()
                            .trim()
                            .split(' ')
                            .getOrNull(1),
                    ).toLong()
                assertEquals(admitted.toLong(), counted, "the shared count does not match what was sent")
                scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            } finally {
                dir.deleteRecursively()
            }
        }
}
