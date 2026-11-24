package warlockfe.warlock3.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.foundation.theme.LocalContentColor
import org.jetbrains.jewel.ui.component.Text
import warlockfe.warlock3.compose.generated.resources.Res
import warlockfe.warlock3.compose.generated.resources.add
import warlockfe.warlock3.compose.generated.resources.close
import warlockfe.warlock3.compose.model.GameState

/** The tabs of a window holding more than one game; a single-tab window draws no strip at all. */
@Composable
internal fun GameTabStrip(
    tabs: List<GameState>,
    activeTab: GameState,
    onSelect: (GameState) -> Unit,
    onClose: (GameState) -> Unit,
    onAdd: () -> Unit,
) {
    val contentColor = LocalContentColor.current
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(JewelTheme.globalColors.panelBackground)
                .horizontalScroll(rememberScrollState())
                .padding(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        tabs.forEach { tab ->
            val title by tab.getTitle().collectAsState("loading")
            Row(
                modifier =
                    Modifier
                        .background(contentColor.copy(alpha = if (tab === activeTab) 0.12f else 0f))
                        .clickable { onSelect(tab) }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, maxLines = 1)
                Image(
                    modifier = Modifier.padding(start = 6.dp).size(12.dp).clickable { onClose(tab) },
                    painter = painterResource(Res.drawable.close),
                    colorFilter = ColorFilter.tint(contentColor),
                    contentDescription = "Close tab",
                )
            }
        }
        Image(
            modifier = Modifier.padding(4.dp).size(14.dp).clickable { onAdd() },
            painter = painterResource(Res.drawable.add),
            colorFilter = ColorFilter.tint(contentColor),
            contentDescription = "New tab",
        )
    }
}
