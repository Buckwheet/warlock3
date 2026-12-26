package warlockfe.warlock3.compose.ui.game

import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class GroupHudDeadRowTest {
    private fun hud(member: GroupHudMember): @androidx.compose.runtime.Composable () -> Unit =
        {
            GroupHudView(
                members = listOf(member),
                visibleColumns = GroupHudColumn.defaultSet,
                onToggleColumn = {},
                onSelectMember = {},
            )
        }

    private fun PixelMap.changedPixels(other: PixelMap): Int {
        if (width != other.width || height != other.height) return -1
        var changed = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (this[x, y] != other[x, y]) changed++
            }
        }
        return changed
    }

    @Test
    fun `dead member renders the DEAD badge`() =
        runComposeUiTest {
            setContent(hud(GroupHudMember(id = "tab-1", name = "Prisym", isDead = true)))
            waitForIdle()

            onNodeWithText("DEAD").assertIsDisplayed()
        }

    @Test
    fun `living member does not render the DEAD badge`() =
        runComposeUiTest {
            setContent(hud(GroupHudMember(id = "tab-1", name = "Prisym", isDead = false)))
            waitForIdle()

            onNodeWithText("DEAD").assertDoesNotExist()
        }

    @Test
    fun `dead row pulse animates its background`() =
        runComposeUiTest {
            mainClock.autoAdvance = false
            setContent(hud(GroupHudMember(id = "tab-1", name = "Prisym", isDead = true)))
            mainClock.advanceTimeByFrame()
            waitForIdle()
            val first = onRoot().captureToImage().toPixelMap()

            mainClock.advanceTimeBy(700, ignoreFrameDuration = true)
            mainClock.advanceTimeByFrame()
            waitForIdle()
            val second = onRoot().captureToImage().toPixelMap()

            assertTrue(
                first.changedPixels(second) > 0,
                "dead row pulse should repaint its background as the animation advances",
            )
        }

    @Test
    fun `living row background does not animate`() =
        runComposeUiTest {
            mainClock.autoAdvance = false
            setContent(hud(GroupHudMember(id = "tab-1", name = "Prisym", isDead = false)))
            mainClock.advanceTimeByFrame()
            waitForIdle()
            val first = onRoot().captureToImage().toPixelMap()

            mainClock.advanceTimeBy(700, ignoreFrameDuration = true)
            mainClock.advanceTimeByFrame()
            waitForIdle()
            val second = onRoot().captureToImage().toPixelMap()

            assertEquals(0, first.changedPixels(second))
        }
}
