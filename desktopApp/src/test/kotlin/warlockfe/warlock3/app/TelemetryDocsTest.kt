package warlockfe.warlock3.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TelemetryDocsTest {
    private val guideFile = File("../docs/TELEMETRY_FOR_LLMS.md")

    private fun guideSection(heading: String): String {
        val abs = guideFile.absoluteFile
        assertTrue(abs.exists(), "guide missing: ${abs.absolutePath}")
        val text = abs.readText()
        val start = text.indexOf(heading)
        assertTrue(start >= 0, "heading missing: $heading")
        val rest = text.substring(start + heading.length)
        val end = rest.indexOf("\n## ")
        return if (end >= 0) rest.substring(0, end) else rest
    }

    private fun guideCells(
        section: String,
        pattern: Regex,
    ): Set<String> =
        section
            .lineSequence()
            .filter { it.trimStart().startsWith("|") }
            .map { it.split("|").getOrNull(1)?.trim() ?: "" }
            .filter { it.startsWith("`") && it.endsWith("`") }
            .map { it.substring(1, it.length - 1) }
            .filter { it.matches(pattern) }
            .toSet()

    private fun guideCodes(): Set<String> = guideCells(guideSection("## 6. Alert codes"), Regex("[A-Z_]+"))

    private fun guideFields(): Set<String> = guideCells(guideSection("## 4. Snapshot top-level fields"), Regex("[A-Za-z_]+"))

    private fun writerFields(): Set<String> {
        val dir = Files.createTempDirectory("telemetry-docs-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 1, maxStreamBytes = 4_000, queueCapacity = 1024)
            recorder.runStarted(1)
            recorder.recordSample(buildJsonObject {})
            assertTrue(recorder.flush(5000))
            val snapshot = Json.parseToJsonElement(File(dir, "snapshot.json").readText()).jsonObject
            return snapshot.keys
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `the guide lists every alert code the detectors define`() {
        val codes = defaultDetectors().map { it.code }.toSet()
        assertEquals(11, codes.size)
        assertEquals(codes, guideCodes())
    }

    @Test
    fun `the guide lists no alert code the detectors do not define`() {
        val codes = defaultDetectors().map { it.code }.toSet()
        assertEquals(emptySet(), guideCodes() - codes)
    }

    @Test
    fun `the guide lists every top-level snapshot field the writer emits`() {
        assertEquals(writerFields(), guideFields())
    }

    @Test
    fun `the guide lists no snapshot field the writer does not emit`() {
        assertEquals(emptySet(), guideFields() - writerFields())
    }

    @Test
    fun `the guide lists uncaught_exception once as an event kind`() {
        val section = guideSection("## 5. Event kinds")
        assertEquals(1, Regex("`uncaught_exception`").findAll(section).count())
    }

    @Test
    fun `the guide does not list the uncaught_exceptions counter as an event kind`() {
        val section = guideSection("## 5. Event kinds")
        assertTrue(!section.contains("- `uncaught_exceptions`"))
    }

    @Test
    fun `the guide documents the uncaught_exceptions counter in section 4`() {
        val section = guideSection("## 4. Snapshot top-level fields")
        assertTrue(section.contains("### G. Uncaught exception counter"))
        assertTrue(section.contains("uncaught_exceptions"))
    }

    @Test
    fun `the alert-code section does not mention the uncaught counter`() {
        val section = guideSection("## 6. Alert codes")
        assertTrue(!section.contains("uncaught_exceptions"))
    }
}
