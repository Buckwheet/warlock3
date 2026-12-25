package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class FakeThreadCpuSource(
    private val ids: LongArray,
    private val cpu: Map<Long, Long>,
    private val names: Map<Long, String?>,
) : ThreadCpuSource {
    override fun threadIds(): LongArray = ids

    override fun cpuNanos(id: Long): Long = cpu[id] ?: -1L

    override fun name(id: Long): String? = names[id]
}

class ThreadCpuCollectorTest {
    @Test
    fun `the top five threads by CPU delta are listed, largest first`() {
        val ids = longArrayOf(1, 2, 3, 4, 5, 6, 7)
        val cpu =
            mapOf(
                1L to 70_000_000L,
                2L to 60_000_000L,
                3L to 50_000_000L,
                4L to 40_000_000L,
                5L to 30_000_000L,
                6L to 20_000_000L,
                7L to 10_000_000L,
            )
        val names = mapOf(1L to "t1", 2L to "t2", 3L to "t3", 4L to "t4", 5L to "t5", 6L to "t6", 7L to "t7")
        val collector = TopThreadCpu(FakeThreadCpuSource(ids, cpu, names))
        val result = collector.sample()
        assertEquals(5, result.size)
        val cpuMs =
            result.map {
                it.jsonObject
                    .getValue("cpuMs")
                    .jsonPrimitive.content
                    .toDouble()
            }
        assertEquals(cpuMs.sortedDescending(), cpuMs)
        assertEquals(
            "t1",
            result[0]
                .jsonObject
                .getValue("name")
                .jsonPrimitive.content,
        )
    }

    @Test
    fun `a thread beyond the fifth is not listed`() {
        val ids = longArrayOf(1, 2, 3, 4, 5, 6, 7)
        val cpu = (1L..7L).associateWith { (8 - it) * 10_000_000L }
        val names = (1L..7L).associateWith { "t$it" }
        val collector = TopThreadCpu(FakeThreadCpuSource(ids, cpu, names))
        val result = collector.sample()
        val namesOut =
            result.map {
                it.jsonObject
                    .getValue("name")
                    .jsonPrimitive.content
            }
        assertFalse(namesOut.contains("t6"))
        assertFalse(namesOut.contains("t7"))
    }

    @Test
    fun `an exited thread (negative CPU) is not listed`() {
        val ids = longArrayOf(1, 2, 3)
        val cpu = mapOf(1L to 50_000_000L, 2L to -1L, 3L to 10_000_000L)
        val names = mapOf(1L to "alive", 2L to "dead", 3L to "alive2")
        val collector = TopThreadCpu(FakeThreadCpuSource(ids, cpu, names))
        val result = collector.sample()
        val namesOut =
            result.map {
                it.jsonObject
                    .getValue("name")
                    .jsonPrimitive.content
            }
        assertFalse(namesOut.contains("dead"))
        assertTrue(namesOut.contains("alive"))
    }

    @Test
    fun `a thread's delta is against the previous interval, not the running total`() {
        val ids = longArrayOf(1)
        val cpu = mutableMapOf(1L to 100_000_000L)
        val names = mapOf(1L to "t1")
        val source =
            object : ThreadCpuSource {
                override fun threadIds(): LongArray = ids

                override fun cpuNanos(id: Long): Long = cpu[id] ?: -1L

                override fun name(id: Long): String? = names[id]
            }
        val collector = TopThreadCpu(source)
        collector.sample()
        cpu[1L] = 150_000_000L
        val result = collector.sample()
        assertEquals(1, result.size)
        assertEquals(
            50_000_000.0 / 1_000_000.0,
            result[0]
                .jsonObject
                .getValue("cpuMs")
                .jsonPrimitive.content
                .toDouble(),
        )
    }

    @Test
    fun `unsupported thread CPU reads as JSON null and the capability is false`() {
        val registry = MetricRegistry()
        registerTopThreadCpu(registry, source = null)
        assertEquals(kotlinx.serialization.json.JsonPrimitive(false), registry.capabilitiesJson()["threadCpu"])
        assertEquals(JsonNull, registry.read()["threads.topCpu"])
    }

