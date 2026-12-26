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

    // Written by :verifyNativeImageGcConfig from the resolved Nucleus graalvm settings, so a later
    // buildArgs.set(...) that drops a flag fails this test instead of leaving script text green.
    private val resolvedConfig: List<String> by lazy {
        listOf(
            File("build/native-image-gc-config.txt"),
            File("desktopApp/build/native-image-gc-config.txt"),
        ).firstOrNull { it.isFile }?.readLines()
            ?: error("resolved native-image GC config missing; run :desktopApp:verifyNativeImageGcConfig")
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

    @Test
    fun `graalvm native image bounds heap and young generation`() {
        assertTrue(
            resolvedConfig.contains("maxHeapSize=256m"),
            "resolved graalvm config must bound maxHeapSize",
        )
        assertTrue(
            resolvedConfig.contains("buildArg=-R:MinHeapSize=64m"),
            "resolved buildArgs must set MinHeapSize",
        )
        assertTrue(
            resolvedConfig.contains("buildArg=-R:MaxNewSize=64m"),
            "resolved buildArgs must cap MaxNewSize below CE's heap/3 default",
        )
        assertFalse(
            resolvedConfig.any { it.contains("MaximumYoungGenerationSize") },
            "MaximumYoungGenerationSize is rejected by GraalVM 25 CE",
        )
    }

    @Test
    fun `graalvm native image selects Serial GC without Oracle-only flags`() {
        assertTrue(
            resolvedConfig.contains("garbageCollector=SERIAL"),
            "resolved graalvm config must select the Serial GC",
        )
        assertFalse(resolvedConfig.any { it.contains("G1") }, "G1 is Oracle GraalVM only")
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
