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
    fun `linux private memory prefers RssAnon and falls back to VmData`() {
        assertEquals(1.0, parseLinuxPrivateBytesMb("VmData:\t 2048 kB\nRssAnon:\t 1024 kB\n"))
        assertEquals(2.0, parseLinuxPrivateBytesMb("VmData:\t 2048 kB\n"))
        assertEquals(null, parseLinuxPrivateBytesMb("VmSize:\t 2048 kB\n"))
        assertEquals(2.0, parseLinuxPrivateBytesMb("RssAnon:\t not-a-number kB\nVmData:\t 2048 kB\n"))
        assertEquals(null, parseLinuxPrivateBytesMb("RssAnon:\t 1024 TB\n"))
        assertEquals(null, parseLinuxPrivateBytesMb(""))
    }

    @Test
    fun `private bytes dispatch reuses windows committed memory and parses linux status`() {
        assertEquals(512.0, readPrivateBytesMb("Windows 11", linuxStatus = { null }, windowsCommittedBytes = { (512 * mb).toLong() }))
        assertEquals(null, readPrivateBytesMb("Windows 11", linuxStatus = { null }, windowsCommittedBytes = { null }))
        assertEquals(null, readPrivateBytesMb("Windows 11", linuxStatus = { null }, windowsCommittedBytes = { -1L }))
        assertEquals(2.0, readPrivateBytesMb("Linux", linuxStatus = { "VmData:\t 2048 kB\n" }, windowsCommittedBytes = { null }))
        assertEquals(null, readPrivateBytesMb("Linux", linuxStatus = { null }, windowsCommittedBytes = { null }))
    }

    @Test
    fun `macos private memory parses phys_footprint and returns null when unavailable`() {
        assertEquals(1.0, parseMacosPrivateBytesMb("Footprint: 8 MB\nphys_footprint: 1024 KB\nphys_footprint_peak: 9 GB\n"))
        assertEquals(64.0, parseMacosPrivateBytesMb("reasonix [1]: 64-bit Footprint: 64 MB (16384 bytes per page)\n"))
        assertEquals(1.5, parseMacosPrivateBytesMb("phys_footprint: 1572864 B\n"))
        assertEquals(null, parseMacosPrivateBytesMb("phys_footprint: 512 parsecs\nFootprint: none\n"))
        assertEquals(null, parseMacosPrivateBytesMb(""))
        val mac = { f: () -> String? ->
            readPrivateBytesMb("Mac OS X", linuxStatus = { null }, windowsCommittedBytes = { null }, macosFootprint = f)
        }
        assertEquals(2.0, mac { "Footprint: 1 MB\nphys_footprint: 2048 KB\n" })
        assertEquals(null, mac { null })
        assertEquals(null, mac { "Footprint: ???\n" })
        assertEquals(null, mac { error("footprint unavailable") })
    }

    @Test
    fun `the processMemory capability is false when the OS bean has no committed size`() {
        val registry = MetricRegistry()
        registerOffHeap(registry, supported = false)
        assertEquals(kotlinx.serialization.json.JsonPrimitive(false), registry.capabilitiesJson()["processMemory"])
    }
}
