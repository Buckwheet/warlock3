package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import warlockfe.warlock3.core.client.PanelObject
import warlockfe.warlock3.core.client.PulseInfo
import warlockfe.warlock3.wrayth.util.pulseTimerObjects
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * The Timers window's rows use the label as measured by the panel renderer, not a fixed 16-pixel
 * step: a larger font makes each label taller than its 21-pixel minimum, and the next countdown
 * must start below it rather than on top of it.
 */
@OptIn(ExperimentalTestApi::class)
class PulseTimerLayoutTest {
    @Test
    fun theCountdownsDoNotOverlapInALargerFont() =
        runComposeUiTest {
            val bounds = mutableStateMapOf<String, Rect>()
            val pulse = PulseInfo(time = Instant.fromEpochSeconds(1_798_207_450), manaNext = true, minSeconds = 46, maxSeconds = 75)
            setContent {
                PanelObjectLayout(
                    dataObjects = pulseTimerObjects(pulse, sincePulse = 0.seconds),
                    modifier = Modifier.size(300.dp, 300.dp),
                ) { data, _ ->
                    when (data) {
                        is PanelObject.Label -> {
                            Box(
                                Modifier
                                    .onGloballyPositioned { bounds[data.id] = it.boundsInRoot() }
                                    .padding(horizontal = 4.dp),
                            ) {
                                BasicText(
                                    text = data.value ?: "",
                                    style = TextStyle(fontSize = 32.sp),
                                    maxLines = 1,
                                )
                            }
                        }

                        is PanelObject.ProgressBar -> {
                            Box(
                                Modifier
                                    .onGloballyPositioned { bounds[data.id] = it.boundsInRoot() },
                            )
                        }

                        else -> {
                            Unit
                        }
                    }
                }
            }
            waitForIdle()

            val manaLabel = bounds.getValue("lmanaPulse")
            val vitalsLabel = bounds.getValue("lvitalsPulse")
            assertTrue(
                manaLabel.height > 21f,
                "the fixture must make the label taller than the 21-pixel minimum, was ${manaLabel.height}",
            )
            assertTrue(
                vitalsLabel.top >= manaLabel.bottom,
                "the second countdown overlaps the first: $manaLabel then $vitalsLabel",
            )
            val vitalsBar = bounds.getValue("vitalsPulse")
            assertTrue(
                vitalsBar.top >= manaLabel.bottom,
                "the second bar overlaps the first row: $manaLabel then $vitalsBar",
            )
            assertTrue(
                vitalsLabel.top < vitalsBar.bottom && vitalsBar.top < vitalsLabel.bottom,
                "the second bar is not on its countdown's row: $vitalsLabel and $vitalsBar",
            )
        }
}
