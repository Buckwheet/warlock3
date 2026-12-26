package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OffHeapMemoryTest {
    private val mb = 1024.0 * 1024.0

    @Test
    fun `the gap is process committed minus heap and non-heap committed`() {
        val registry = MetricRegistry()
        registerOffHeap(
            registry,
            processCommitted = { (1000 * mb).toLong() },
            committedPools = { (300 * mb).toLong() to (200 * mb).toLong() },
        )
        assertEquals(
            500.0,
            registry
                .read()["process.offHeapGapMb"]!!
                .jsonPrimitive.content
                .toDouble(),
        )
    }

    @Test
    fun `committedMb is the process figure in MB`() {
        val registry = MetricRegistry()
        registerOffHeap(
            registry,
            processCommitted = { (1000 * mb).toLong() },
            committedPools = { (300 * mb).toLong() to (200 * mb).toLong() },
        )
        assertEquals(
            1000.0,
            registry
                .read()["process.committedMb"]!!
                .jsonPrimitive.content
                .toDouble(),
        )
    }

    @Test
    fun `without process memory both gauges are JSON null, never 0`() {
        val registry = MetricRegistry()
        registerOffHeap(
            registry,
            processCommitted = { null },
            committedPools = { (300 * mb).toLong() to (200 * mb).toLong() },
        )
        val read = registry.read()
        assertEquals(JsonNull, read["process.committedMb"])
        assertEquals(JsonNull, read["process.offHeapGapMb"])
        assertFalse(read["process.committedMb"]!!.jsonPrimitive.content == "0.0")
        assertFalse(read["process.offHeapGapMb"]!!.jsonPrimitive.content == "0.0")
    }

    @Test
    fun `private bytes parses linux and macos output and routes by os`() {
        assertEquals(1.0, parseLinuxPrivateBytesMb("VmData:\t 2048 kB\nRssAnon:\t 1024 kB\n"))
        assertEquals(2.0, parseLinuxPrivateBytesMb("RssAnon:\t bad kB\nVmData:\t 2048 kB\n"))
        assertEquals(null, parseLinuxPrivateBytesMb("VmSize:\t 2048 kB\nRssAnon:\t 1024 TB\n"))
        assertEquals(1.5, parseMacosPrivateBytesMb("Footprint: 8 MB\nphys_footprint: 1572864 B\nphys_footprint_peak: 9 GB\n"))
        assertEquals(null, parseMacosPrivateBytesMb("phys_footprint: 512 parsecs\nFootprint: none\n"))
        assertEquals(512.0, readPrivateBytesMb("Windows 11", { null }, { (512 * mb).toLong() }))
        assertEquals(null, readPrivateBytesMb("Windows 11", { null }, { -1L }))
        assertEquals(2.0, readPrivateBytesMb("Linux", { "VmData:\t 2048 kB\n" }, { null }))
        assertEquals(64.0, readPrivateBytesMb("Mac OS X", { null }, { null }, { "reasonix: 64-bit Footprint: 64 MB\n" }))
        assertEquals(null, readPrivateBytesMb("Mac OS X", { null }, { null }, { error("footprint unavailable") }))
    }

    @Test
    fun `the processMemory capability is false when the OS bean has no committed size`() {
        val registry = MetricRegistry()
        registerOffHeap(registry, supported = false)
        assertEquals(kotlinx.serialization.json.JsonPrimitive(false), registry.capabilitiesJson()["processMemory"])
    }
}
