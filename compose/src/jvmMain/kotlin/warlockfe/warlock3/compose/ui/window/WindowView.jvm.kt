package warlockfe.warlock3.compose.ui.window

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.PopupPositionProvider
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.ui.component.PopupMenu
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.separator
import warlockfe.warlock3.compose.desktop.ui.game.gameChrome
import warlockfe.warlock3.compose.desktop.ui.window.DesktopPanelContent
import warlockfe.warlock3.compose.shim.WarlockNavMenuItem
import warlockfe.warlock3.compose.shim.WarlockScrollableColumn
import warlockfe.warlock3.compose.util.toColor
import warlockfe.warlock3.core.client.WarlockAction
import warlockfe.warlock3.core.client.WarlockMenuData
import warlockfe.warlock3.core.client.WarlockMenuItem
import warlockfe.warlock3.core.text.StyleDefinition
import warlockfe.warlock3.core.window.WindowType

// The breathing room a game panel's widgets get inside their window.
private val PANEL_PADDING = 8.dp

private val titleSmallStyle =
    TextStyle(
        fontSize = 14.sp,
        fontWeight = FontWeight.Medium,
        lineHeight = 20.sp,
    )

@Composable
actual fun WindowView(
    uiState: WindowUiState,
    canHide: Boolean,
    defaultStyle: StyleDefinition,
    isSelected: Boolean,
    openWindows: List<String>,
    menuData: WarlockMenuData?,
    onActionClick: (WarlockAction) -> Int?,
    onCloseClick: () -> Unit,
    onOpenWindowSettings: () -> Unit,
    onSelect: () -> Unit,
    modifier: Modifier,
    headerModifier: Modifier,
    showHeader: Boolean,
    clearStream: () -> Unit,
) {
    WindowViewScaffold(
        uiState = uiState,
        canHide = canHide,
        defaultStyle = defaultStyle,
        isSelected = isSelected,
        openWindows = openWindows,
        menuData = menuData,
        onActionClick = onActionClick,
        onCloseClick = onCloseClick,
        onSelect = onSelect,
        onOpenWindowSettings = onOpenWindowSettings,
        clearStream = clearStream,
        modifier = modifier,
        defaultFontSize = JewelTheme.defaultTextStyle.fontSize,
        surface = { surfaceModifier, content ->
            // No frame of its own: the background, rounded corners and border are drawn around the
            // whole dock pane by WarlockDockingRenderer, so they enclose the dock's header too.
            Box(surfaceModifier) {
                content()
            }
        },
        header = { title, onSettingsClick ->
            if (!showHeader) return@WindowViewScaffold
            WindowHeader(
                modifier =
                    headerModifier
                        .background(
                            color = if (isSelected) gameChrome.accent else gameChrome.header,
                            shape = RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp),
                        ).fillMaxWidth(),
                title = {
                    Text(
                        text = title,
                        color =
                            if (isSelected) {
                                gameChrome.accentText
                            } else {
                                gameChrome.textMuted
                            },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = titleSmallStyle,
                    )
                },
                canHide = canHide,
                isSelected = isSelected,
                onSettingsClick = onSettingsClick,
                // A panel is a fixed layout of widgets with no text stream behind it, so there is
                // nothing for "Clear window" to clear. Key off the window kind rather than the data:
                // a restored window has no data until the server re-announces it, and offering Clear
                // in that gap would mint the phantom stream this guard exists to prevent.
                onClearClick =
                    clearStream.takeIf {
                        uiState.windowInfo.value?.windowType == WindowType.STREAM
                    },
                onCloseClick = onCloseClick,
            )
        },
        listContainer = { _, heightModel, content ->
            DesktopStreamListContainer(heightModel, content = content)
        },
        actionContextMenu = { offset, menu, onDismiss ->
            ActionContextMenu(offset = offset, menuData = menu, onDismiss = onDismiss)
        },
        panelContent = { data, style, font, scale, onAction ->
            // The panel scrolls, so its content has no height of its own - but the game positions a
            // widget the panel `align`s to the bottom or middle against the height it thinks the
            // panel has, which is the height on screen. Hand that down as a minimum so those widgets
            // land where the game meant them to, while taller content still grows and scrolls.
            BoxWithConstraints(Modifier.fillMaxSize()) {
                // A parent that imposes no height of its own leaves `maxHeight` infinite, which is no
                // use as a minimum; the panel measures bottom anchors against its own content there.
                val visibleHeight =
                    if (constraints.hasBoundedHeight) {
                        (maxHeight - PANEL_PADDING * 2).coerceAtLeast(0.dp)
                    } else {
                        0.dp
                    }
                WarlockScrollableColumn(
                    Modifier
                        .fillMaxSize()
                        .background(style.backgroundColor.toColor()),
                ) {
                    val dataObjects by data.panelData.objects.collectAsState()
                    DesktopPanelContent(
                        dataObjects = dataObjects,
                        panelId = data.panelData.id,
                        modifier = Modifier.padding(PANEL_PADDING).heightIn(min = visibleHeight),
                        onAction = onAction,
                        style = style,
                        font = font,
                        scale = scale,
                    )
                }
            }
        },
    )
}

