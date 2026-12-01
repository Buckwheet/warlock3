package warlockfe.warlock3.app

import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private object FakeBridge {
    @JvmStatic
    private fun fakeNativeA11yIsActive(): Boolean = true
}

class A11yGaugesTest {
    private fun readA11y(read: () -> Int): Long {
        val reg = MetricRegistry()
        A11yGauges(reg, read)
        return reg.snapshotJson()["a11y.active"]!!.jsonPrimitive.long
    }

    @Test
    fun `a supplier that reports active reads 1`() {
        assertEquals(1L, readA11y { 1 })
    }

    @Test
    fun `a supplier that reports inactive reads 0`() {
        assertEquals(0L, readA11y { 0 })
    }

    @Test
    fun `a throwing supplier reads -1 and no exception escapes`() {
        assertEquals(-1L, readA11y { throw UnsatisfiedLinkError("no lib") })
    }

    @Test
    fun `registering the gauge does not call the supplier`() {
        var calls = 0
        A11yGauges(MetricRegistry()) {
            calls += 1
            1
        }
        assertEquals(0, calls)
    }

    @Test
    fun `the gauge name is in the registry and no bare a11y key is`() {
        val reg = MetricRegistry()
        A11yGauges(reg)
        val snap = reg.snapshotJson()
        assertTrue(snap.containsKey("a11y.active"))
        assertFalse(snap.containsKey("a11y"))
        val fresh = MetricRegistry()
        assertFalse(fresh.snapshotJson().containsKey("a11y.active"))
    }

    @Test
    fun `a11yFlag maps true to 1, false to 0`() {
        assertEquals(1, a11yFlag(true))
        assertEquals(0, a11yFlag(false))
    }

    @Test
    fun `a11yFlag maps null and a non-boolean to -1`() {
        assertEquals(-1, a11yFlag(null))
        assertEquals(-1, a11yFlag("yes"))
    }

    @Test
    fun `the default reader never throws and reads -1, 0 or 1`() {
        assertTrue(readNativeA11yActive() in setOf(-1, 0, 1))
    }

    @Test
    fun `Main wires the a11y gauge up`() {
        val src = File("src/main/kotlin/warlockfe/warlock3/app/Main.kt").readText()
        assertTrue(src.contains("A11yGauges(metricRegistry)"))
    }

    @Test
    fun `a non-public native method is readable via reflection`() {
        assertEquals(1, readStaticBoolean("warlockfe.warlock3.app.FakeBridge", "fakeNativeA11yIsActive"))
    }
}
