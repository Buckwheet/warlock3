package warlockfe.warlock3.compose.ui.window

import kotlin.test.Test
import kotlin.test.assertEquals

class WindowRegistryScrollCapTest {
    @Test
    fun mainStreamKeepsConfiguredMaxLines() {
        assertEquals(2000, effectiveMaxScrollLines("main", 2000))
    }

    @Test
    fun secondaryStreamIsCappedAtSecondaryMax() {
        assertEquals(SECONDARY_MAX_SCROLL_LINES, effectiveMaxScrollLines("thoughts", 2000))
        assertEquals(500, effectiveMaxScrollLines("thoughts", 2000))
    }

    @Test
    fun secondaryStreamRespectsSmallerConfiguredCap() {
        assertEquals(200, effectiveMaxScrollLines("thoughts", 200))
    }

    @Test
    fun nonPositiveConfiguredValueStillCapsSecondaryStream() {
        assertEquals(500, effectiveMaxScrollLines("thoughts", 0))
        assertEquals(0, effectiveMaxScrollLines("main", 0))
    }
}
