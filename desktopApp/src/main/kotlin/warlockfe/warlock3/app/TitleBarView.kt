package warlockfe.warlock3.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.nucleusframework.window.DecoratedWindowScope
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.jewel.foundation.modifier.onHover
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.foundation.theme.LocalContentColor
import org.jetbrains.jewel.ui.component.PopupMenu
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.separator
import warlockfe.warlock3.compose.desktop.theme.WarlockTitleBar
import warlockfe.warlock3.compose.generated.resources.Res
import warlockfe.warlock3.compose.generated.resources.space_dashboard
import warlockfe.warlock3.compose.generated.resources.space_dashboard_filled

/**
 * The title bar's open-menu state, kept plain so it can be tested on the JVM the desktop tests run
 * on: Jewel ships Java 25 bytecode, which those tests cannot load. [trigger] closes the open menu
 * before running the item, so a menu action cannot leave its popup showing.
 */
internal class TitleBarMenuState {
    var openMenu by mutableStateOf<String?>(null)

    fun toggle(title: String) {
        openMenu = if (openMenu == title) null else title
    }

    fun trigger(item: AppMenuItem) {
        openMenu = null
        item.onClick()
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun DecoratedWindowScope.TitleBarView(
    title: String,
    sideBarVisible: Boolean,
    showSideBar: (Boolean) -> Unit,
    isConnected: Boolean,
    disconnected: Boolean,
    canReconnect: Boolean,
    reconnect: () -> Unit,
    goToDashboard: () -> Unit,
    openNewTab: () -> Unit,
    menus: List<AppMenu>,
) {
    val contentColor = LocalContentColor.current
    WarlockTitleBar {
        Row(
            modifier = Modifier.align(Alignment.Start).padding(start = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isConnected) {
                val windowsShape = RoundedCornerShape(5.dp)
                Row(
                    modifier =
                        Modifier
                            .clip(windowsShape)
                            // Outlined "pill" so it reads as a button; fills when the list is open.
                            // Border/background draw within the bounds, so the title bar height is unchanged.
                            .background(
                                if (sideBarVisible) contentColor.copy(alpha = 0.15f) else Color.Transparent,
                            ).border(Dp.Hairline, contentColor.copy(alpha = 0.5f), windowsShape)
                            .clickable { showSideBar(!sideBarVisible) }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(
                        modifier = Modifier.size(16.dp),
                        painter =
                            painterResource(
                                if (sideBarVisible) {
                                    Res.drawable.space_dashboard_filled
                                } else {
                                    Res.drawable.space_dashboard
                                },
                            ),
                        colorFilter = ColorFilter.tint(contentColor),
                        contentDescription = null,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("Windows")
                }
            }
            // Compose's native MenuBar is AWT, which a Tao window does not have, so every OS gets
            // the menus as popups in the title bar.
            val menuState = remember { TitleBarMenuState() }
            menus.forEach { menu ->
                Box {
                    MenuTriggerButton(
                        text = menu.title,
                        // Hover switches menus only while one is already open (matching a menu bar).
                        onHover = { if (menuState.openMenu != null) menuState.openMenu = menu.title },
                        onClick = { menuState.toggle(menu.title) },
                    )
                    if (menuState.openMenu == menu.title) {
                        PopupMenu(
                            onDismissRequest = {
                                menuState.openMenu = null
                                true
                            },
                            horizontalAlignment = Alignment.Start,
                        ) {
                            menu.items.forEach { item ->
                                if (item == null) {
                                    separator()
                                } else {
                                    selectableItem(
                                        selected = false,
                                        enabled = item.enabled,
                                        onClick = { menuState.trigger(item) },
                                    ) {
                                        Text(item.label)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            // Visible even when a single tab hides the tab strip (and its "+").
            Spacer(Modifier.width(6.dp))
            TitleBarPill(text = "+ New tab", onClick = openNewTab)
        }
        Text(
            modifier = Modifier.align(Alignment.CenterHorizontally),
            text = title,
            maxLines = 1,
        )
        if (isConnected) {
            Row(
                modifier = Modifier.align(Alignment.End).padding(end = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when {
                    !disconnected -> TitleBarPill(text = "Connected", dotColor = ConnectedColor)

                    // Disconnected: the status indicator becomes a reconnect action when possible.
                    canReconnect -> TitleBarPill(text = "Reconnect", onClick = reconnect)

                    else -> TitleBarPill(text = "Disconnected", dotColor = DisconnectedColor)
                }
                if (disconnected) {
                    TitleBarPill(text = "Dashboard", onClick = goToDashboard)
                }
            }
        }
    }
}

private val ConnectedColor = Color(0xFF86D6A0)
private val DisconnectedColor = Color(0xFFE5484D)

@Composable
private fun TitleBarPill(
    text: String,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    dotColor: Color? = null,
) = TitleBarPillContent(text, LocalContentColor.current, JewelTheme.defaultTextStyle, modifier, onClick, dotColor)

/** Plain Compose so the JDK 21 desktop tests can compose and measure the production pill. */
internal object TitleBarPillContent {
    @Composable
    operator fun invoke(
        text: String,
        contentColor: Color,
        textStyle: TextStyle,
        modifier: Modifier = Modifier,
        onClick: (() -> Unit)? = null,
        dotColor: Color? = null,
    ) {
        val shape = RoundedCornerShape(5.dp)
        Row(
            modifier =
                modifier
                    .clip(shape)
                    .border(Dp.Hairline, contentColor.copy(alpha = 0.5f), shape)
                    .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (dotColor != null) {
                Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(dotColor))
                Spacer(Modifier.width(6.dp))
            }
            BasicText(text, maxLines = 1, style = textStyle, color = { contentColor })
        }
    }
}

@Composable
private fun MenuTriggerButton(
    text: String,
    onHover: () -> Unit,
    onClick: () -> Unit,
) {
    Box(
        modifier =
            Modifier
                .onHover { hovered -> if (hovered) onHover() }
                .clickable(onClick = onClick)
                .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Text(text)
    }
}
