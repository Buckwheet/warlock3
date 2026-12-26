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
        val stripped = stripComments(source)
        val start =
            Regex("""(?m)^[ \t]*graalvm[ \t]*\{""").find(stripped)?.range?.last
                ?: error("graalvm block missing from ${script.absolutePath}")
        var depth = 1
        var index = start + 1
        while (index < stripped.length && depth > 0) {
            when (stripped[index]) {
                '{' -> depth++
                '}' -> depth--
            }
            index++
        }
        assertTrue(depth == 0, "unbalanced graalvm block in ${script.absolutePath}")
        val block = source.substring(start + 1, index - 1)
        return if (includeComments) block else stripComments(block)
    }

    // Replaces both // and /* */ comments with spaces of the same length, so offsets still line up
    // with the original source and commented-out code cannot satisfy the assertions below.
    private fun stripComments(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            when {
                text[i] == '"' -> {
                    out.append(text[i])
                    i++
                    while (i < text.length) {
                        val ch = text[i]
                        out.append(ch)
                        i++
                        if (ch == '\\' && i < text.length) {
                            out.append(text[i])
                            i++
                        } else if (ch == '"') {
                            break
                        }
                    }
                }

                text.startsWith("//", i) -> {
                    while (i < text.length && text[i] != '\n') {
                        out.append(' ')
                        i++
                    }
                }

                text.startsWith("/*", i) -> {
                    out.append("  ")
                    i += 2
                    while (i < text.length) {
                        if (text.startsWith("*/", i)) {
                            out.append("  ")
                            i += 2
                            break
                        }
                        out.append(if (text[i] == '\n') '\n' else ' ')
                        i++
                    }
                }

                else -> {
                    out.append(text[i])
                    i++
                }
            }
        }
        return out.toString()
    }

    // Returns the active (uncommented) buildArgs statements in the graalvm block, so a flag that
    // only survives in comments does not count as configured.
    private fun activeBuildArgs(block: String): String {
        val code = stripComments(block)
        val statements = mutableListOf<String>()
        val head = Regex("""\bbuildArgs(?:\.add(?:All)?)?\s*(?:\(|\+=|=)""")
        var match = head.find(code)
        while (match != null) {
            var i = match.range.last + 1
            val end =
                if (code[match.range.last] == '(') {
                    var depth = 1
                    while (i < code.length && depth > 0) {
                        when (code[i]) {
                            '(' -> depth++
                            ')' -> depth--
                        }
                        i++
                    }
                    i
                } else {
                    val newline = code.indexOf('\n', i)
                    if (newline < 0) code.length else newline
                }
            statements += code.substring(match.range.first, end)
            match = head.find(code, end)
        }
        return statements.joinToString("\n")
    }

    @Test
    fun `graalvm native image bounds heap and young generation`() {
        val block = graalvmBlock(includeComments = false)
        assertTrue(
            Regex("""\bmaxHeapSize\s*=\s*"256m"""").containsMatchIn(block),
            "graalvm block must bound maxHeapSize",
        )
        val args = activeBuildArgs(block)
        assertTrue(args.isNotEmpty(), "graalvm block must configure buildArgs")
        assertTrue(args.contains("\"-R:MinHeapSize=64m\""), "active buildArgs must set MinHeapSize")
        assertTrue(
            args.contains("\"-R:MaxNewSize=128m\""),
            "active buildArgs must bound MaxNewSize",
        )
        assertFalse(
            args.contains("MaximumYoungGenerationSize"),
            "MaximumYoungGenerationSize is rejected by GraalVM 25 CE",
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
