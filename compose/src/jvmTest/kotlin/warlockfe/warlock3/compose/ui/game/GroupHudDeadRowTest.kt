package warlockfe.warlock3.compose.ui.game

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test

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
}
