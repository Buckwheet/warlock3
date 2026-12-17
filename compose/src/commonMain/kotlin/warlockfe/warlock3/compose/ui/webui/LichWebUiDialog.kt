package warlockfe.warlock3.compose.ui.webui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonElement
import warlockfe.warlock3.core.webui.LichWebUiConnectionState
import warlockfe.warlock3.core.webui.WebUiPageDescriptor

@Composable
fun LichWebUiDialog(
    controller: LichWebUiDialogController,
    modifier: Modifier = Modifier,
) {
    val state by controller.state.collectAsState()
    if (!state.isOpen) return
    LichWebUiDialogContent(
        state = state,
        onSelectPage = controller::selectPage,
        onEvent = controller::dispatchEvent,
        onClose = controller::close,
        modifier = modifier,
    )
}

@Composable
fun LichWebUiDialogContent(
    state: LichWebUiDialogState,
    onSelectPage: (String) -> Unit,
    onEvent: (cid: String, event: String, payload: JsonElement?) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.border(1.dp, Color.Gray).background(Color.White),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .background(Color(0xFFEFEFEF))
                    .padding(8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(text = "Lich WebUI")
            BasicText(
                text = state.connectionState.statusLabel(),
                modifier =
                    Modifier
                        .weight(1f)
                        .background(Color(0xFFD6E4F0))
                        .border(1.dp, Color(0xFF7A9CC6))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
            )
            Box(
                modifier =
                    Modifier
                        .border(1.dp, Color.Gray)
                        .clickable(role = Role.Button, onClick = onClose)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                BasicText(text = "Close")
            }
        }

        state.lastRefusal?.let { refusal ->
            BasicText(
                text = refusal.message,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .background(Color(0xFFFFE0E0))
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
                        onSelectPage = onSelectPage,
                    )
                }
            }
        }

        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val render = state.activeRender
            if (render != null) {
                LichWebUiNodeView(node = render.tree, onEvent = onEvent)
            } else {
                when (val connection = state.connectionState) {
                    is LichWebUiConnectionState.Failed -> {
                        BasicText(text = connection.message)
                    }

                    is LichWebUiConnectionState.Connecting -> {
                        BasicText(text = "Connecting...")
                    }

                    else -> {
                        BasicText(text = "Waiting for WebUI page...")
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
    onSelectPage: (String) -> Unit,
) {
    Box(
        modifier =
            Modifier
                .background(if (selected) Color(0xFFCCCCCC) else Color.Transparent)
                .border(1.dp, if (selected) Color.DarkGray else Color.LightGray)
                .clickable(role = Role.Tab) { onSelectPage(page.address) }
                .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        BasicText(text = page.title.ifBlank { page.address })
    }
}

private fun LichWebUiConnectionState.statusLabel(): String =
    when (this) {
        is LichWebUiConnectionState.Disconnected -> "Disconnected"
        is LichWebUiConnectionState.Connecting -> "Connecting..."
        is LichWebUiConnectionState.Connected -> "Connected"
        is LichWebUiConnectionState.Failed -> "Error: $message"
    }
