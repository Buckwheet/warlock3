package warlockfe.warlock3.app

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NativeImageGcConfigTest {
    private val script: File by lazy {
        listOf(
            File("build.gradle.kts"),
            File("desktopApp/build.gradle.kts"),
        ).firstOrNull { it.isFile && it.readText().contains(Regex("""\bgraalvm\s*\{""")) }
            ?: error("desktopApp/build.gradle.kts not found from ${File(".").absolutePath}")
    }

    private fun graalvmBlock(includeComments: Boolean): String {
        val source = script.readText()
        val withoutComments = blankLineComments(source)
        val start =
            Regex("""(?m)^[ \t]*graalvm[ \t]*\{""").find(withoutComments)?.range?.last
                ?: error("graalvm block missing from ${script.absolutePath}")
        var depth = 1
        var index = start + 1
        while (index < withoutComments.length && depth > 0) {
            when (withoutComments[index]) {
                '{' -> depth++
                '}' -> depth--
            }
            index++
        }
        assertTrue(depth == 0, "unbalanced graalvm block in ${script.absolutePath}")
        val block = source.substring(start + 1, index - 1)
        return if (includeComments) block else blankLineComments(block)
    }

    private fun blankLineComments(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val comment = line.indexOf("//")
            if (comment >= 0) line.substring(0, comment) + " ".repeat(line.length - comment) else line
        }

    @Test
    fun `graalvm native image bounds heap and young generation`() {
        val block = graalvmBlock(includeComments = false)
        assertTrue(
            Regex("""\bmaxHeapSize\s*=\s*"256m"""").containsMatchIn(block),
            "graalvm block must bound maxHeapSize",
        )
        assertTrue(block.contains("\"-R:MinHeapSize=64m\""), "graalvm block must set MinHeapSize")
        assertTrue(
            block.contains("\"-R:MaximumYoungGenerationSize=128m\""),
            "graalvm block must bound MaximumYoungGenerationSize",
        )
    }

    @Test
    fun `graalvm native image selects Serial GC without Oracle-only flags`() {
        val block = graalvmBlock(includeComments = false)
        assertTrue(
            Regex("""\bgarbageCollector\s*=\s*NativeImageGarbageCollector\.SERIAL\b""")
                .containsMatchIn(block),
            "graalvm block must select the Serial GC",
        )
        assertFalse(Regex("""\bG1\b""").containsMatchIn(block), "G1 is Oracle GraalVM only")
        assertFalse(block.contains("--gc=G1"), "G1 is Oracle GraalVM only")
    }

    @Test
    fun `graalvm tuning comments reference the safepoint stall issue`() {
        val block = graalvmBlock(includeComments = true)
        assertTrue(block.contains("#210"), "graalvm tuning must reference issue #210")
        assertTrue(
            block.contains("SafepointSlowpath.freezeAtSafepoint"),
            "graalvm tuning must reference the safepoint stall",
        )
    }
}