/**
 * Wraps the stream's lazy list in the desktop scrollbar. The stock lazy-list scrollbar (Jewel's
 * `VerticallyScrollableContainer`) extrapolates the content size from the average height of the
 * visible lines, so its thumb jumps when lines wrap to different heights. Drive a native scrollbar
 * from a custom adapter backed by per-line measured heights instead; the LazyColumn still handles
 * wheel scrolling.
 *
 * Kept as its own composable so the stream's scrollbar - and the layout-derived `canScroll` state
 * it reads during composition - can be exercised by the window's measure-ordering regression test.
 */
@Composable
internal fun DesktopStreamListContainer(
    heightModel: LazyListMeasuredScrollModel,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(modifier.fillMaxSize()) {
        content()
        val scrollbar = scrollbarSkinColors
        // Share an interaction source with the scrollbar so the track gutter follows the thumb's
        // own state: VerticalScrollbar drives its highlight from this same source (hoverable +
        // DragInteraction), so the gutter fades in (to its skin alpha) exactly when the thumb does
        // and stays hidden while idle. canScroll keeps the lane clear when content fits.
        val interactionSource = remember { MutableInteractionSource() }
        val hovered by interactionSource.collectIsHoveredAsState()
        val dragged by interactionSource.collectIsDraggedAsState()
        val canScroll by remember(heightModel) { derivedStateOf { heightModel.contentSize > heightModel.viewportSize } }
        println("LIST_CONTAINER_COMPOSE canScroll=$canScroll")
        val gutterAlpha by animateFloatAsState(
            targetValue = if (canScroll && (hovered || dragged)) 0.1f else 0f,
            label = "scrollbarGutter",
        )
        MeasuredScrollbar(
            heightModel = heightModel,
            interactionSource = interactionSource,
            thumbColor = scrollbar.thumb,
            modifier =
                Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .width(8.dp)
                    .background(scrollbar.gutter.copy(alpha = gutterAlpha))
                    .padding(top = 2.dp, bottom = 4.dp),
        )
    }
}

private fun thumbMetrics(
    model: LazyListMeasuredScrollModel,
    trackHeight: Float,
    minThumb: Float,
): Triple<Float, Float, Double> {
    val content = model.contentSize
    val viewport = model.viewportSize
    val max = (content - viewport).coerceAtLeast(0.0)
    val thumb =
        (trackHeight * (if (content > 0.0) (viewport / content).coerceIn(0.0, 1.0) else 1.0))
            .toFloat()
            .coerceIn(minThumb.coerceAtMost(trackHeight), trackHeight)
    val top = if (max > 0.0) (model.scrollOffset / max).coerceIn(0.0, 1.0).toFloat() * (trackHeight - thumb).coerceAtLeast(0f) else 0f
    return Triple(top, thumb, max)
}

@Composable
private fun MeasuredScrollbar(
    heightModel: LazyListMeasuredScrollModel,
    interactionSource: MutableInteractionSource,
    thumbColor: Color,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    Box(
        modifier
            .hoverable(interactionSource)
            .drawBehind {
                val (top, thumb, max) = thumbMetrics(heightModel, size.height, 24.dp.toPx())
                if (max > 0.0 && thumb < size.height) {
                    drawRoundRect(thumbColor, Offset(0f, top), Size(size.width, thumb), CornerRadius(4.dp.toPx()))
                }
            }.pointerInput(heightModel, interactionSource) {
                val minThumb = 24.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val (initialTop, initialThumb, initialMax) = thumbMetrics(heightModel, size.height.toFloat(), minThumb)
                    if (initialMax <= 0.0 || initialThumb >= size.height) {
                        waitForUpOrCancellation()
                        return@awaitEachGesture
                    }
                    down.consume()
                    val onThumb = down.position.y in initialTop..(initialTop + initialThumb)
                    var pointerY = down.position.y
                    val dir = if (pointerY < initialTop) -1 else 1

                    fun pageStep() {
                        val (top, thumb, max) = thumbMetrics(heightModel, size.height.toFloat(), minThumb)
                        val outside = if (dir < 0) pointerY < top else pointerY > top + thumb
                        val target = (heightModel.scrollOffset + dir * heightModel.viewportSize).coerceIn(0.0, max)
                        if (outside && target != heightModel.scrollOffset) scope.launch { heightModel.scrollTo(target) }
                    }
                    val drag = if (onThumb) DragInteraction.Start().also { interactionSource.tryEmit(it) } else null
                    val repeat =
                        if (onThumb) {
                            null
                        } else {
                            pageStep()
                            scope.launch {
                                delay(viewConfiguration.longPressTimeoutMillis)
                                while (true) {
                                    pageStep()
                                    delay(100L)
                                }
                            }
                        }
                    try {
                        val grab = down.position.y - initialTop
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            pointerY = change.position.y
                            change.consume()
                            if (!change.pressed) break
                            if (onThumb) {
                                val (_, thumb, max) = thumbMetrics(heightModel, size.height.toFloat(), minThumb)
                                val travel = (size.height - thumb).coerceAtLeast(1f)
                                scope.launch { heightModel.scrollTo((pointerY - grab).coerceIn(0f, travel) / travel * max) }
                            }
                        }
                    } finally {
                        repeat?.cancel()
                        drag?.let { interactionSource.tryEmit(DragInteraction.Stop(it)) }
                    }
                }
            },
    )
}

