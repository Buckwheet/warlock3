package warlockfe.warlock3.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TelemetryJsonlTest {
    private fun tempFile(): File {
        val dir = createTempDir()
        return File(dir, "telemetry.jsonl")
    }

    private fun createTempDir(): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "telemetry-jsonl-test-${System.nanoTime()}")
        dir.mkdirs()
        return dir
    }

    private fun lines(file: File): List<String> = file.readText().split("\n").filter { it.isNotEmpty() }

    @Test
    fun `append writes one line per record with seq 1, 2, 3`() {
        val file = tempFile()
        val stream = TelemetryJsonlStream(file)
        val seqs = (1..3).map { stream.append { seq -> telemetryLine(1, 5, seq, 0, JsonObject(emptyMap())) } }
        assertEquals(listOf(1L, 2L, 3L), seqs)
        val parsed = lines(file).map { Json.parseToJsonElement(it) as JsonObject }
        assertEquals(listOf(1L, 2L, 3L), parsed.map { it["seq"]!!.jsonPrimitive.content.toLong() })
    }

    @Test
    fun `every line is one complete JSON object`() {
        val file = tempFile()
        val stream = TelemetryJsonlStream(file)
        repeat(3) { stream.append { seq -> telemetryLine(1, 5, seq, 0, JsonObject(emptyMap())) } }
        assertEquals(3, file.readText().count { it == '\n' })
        val ls = lines(file)
        assertTrue(ls.all { it.isNotEmpty() })
        ls.forEach { Json.parseToJsonElement(it) as JsonObject }
        assertFalse(lines(file).isEmpty())
    }

    @Test
    fun `resetSeq starts the next run at seq 1`() {
        val file = tempFile()
        val stream = TelemetryJsonlStream(file)
        repeat(3) { stream.append { seq -> telemetryLine(1, 5, seq, 0, JsonObject(emptyMap())) } }
        stream.resetSeq()
        stream.append { seq -> telemetryLine(1, 6, seq, 0, JsonObject(emptyMap())) }
        val parsed = lines(file).map { Json.parseToJsonElement(it) as JsonObject }
        assertEquals(
            1L,
            parsed
                .last()["seq"]!!
                .jsonPrimitive.content
                .toLong(),
        )
        assertFalse(parsed.any { it["seq"]!!.jsonPrimitive.content.toLong() == 4L })
    }
}
