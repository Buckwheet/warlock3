package warlockfe.warlock3.compose.ui.webui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonElement
import warlockfe.warlock3.compose.util.LocalDarkTheme
import warlockfe.warlock3.core.webui.LichWebUiConnectionState
import warlockfe.warlock3.core.webui.WebUiPageDescriptor

@Composable
fun LichWebUiDialog(
    controller: LichWebUiDialogController,
    modifier: Modifier = Modifier,
) {
    val state by controller.state.collectAsState()
    if (!state.isOpen) return
    val colors = if (LocalDarkTheme.current) LichWebUiTheme.dark else LichWebUiTheme.light
    CompositionLocalProvider(LocalLichWebUiColors provides colors) {
        LichWebUiDialogContent(
            state = state,
            onSelectPage = controller::selectPage,
            onEvent = controller::dispatchEvent,
            onClose = controller::close,
            modifier = modifier,
        )
    }
}

@Composable
fun LichWebUiDialogContent(
    state: LichWebUiDialogState,
    onSelectPage: (String) -> Unit,
    onEvent: (cid: String, event: String, payload: JsonElement?) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalLichWebUiColors.current
    Column(
        modifier = modifier.border(1.dp, colors.border).background(colors.background),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .background(colors.surface)
                    .padding(8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(text = "Lich WebUI", style = TextStyle(color = colors.text))
            BasicText(
                text = state.connectionState.statusLabel(),
                style = TextStyle(color = colors.text),
                modifier =
                    Modifier
                        .weight(1f)
                        .background(colors.inputBackground)
                        .border(1.dp, colors.border)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
            )
            Box(
                modifier =
                    Modifier
                        .background(colors.inputBackground)
                        .border(1.dp, colors.border)
                        .clickable(role = Role.Button, onClick = onClose)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                BasicText(text = "Close", style = TextStyle(color = colors.text))
            }
        }

        state.lastRefusal?.let { refusal ->
            BasicText(
                text = refusal.message,
                style = TextStyle(color = colors.errorText),
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .background(colors.errorBackground)
                        .padding(8.dp),
            )
        }

        if (state.pages.isNotEmpty()) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                state.pages.forEach { page ->
                    PageTab(
                        page = page,
                        selected = page.address == state.selectedPageAddress,
                        colors = colors,
                        onSelectPage = onSelectPage,
                    )
                }
            }
        }

        WebUiVerticalScrollColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            colors = colors,
        ) {
            val render = state.activeRender
            if (render != null) {
                LichWebUiNodeView(node = render.tree, onEvent = onEvent, colors = colors)
            } else {
                when (val connection = state.connectionState) {
                    is LichWebUiConnectionState.Failed -> {
                        BasicText(text = connection.message, style = TextStyle(color = colors.errorText))
                    }

                    is LichWebUiConnectionState.Connecting -> {
                        BasicText(text = "Connecting...", style = TextStyle(color = colors.mutedText))
                    }

                    else -> {
                        BasicText(text = "Waiting for WebUI page...", style = TextStyle(color = colors.mutedText))
                    }
                }
            }
        }
    }
}

@Composable
private fun PageTab(
    page: WebUiPageDescriptor,
    selected: Boolean,
    colors: LichWebUiColors,
    onSelectPage: (String) -> Unit,
) {
    Box(
        modifier =
            Modifier
                .background(if (selected) colors.accent else Color.Transparent)
                .border(1.dp, if (selected) colors.accent else colors.border)
                .clickable(role = Role.Tab) { onSelectPage(page.address) }
                .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        BasicText(
            text = page.title.ifBlank { page.address },
            style = TextStyle(color = if (selected) Color.White else colors.mutedText),
        )
    }
}

private fun LichWebUiConnectionState.statusLabel(): String =
    when (this) {
        is LichWebUiConnectionState.Disconnected -> "Disconnected"
        is LichWebUiConnectionState.Connecting -> "Connecting..."
        is LichWebUiConnectionState.Connected -> "Connected"
        is LichWebUiConnectionState.Failed -> "Error: $message"
    }
