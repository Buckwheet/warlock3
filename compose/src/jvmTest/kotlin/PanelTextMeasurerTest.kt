import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Density
import warlockfe.warlock3.compose.ui.window.LocalPanelTextMeasurer
import warlockfe.warlock3.compose.ui.window.PanelObjectLayout
import warlockfe.warlock3.compose.ui.window.PanelProgressBar
import warlockfe.warlock3.core.client.PanelObject
import warlockfe.warlock3.core.client.Percentage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame

// A panel gives every bar the same TextMeasurer; PanelProgressBar uses it before remembering its own.
@OptIn(ExperimentalComposeUiApi::class)
class PanelTextMeasurerTest {
    private fun bar(id: String) = PanelObject.ProgressBar(id, null, null, null, null, null, null, null, null, Percentage(50), "50%")

    @Test
    fun barsInsideAPanelShareOneTextMeasurer() {
        val seen = mutableMapOf<String, TextMeasurer?>()
        val scene = ImageComposeScene(width = 200, height = 100, density = Density(1f))
        try {
            scene.setContent {
                PanelObjectLayout(dataObjects = listOf(bar("stamina"), bar("mana"))) { data, skinObject ->
                    seen[data.id] = LocalPanelTextMeasurer.current
                    PanelProgressBar(skinObject, data as PanelObject.ProgressBar, TextStyle.Default)
                }
            }
            scene.render()
            assertEquals(setOf("stamina", "mana"), seen.keys)
            val shared = assertNotNull(seen["stamina"], "a bar in a panel should use the panel's measurer")
            assertSame(shared, seen["mana"])
        } finally {
            scene.close()
        }
    }

    @Test
    fun standaloneBarFallsBackToItsOwnTextMeasurer() {
        var provided: Boolean? = null
        val scene = ImageComposeScene(width = 200, height = 100, density = Density(1f))
        try {
            scene.setContent {
                provided = LocalPanelTextMeasurer.current != null
                PanelProgressBar(null, bar("stamina"), TextStyle.Default)
            }
            scene.render()
            assertFalse(provided ?: true, "no panel should be providing a measurer here")
        } finally {
            scene.close()
        }
    }
}
