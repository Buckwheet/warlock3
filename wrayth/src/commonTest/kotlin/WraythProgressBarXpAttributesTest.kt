import warlockfe.warlock3.core.client.PanelObject
import warlockfe.warlock3.wrayth.protocol.WraythDialogObjectEvent
import warlockfe.warlock3.wrayth.protocol.WraythProtocolHandler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WraythProgressBarXpAttributesTest {
    private fun progressBar(line: String): PanelObject.ProgressBar =
        WraythProtocolHandler()
            .parseLine(line)
            .filterIsInstance<WraythDialogObjectEvent>()
            .single()
            .data as PanelObject.ProgressBar

    @Test
    fun mindStatePreservesXpAttributes() {
        val bar =
            progressBar(
                "<progressBar id='mindState' value='100' text='saturated' field_exp='1200' " +
                    "max_field_exp='1200' exp='15000000' ascension_exp='250000' until_next='2500'/>",
            )
        assertEquals(1200L, bar.fieldExp)
        assertEquals(1200L, bar.maxFieldExp)
        assertEquals(15000000L, bar.exp)
        assertEquals(250000L, bar.ascensionExp)
        assertEquals(2500L, bar.untilNext)
    }

    @Test
    fun plainHealthBarLeavesXpAttributesNull() {
        val bar = progressBar("<progressBar id='health' value='100' text='100/100'/>")
        assertNull(bar.fieldExp)
        assertNull(bar.maxFieldExp)
        assertNull(bar.exp)
        assertNull(bar.ascensionExp)
        assertNull(bar.untilNext)
    }
}
