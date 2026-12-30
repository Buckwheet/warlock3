package warlockfe.warlock3.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals

/** #270: one summary an hour instead of one event for each measurement. The sink is in memory. */
class InteractionSummaryTest {
    private val prefs = TelemetryPreferences(performanceMetrics = true, interactionTiming = true, systemProfile = true)

    private fun withDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("interaction-summary-test").toFile()
        runCatching { block(dir) }.also { dir.deleteRecursively() }.getOrThrow()
    }

    private fun client(
        dir: File,
        settings: () -> TelemetryPreferences = { prefs },
        now: () -> Long = System::currentTimeMillis,
    ) = PostHogTelemetryClient(
        TelemetryBatchRingBuffer(File(dir, "batches")),
        settings,
        "1.2.3",
        transport = { _, _ -> true },
        now = now,
    )

    private fun summaries(c: PostHogTelemetryClient): List<JsonObject> {
        val payload = Json.parseToJsonElement(c.previewNextPayload()).jsonObject
        return (payload.getValue("batch") as JsonArray)
            .map { it.jsonObject }
            .filter { it.getValue("event").jsonPrimitive.content == "interaction_summary" }
    }

    private fun rows(summary: JsonObject) =
        (summary.getValue("properties").jsonObject.getValue("interactions") as JsonArray).map { it.jsonObject }

    private fun JsonObject.pr(key: String) = getValue(key).jsonPrimitive

    @Test
    fun `one hundred thousand values give one event with the right numbers`() =
        withDir { dir ->
            val c = client(dir)
            // Half at 4 ms, half at 60 ms; item counts cycle 0..6.
            repeat(100_000) { c.recordInteraction("group_hud_recompose", if (it % 2 == 0) 4.0 else 60.0, it % 7) }
            c.flushInteractionSummary()
            val events = summaries(c)
            assertEquals(1, events.size)
            val row = rows(events.single()).single()
            assertEquals("group_hud_recompose", row.pr("name").content)
            assertEquals(100_000L, row.pr("count").content.toLong())
            assertEquals(32.0, row.pr("avg_ms").content.toDouble())
            assertEquals(60.0, row.pr("max_ms").content.toDouble())
            // 60 ms is 60% of the values, so the 95th percentile sits in [50,100): its upper end.
            assertEquals(100.0, row.pr("p95_ms").content.toDouble())
            assertEquals(6L, row.pr("items_max").content.toLong())
        }

    @Test
    fun `two hours give two summaries and nothing is sent per measurement`() =
        withDir { dir ->
            var clock = 0L
            val c = client(dir, now = { clock })
            c.flushInteractionSummary()
            assertEquals(emptyList(), summaries(c), "no measurements, no event")
            c.recordInteraction("a", 10.0)
            assertEquals(emptyList(), summaries(c), "a measurement sends nothing by itself")
            clock = INTERACTION_SUMMARY_INTERVAL_MS
            c.recordInteraction("b", 20.0)
            clock = 2 * INTERACTION_SUMMARY_INTERVAL_MS
            c.recordInteraction("c", 30.0)
            val events = summaries(c)
            assertEquals(2, events.size)
            assertEquals(listOf("a", "b"), rows(events[0]).map { it.pr("name").content })
            assertEquals(listOf("c"), rows(events[1]).map { it.pr("name").content })
        }

    @Test
    fun `the end of the session sends the rest`() =
        withDir { dir ->
            val c = client(dir)
            c.recordInteraction("d", 40.0, 2)
            c.recordSessionEnd(cleanExit = true)
            val events = summaries(c)
            assertEquals(1, events.size)
            val row = rows(events.single()).single()
            assertEquals("d", row.pr("name").content)
            assertEquals(40.0, row.pr("avg_ms").content.toDouble())
            val payload = Json.parseToJsonElement(c.previewNextPayload()).jsonObject
            assertEquals(
                listOf("interaction_summary", "app_session_end"),
                (payload.getValue("batch") as JsonArray).map {
                    it.jsonObject
                        .getValue("event")
                        .jsonPrimitive.content
                },
            )
        }

    @Test
    fun `the switch turned off and on again loses the old values`() =
        withDir { dir ->
            val settings =
                java.util.concurrent.atomic
                    .AtomicReference(prefs)
            val c = client(dir, settings = { settings.get() })
            c.recordInteraction("old", 100.0)
            settings.set(prefs.copy(interactionTiming = false))
            c.noteInteractionConsent()
            // Recorded while off, it is not collected either.
            c.recordInteraction("while_off", 999.0)
            settings.set(prefs)
            c.noteInteractionConsent()
            c.recordInteraction("new", 10.0)
            c.flushInteractionSummary()
            val events = summaries(c)
            assertEquals(1, events.size)
            assertEquals(listOf("new"), rows(events.single()).map { it.pr("name").content })
        }

    @Test
    fun `values from eight threads are all counted`() =
        withDir { dir ->
            val c = client(dir)
            val start = CountDownLatch(1)
            // kotlin's thread {} starts at once; the latch lets all eight run together.
            val workers =
                (1..8).map {
                    thread {
                        start.await()
                        repeat(1_000) { c.recordInteraction("threaded", 5.0, 1) }
                    }
                }
            start.countDown()
            workers.forEach { it.join(30_000) }
            c.flushInteractionSummary()
            val row = rows(summaries(c).single()).single()
            assertEquals(8_000L, row.pr("count").content.toLong())
            assertEquals(5.0, row.pr("avg_ms").content.toDouble())
        }

    @Test
    fun `not a number and negative values are left out`() =
        withDir { dir ->
            val c = client(dir)
            c.recordInteraction("clean", Double.NaN, 0)
            c.recordInteraction("clean", Double.POSITIVE_INFINITY, 0)
            c.recordInteraction("clean", Double.NEGATIVE_INFINITY, 0)
            c.recordInteraction("clean", -5.0, 0)
            c.recordInteraction("clean", 5.0, 0)
            c.flushInteractionSummary()
            val row = rows(summaries(c).single()).single()
            assertEquals(1L, row.pr("count").content.toLong())
            assertEquals(5.0, row.pr("avg_ms").content.toDouble())
            assertEquals(5.0, row.pr("max_ms").content.toDouble())
        }
}
