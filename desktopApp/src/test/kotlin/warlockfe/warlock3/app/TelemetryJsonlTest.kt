package warlockfe.warlock3.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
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

    private fun paddedLine(seq: Long): String = telemetryLine(1, 5, seq, 0, JsonObject(mapOf("pad" to JsonPrimitive("x".repeat(250)))))

    @Test
    fun `a stream over the cap rotates into file 1`() {
        val file = tempFile()
        val stream = TelemetryJsonlStream(file, maxBytes = 4_000)
        repeat(40) { stream.append { seq -> paddedLine(seq) } }
        assertTrue(File(file.path + ".1").exists())
        assertTrue(File(file.path + ".2").exists())
        assertTrue(File(file.path + ".3").exists())
    }

    @Test
    fun `rotation keeps at most kept rotations files`() {
        val file = tempFile()
        val stream = TelemetryJsonlStream(file, maxBytes = 4_000)
        repeat(40) { stream.append { seq -> paddedLine(seq) } }
        assertFalse(File(file.path + ".4").exists())
    }

    @Test
    fun `total size stays under keep plus one times maxBytes`() {
        val file = tempFile()
        val stream = TelemetryJsonlStream(file, maxBytes = 4_000)
        repeat(100) { stream.append { seq -> paddedLine(seq) } }
        var total = file.length()
        for (i in 1..3) {
            val f = File(file.path + ".$i")
            if (f.exists()) total += f.length()
        }
        assertTrue(total <= 16_000L)
    }

    @Test
    fun `the oldest records are the ones dropped`() {
        val file = tempFile()
        val stream = TelemetryJsonlStream(file, maxBytes = 1_500)
        repeat(40) { stream.append { seq -> paddedLine(seq) } }
        val files = listOf(File(file.path + ".3"), File(file.path + ".2"), File(file.path + ".1"), file).filter { it.exists() }
        val seqs =
            files.flatMap {
                lines(it).map { line ->
                    Json
                        .parseToJsonElement(line)
                        .jsonObject["seq"]!!
                        .jsonPrimitive.content
                        .toLong()
                }
            }
        assertTrue(seqs.first() > 1)
        assertTrue(seqs.zipWithNext().all { (a, b) -> a < b })
        assertEquals(40L, seqs.last())
    }
}
