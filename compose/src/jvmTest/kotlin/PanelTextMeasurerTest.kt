import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import warlockfe.warlock3.compose.ui.window.LocalPanelTextMeasurerObserver
import warlockfe.warlock3.compose.ui.window.PanelObjectLayout
import warlockfe.warlock3.compose.ui.window.PanelProgressBar
import warlockfe.warlock3.core.client.PanelObject
import warlockfe.warlock3.core.client.Percentage
import warlockfe.warlock3.core.text.WarlockColor
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private fun bar(id: String) = PanelObject.ProgressBar(id, null, null, null, null, null, null, null, null, Percentage(50), "50%")

@OptIn(ExperimentalTestApi::class)
class PanelTextMeasurerTest {
    @Test
    fun barsInsideAPanelShareOneTextMeasurer() =
        runComposeUiTest {
            val used = mutableMapOf<String, TextMeasurer>()
            setContent {
                CompositionLocalProvider(LocalPanelTextMeasurerObserver provides { id, m -> used[id] = m }) {
                    PanelObjectLayout(dataObjects = listOf(bar("stamina"), bar("mana"))) { data, skinObject ->
                        PanelProgressBar(skinObject, data as PanelObject.ProgressBar, TextStyle.Default, Modifier.size(120.dp, 20.dp))
                    }
                }
            }
            waitForIdle()
            val stamina = assertNotNull(used["stamina"], "the stamina bar should resolve a measurer")
            assertSame(stamina, used["mana"], "both bars should use the panel's measurer")
        }

    @Test
    fun standaloneBarDrawsItsLabelWithoutAProvider() =
        runComposeUiTest {
            setContent {
                PanelProgressBar(
                    null,
                    bar("stamina"),
                    TextStyle(fontSize = 40.sp),
                    Modifier.size(200.dp, 60.dp),
                    textColorOverride = WarlockColor(255, 0, 0),
                )
            }
            waitForIdle()
            val pixels = onRoot().captureToImage().toPixelMap()
            val drewLabel =
                (0 until pixels.height).any { y ->
                    (0 until pixels.width).any { x -> pixels[x, y].let { it.red > 0.8f && it.green < 0.3f && it.blue < 0.3f } }
                }
            assertTrue(drewLabel, "the standalone bar should draw its label")
        }
}
