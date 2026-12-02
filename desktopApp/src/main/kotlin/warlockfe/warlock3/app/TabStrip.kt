package warlockfe.warlock3.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState

/** The tab's title, reset to "loading" whenever composition moves to a different tab. */
@Composable
internal fun rememberTabSubtitle(
    tab: GameState,
    titles: (GameState) -> Flow<String> = { it.getTitle() },
): State<String> = key(tab) { titles(tab).collectAsState("loading") }

/** Rows are keyed by tab so removing one cannot shift another's state or close button; styling is passed in so a test can render it. */
@Composable
internal fun GameWindowTabStrip(
    tabs: List<GameState>,
    activeTab: GameState,
    onSelect: (GameState) -> Unit,
    onClose: (GameState) -> Unit,
    onAddTab: () -> Unit,
    background: Color,
    contentColor: Color,
    textStyle: TextStyle,
    titles: (GameState) -> Flow<String> = { it.getTitle() },
) {
    val textColor = ColorProducer { contentColor }
    Row(
        Modifier
            .fillMaxWidth()
            .background(background)
            .horizontalScroll(rememberScrollState())
            .padding(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        tabs.forEach { tab ->
            key(tab) {
                val title by rememberTabSubtitle(tab, titles)
                Row(
                    Modifier
                        .background(contentColor.copy(alpha = if (tab === activeTab) 0.12f else 0f))
                        .clickable { onSelect(tab) }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(title, Modifier, style = textStyle, color = textColor, maxLines = 1)
                    BasicText("×", Modifier.padding(start = 6.dp).clickable { onClose(tab) }, style = textStyle, color = textColor)
                }
            }
        }
        BasicText("+", Modifier.padding(4.dp).clickable(onClick = onAddTab), style = textStyle, color = textColor)
    }
}

internal fun GameState.getTitle(): Flow<String> =
    when (val screen = this.screen) {
        GameScreen.Dashboard -> {
            flow { emit("Dashboard") }
        }

        is GameScreen.ConnectedGameState -> {
            combine(
                screen.viewModel.windowTitle,
                screen.viewModel.character,
            ) { windowTitle, character ->
                windowTitle ?: character?.name ?: "Loading..."
            }
        }

        is GameScreen.NewGameState -> {
            flow { emit("New game") }
        }

        is GameScreen.ErrorState -> {
            flow { emit("Error") }
        }
    }