private class OffsetPositionProvider(
    private val anchorPx: IntOffset,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val x =
            (anchorBounds.left + anchorPx.x)
                .coerceAtMost(windowSize.width - popupContentSize.width)
                .coerceAtLeast(0)
        val y =
            (anchorBounds.top + anchorPx.y)
                .coerceAtMost(windowSize.height - popupContentSize.height)
                .coerceAtLeast(0)
        return IntOffset(x, y)
    }
}

private sealed interface MenuNode {
    val label: String
}

private class MenuActionNode(
    override val label: String,
    val action: suspend () -> Unit,
) : MenuNode

private class MenuCategoryNode(
    override val label: String,
    val children: List<MenuNode>,
) : MenuNode

/**
 * Builds the drill-down menu tree from the flat item list, preserving the legacy category encoding:
 * the top-level grouping key is `category` up to the first `-`; a key containing `_` denotes a
 * submenu whose label is the part after the `_`. Within a submenu, items are grouped by the second
 * `-` segment, which (when present) is itself a verbatim sub-submenu label.
 */
private fun buildMenuTree(items: List<WarlockMenuItem>): List<MenuNode> {
    val groups = items.groupBy { it.category.split('-').first() }
    return groups.keys.sorted().flatMap { category ->
        val groupItems = groups.getValue(category)
        if (!category.contains('_')) {
            groupItems.map { MenuActionNode(it.label, it.action) }
        } else {
            val subgroups = groupItems.groupBy { it.category.split('-').getOrNull(1) }
            val children =
                buildList {
                    subgroups[null]?.forEach { add(MenuActionNode(it.label, it.action)) }
                    subgroups.keys.filterNotNull().sorted().forEach { subcategory ->
                        add(
                            MenuCategoryNode(
                                label = subcategory,
                                children = subgroups.getValue(subcategory).map { MenuActionNode(it.label, it.action) },
                            ),
                        )
                    }
                }
            listOf(MenuCategoryNode(label = category.split('_').getOrNull(1) ?: "Unknown", children = children))
        }
    }
}

@Composable
private fun ActionContextMenu(
    offset: Offset?,
    menuData: WarlockMenuData,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val anchorPx =
        offset?.let { IntOffset(it.x.toInt(), it.y.toInt()) } ?: IntOffset.Zero
    val positionProvider = remember(anchorPx) { OffsetPositionProvider(anchorPx) }
    // Items arrive asynchronously after the menu opens (initially empty), so key on the items, not
    // the menu id, or the tree would stay empty.
    val rootNodes = remember(menuData.items) { buildMenuTree(menuData.items) }
    // Nested popups grab focus on desktop and trap interaction, so we navigate within a single
    // popup instead: each category drills in, the back row returns to the previous level. Reset the
    // drill path only when a new menu opens (id changes), not when items load for the current one.
    var path by remember(menuData.id) { mutableStateOf<List<MenuCategoryNode>>(emptyList()) }
    PopupMenu(
        onDismissRequest = {
            onDismiss()
            true
        },
        popupPositionProvider = positionProvider,
    ) {
        val currentNodes = path.lastOrNull()?.children ?: rootNodes
        // Navigation rows use passiveItem + a custom clickable: Jewel's selectableItem force-closes
        // the whole menu on click, which would dismiss the popup instead of drilling in/out.
        if (path.isNotEmpty()) {
            passiveItem {
                WarlockNavMenuItem(
                    label = path.last().label,
                    leading = "\u2190",
                    onClick = { path = path.dropLast(1) },
                )
            }
            separator()
        }
        currentNodes.forEach { node ->
            when (node) {
                is MenuActionNode -> {
                    selectableItem(
                        selected = false,
                        onClick = {
                            scope.launch {
                                node.action()
                                onDismiss()
                            }
                        },
                    ) {
                        Text(node.label)
                    }
                }

                is MenuCategoryNode -> {
                    passiveItem {
                        WarlockNavMenuItem(
                            label = node.label,
                            trailing = "\u203A",
                            onClick = { path = path + node },
                        )
                    }
                }
            }
        }
    }
}
