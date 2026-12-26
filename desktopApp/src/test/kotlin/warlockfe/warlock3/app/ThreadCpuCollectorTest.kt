package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class FakeThreadCpuSource(
    private val ids: LongArray,
    private val cpu: Map<Long, Long>,
    private val names: Map<Long, String?>,
    private val onCpuRead: () -> Unit = {},
) : ThreadCpuSource {
    override fun threadIds(): LongArray = ids

    override fun cpuNanos(id: Long): Long = (cpu[id] ?: -1L).also { onCpuRead() }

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
        var nanos = 1_000_000_000L
        val sampler = ThreadGroupCpu({ FakeThreadCpuSource(longArrayOf(1, 2, 3), cpu, names) }, now = { nanos }).apply { reset() }
        nanos += 2_000_000_000L
        cpu[1L] = 600_000_000L
        cpu[2L] = 300_000_000L
        assertEquals(ThreadGroupCpuPct(25.0, 12.5, null), sampler.sample())
    }

    @Test
    fun `group CPU is null without a thread CPU source`() {
        assertEquals(null, ThreadGroupCpu({ null }).sample())
    }

    @Test
    fun `shared coroutine pool CPU is not attributed to network but dedicated network threads are`() {
        assertEquals(null, threadCpuGroupOf("DefaultDispatcher-worker-1"))
        val cpu = mutableMapOf(1L to 100_000_000L, 2L to 10_000_000L)
        val names = mapOf(1L to "DefaultDispatcher-worker-1", 2L to "HttpClient-1-Worker-0")
        var nanos = 1_000_000_000L
        val sampler = ThreadGroupCpu({ FakeThreadCpuSource(longArrayOf(1, 2), cpu, names) }, now = { nanos }).apply { reset() }
        nanos += 2_000_000_000L
        cpu[1L] = 1_000_000_000L
        cpu[2L] = 110_000_000L
        assertEquals(5.0, sampler.sample()!!.networkPct)
    }

    @Test
    fun `a failed reset clears the previous baseline`() {
        val cpu = mutableMapOf(1L to 100_000_000L)
        var fail = false
        val source = FakeThreadCpuSource(longArrayOf(1), cpu, mapOf(1L to "AWT-EventQueue-0")) { if (fail) error("JMX unavailable") }
        var nanos = 1_000_000_000L
        val sampler = ThreadGroupCpu({ source }, now = { nanos }).apply { reset() }
        nanos += 1_000_000_000L
        cpu[1L] = 600_000_000L
        assertEquals(50.0, sampler.sample()!!.uiPct)
        fail = true
        sampler.reset()
        fail = false
        nanos += 1_000_000_000L
        cpu[1L] = 1_100_000_000L
        assertEquals(null, sampler.sample())
        nanos += 1_000_000_000L
        cpu[1L] = 1_350_000_000L
        assertEquals(25.0, sampler.sample()!!.uiPct)
    }

    @Test
    fun `a worker appearing after baseline capture leaves its group unmeasured`() {
        val cpu = mutableMapOf(1L to 100_000_000L, 2L to -1L)
        val names = mapOf(1L to "AWT-EventQueue-0", 2L to "GC Thread#0")
        var nanos = 1_000_000_000L
        val sampler = ThreadGroupCpu({ FakeThreadCpuSource(longArrayOf(1, 2), cpu, names) }, now = { nanos }).apply { reset() }
        nanos += 1_000_000_000L
        cpu[2L] = 500_000_000L
        assertEquals(ThreadGroupCpuPct(0.0, null, null), sampler.sample())
        nanos += 1_000_000_000L
        cpu[2L] = 750_000_000L
        assertEquals(25.0, sampler.sample()!!.gcPct)
    }

    @Test
    fun `baseline and sample timestamps align when the clock advances during collection`() {
        var nanos = 1_000_000_000L
        val cpu = mutableMapOf(1L to 100_000_000L)
        val source =
            FakeThreadCpuSource(longArrayOf(1), cpu, mapOf(1L to "AWT-EventQueue-0")) {
                nanos += 900_000_000L
                cpu[1L] = cpu.getValue(1L) + 450_000_000L
            }
        val sampler = ThreadGroupCpu({ source }, now = { nanos }).apply { reset() }
        nanos += 100_000_000L
        cpu[1L] = cpu.getValue(1L) + 50_000_000L
        assertEquals(50.0, sampler.sample()!!.uiPct)
    }

    @Test
    fun `linux proc source reads native GC workers that ThreadMXBean cannot see`() {
        val root = Files.createTempDirectory("thread-cpu-proc").toFile()
        try {
            val taskDir = File(root, "task").apply { mkdirs() }
            writeProcTask(taskDir, 201, "GC Thread#0", utime = 10, stime = 0)
            writeProcTask(taskDir, 202, "AWT-EventQueue-0", utime = 10, stime = 0)
            writeProcTask(taskDir, 203, "HttpClient-1-Worker-0", utime = 10, stime = 0)
            writeProcTask(taskDir, 204, "VM Thread", utime = 10, stime = 0)
            val source = linuxGcThreadCpuSource(taskDir)
            assertTrue(source != null)
            assertEquals(setOf(201L, 204L), source.threadIds().toSet())
            assertEquals("GC Thread#0", source.name(201))
            assertEquals("VM Thread", source.name(204))

            var nanos = 1_000_000_000L
            val sampler = ThreadGroupCpu({ linuxGcThreadCpuSource(taskDir) }, now = { nanos }).apply { reset() }
            nanos += 2_000_000_000L
            writeProcTask(taskDir, 201, "GC Thread#0", utime = 60, stime = 0) // +50 ticks = 0.5s
            writeProcTask(taskDir, 204, "VM Thread", utime = 30, stime = 0) // +20 ticks = 0.2s
            assertEquals(ThreadGroupCpuPct(uiPct = null, gcPct = 35.0, networkPct = null), sampler.sample())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `combined source keeps overlapping Java thread ids and OS tids distinct`() {
        val root = Files.createTempDirectory("thread-cpu-combined").toFile()
        try {
            val taskDir = File(root, "task").apply { mkdirs() }
            // Deliberately reuse id 1 for both the Java UI thread and the native GC worker: OS tids
            // overlap JVM thread ids, and a shared namespace would compare unrelated CPU totals.
            writeProcTask(taskDir, 1, "GC Thread#0", utime = 10, stime = 0)
            val javaCpu = mutableMapOf(1L to 100_000_000L)
            val java = FakeThreadCpuSource(longArrayOf(1), javaCpu, mapOf(1L to "AWT-EventQueue-0"))
            var nanos = 1_000_000_000L
            val sampler =
                ThreadGroupCpu({ combinedThreadCpuSource(java, linuxGcThreadCpuSource(taskDir)) }, now = { nanos }).apply { reset() }
            nanos += 2_000_000_000L
            javaCpu[1L] = javaCpu.getValue(1L) + 500_000_000L // 25% of one core
            writeProcTask(taskDir, 1, "GC Thread#0", utime = 35, stime = 0) // +25 ticks = 0.25s -> 12.5%
            assertEquals(ThreadGroupCpuPct(uiPct = 25.0, gcPct = 12.5, networkPct = null), sampler.sample())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `native GC source is absent when the platform has no proc task directory`() {
        val root = Files.createTempDirectory("thread-cpu-missing").toFile()
        try {
            assertNull(linuxGcThreadCpuSource(File(root, "absent")))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `linux proc source observes native GC threads of the running JVM`() {
        val taskDir = File("/proc/self/task")
        if (!taskDir.isDirectory) return
        val source = linuxGcThreadCpuSource(taskDir)
        assertTrue(source != null)
        val names = source.threadIds().asIterable().mapNotNull { source.name(it) }
        assertTrue(names.isNotEmpty(), "expected a native GC or VM thread in $taskDir")
        assertTrue(names.all { threadCpuGroupOf(it) == ThreadCpuGroup.GC })
    }

    private fun writeProcTask(
        taskDir: File,
        tid: Long,
        name: String,
        utime: Long,
        stime: Long,
    ) {
        val dir = File(taskDir, tid.toString()).apply { mkdirs() }
        File(dir, "comm").writeText(name)
        // Fields after ')': state,ppid,pgrp,session,tty,tpgid,flags,minflt,cminflt,majflt,cmajflt,utime,stime
        File(dir, "stat").writeText("$tid ($name) S 1 $tid $tid 0 -1 4194560 0 0 0 0 $utime $stime 0 0 20 0 1 0 0\n")
    }
}
