package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class FakeThreadDumpSource(
    private val threads: List<DumpThread>,
) : ThreadDumpSource {
    override fun threads(): List<DumpThread> = threads
}

class DiagnosticsThreadsTest {
    private fun dump(vararg threads: DumpThread): JsonArray = threadDumpJson(threads.toList())

    @Test
    fun `each thread carries its name, state, CPU milliseconds and frames`() {
        val result = dump(DumpThread("worker", "RUNNABLE", 2_500_000L, listOf("Thread.run")))
        val obj = result[0].jsonObject
        assertEquals("worker", obj["name"]!!.jsonPrimitive.content)
        assertEquals("RUNNABLE", obj["state"]!!.jsonPrimitive.content)
        assertEquals(2.5, obj["cpuMs"]!!.jsonPrimitive.content.toDouble())
        assertEquals(listOf("Thread.run"), obj["frames"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `threads are listed by CPU, largest first`() {
        val result =
            dump(
                DumpThread("a", "RUNNABLE", 1_000_000L, emptyList()),
                DumpThread("b", "RUNNABLE", 5_000_000L, emptyList()),
                DumpThread("c", "RUNNABLE", 3_000_000L, emptyList()),
            )
        assertEquals(listOf("b", "c", "a"), result.map { it.jsonObject["name"]!!.jsonPrimitive.content })
    }

    @Test
    fun `a null name is shown as unknown`() {
        val result = dump(DumpThread(null, "RUNNABLE", 0L, emptyList()))
        assertEquals("unknown", result[0].jsonObject["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a command line planted as a thread name is replaced by the filtered marker`() {
        val result = dump(DumpThread("java -jar PLANTED-SECRET-7731.jar -cp x", "RUNNABLE", 0L, emptyList()))
        val obj = result[0].jsonObject
        val name = obj["name"]!!.jsonPrimitive.content
        assertFalse(name.contains("PLANTED-SECRET-7731"))
        assertFalse(name.contains("-jar"))
        assertTrue(name.contains("[filtered]"))
    }

    @Test
    fun `frames carry no file names or line numbers`() {
        val result = dump(DumpThread("t", "RUNNABLE", 0L, listOf("Thread.run", "Object.wait")))
        val frames = result[0].jsonObject["frames"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(frames.contains("Thread.run"))
        assertFalse(frames.any { it.contains(".kt:") || it.contains(".java:") || it.contains("(") })
    }

    @Test
    fun `each thread object has exactly the keys name, state, cpuMs and frames`() {
        val result = dump(DumpThread("t", "RUNNABLE", 0L, listOf("Thread.run")))
        val obj = result[0].jsonObject
        assertFalse(obj.containsKey("fileName"))
        assertFalse(obj.containsKey("path"))
        assertEquals(setOf("name", "state", "cpuMs", "frames"), obj.keys)
    }

    @Test
    fun `jdk source returns live threads with stack frames`() {
        val threads = jdkThreadDumpSource().threads()
        assertTrue(threads.isNotEmpty())
        assertTrue(threads.any { it.frames.isNotEmpty() })
    }
}