    @Test
    fun `group CPU percent is the group delta over elapsed time and absent groups stay null`() {
        val cpu = mutableMapOf(1L to 100_000_000L, 2L to 50_000_000L, 3L to 10_000_000L)
        val names = mapOf(1L to "AWT-EventQueue-0", 2L to "GC Thread#0", 3L to "unrelated-thread")
        val source =
            object : ThreadCpuSource {
                override fun threadIds(): LongArray = longArrayOf(1, 2, 3)

                override fun cpuNanos(id: Long): Long = cpu[id] ?: -1L

                override fun name(id: Long): String? = names[id]
            }
        var nanos = 1_000_000_000L
        val sampler = ThreadGroupCpu(source, now = { nanos })
        nanos += 2_000_000_000L
        cpu[1L] = 100_000_000L + 500_000_000L
        cpu[2L] = 50_000_000L + 250_000_000L
        val pct = sampler.sample()!!
        assertEquals(25.0, pct.uiPct)
        assertEquals(12.5, pct.gcPct)
        assertEquals(null, pct.networkPct)
    }

    @Test
    fun `group CPU is null without a thread CPU source`() {
        assertEquals(null, ThreadGroupCpu(source = null).sample())
    }

    @Test
    fun `shared coroutine pool CPU is not attributed to network but dedicated network threads are`() {
        assertEquals(null, threadCpuGroupOf("DefaultDispatcher-worker-1"))
        val cpu = mutableMapOf(1L to 100_000_000L, 2L to 10_000_000L)
        val names = mapOf(1L to "DefaultDispatcher-worker-1", 2L to "HttpClient-1-Worker-0")
        var nanos = 1_000_000_000L
        val sampler = ThreadGroupCpu(FakeThreadCpuSource(longArrayOf(1, 2), cpu, names), now = { nanos })
        nanos += 2_000_000_000L
        cpu[1L] = cpu.getValue(1L) + 900_000_000L
        cpu[2L] = cpu.getValue(2L) + 100_000_000L
        assertEquals(5.0, sampler.sample()!!.networkPct)
    }

    @Test
    fun `a failed reset clears the previous baseline`() {
        val cpu = mutableMapOf(1L to 100_000_000L)
        val names = mapOf(1L to "AWT-EventQueue-0")
        var fail = false
        val source =
            object : ThreadCpuSource {
                override fun threadIds(): LongArray {
                    if (fail) throw IllegalStateException("JMX unavailable")
                    return longArrayOf(1)
                }

                override fun cpuNanos(id: Long): Long = cpu[id] ?: -1L

                override fun name(id: Long): String? = names[id]
            }
        var nanos = 1_000_000_000L
        val sampler = ThreadGroupCpu(source, now = { nanos })
        nanos += 1_000_000_000L
        cpu[1L] = cpu.getValue(1L) + 500_000_000L
        assertEquals(50.0, sampler.sample()!!.uiPct)

        fail = true
        sampler.reset()
        fail = false
        nanos += 1_000_000_000L
        cpu[1L] = cpu.getValue(1L) + 500_000_000L
        assertEquals(null, sampler.sample())

        nanos += 1_000_000_000L
        cpu[1L] = cpu.getValue(1L) + 250_000_000L
        assertEquals(25.0, sampler.sample()!!.uiPct)
    }

    @Test
    fun `a worker appearing after baseline capture leaves its group unmeasured`() {
        val cpu = mutableMapOf(1L to 100_000_000L, 2L to -1L)
        val names = mapOf(1L to "AWT-EventQueue-0", 2L to "GC Thread#0")
        var nanos = 1_000_000_000L
        val sampler = ThreadGroupCpu(FakeThreadCpuSource(longArrayOf(1, 2), cpu, names), now = { nanos })
        nanos += 1_000_000_000L
        cpu[2L] = 500_000_000L
        val first = sampler.sample()!!
        assertEquals(0.0, first.uiPct)
        assertEquals(null, first.gcPct)
        nanos += 1_000_000_000L
        cpu[2L] = cpu.getValue(2L) + 250_000_000L
        assertEquals(25.0, sampler.sample()!!.gcPct)
    }
}
