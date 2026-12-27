package warlockfe.warlock3.compose.ui.window

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.layout.onLayoutRectChanged
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.max
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import co.touchlab.kermit.Logger
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import coil3.size.Size
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import warlockfe.warlock3.compose.util.ClearContextMenuItemKey
import warlockfe.warlock3.compose.util.CloseContextMenuItemKey
import warlockfe.warlock3.compose.util.CopyContextMenuItemKey
import warlockfe.warlock3.compose.util.LocalBaseStyle
import warlockfe.warlock3.compose.util.LocalWindowMenuActions
import warlockfe.warlock3.compose.util.SelectAllContextMenuItemKey
import warlockfe.warlock3.compose.util.SettingsContextMenuItemKey
import warlockfe.warlock3.compose.util.WindowMenuActions
import warlockfe.warlock3.compose.util.addItem
import warlockfe.warlock3.compose.util.createFontFamily
import warlockfe.warlock3.compose.util.onPress
import warlockfe.warlock3.compose.util.toColor
import warlockfe.warlock3.core.client.WarlockAction
import warlockfe.warlock3.core.client.WarlockMenuData
import warlockfe.warlock3.core.macro.ScrollEvent
import warlockfe.warlock3.core.text.FontConfig
import warlockfe.warlock3.core.text.StyleDefinition
import warlockfe.warlock3.core.text.toFontConfig
import warlockfe.warlock3.core.window.ClientBackgroundImage

/**
 * Platform-agnostic window view: the frame, header, stream/panel dispatch, render loop and scroll
 * handling shared by desktop and mobile. What differs between toolkits - surface, header chrome,
 * scrollbar, context menu, panel content - comes in as slots.
 */
@Composable
internal fun WindowViewScaffold(
    uiState: WindowUiState,
    canHide: Boolean,
    defaultStyle: StyleDefinition,
    isSelected: Boolean,
    openWindows: List<String>,
    menuData: WarlockMenuData?,
    onActionClick: (WarlockAction) -> Int?,
    onCloseClick: () -> Unit,
    onSelect: () -> Unit,
    onOpenWindowSettings: () -> Unit,
    clearStream: () -> Unit,
    defaultFontSize: TextUnit,
    surface: @Composable (modifier: Modifier, content: @Composable () -> Unit) -> Unit,
    header: @Composable (title: String, onSettingsClick: () -> Unit) -> Unit,
    listContainer: @Composable (
        scrollState: LazyListState,
        heightModel: LazyListMeasuredScrollModel,
        content: @Composable () -> Unit,
    ) -> Unit,
    actionContextMenu: @Composable (offset: Offset?, menuData: WarlockMenuData, onDismiss: () -> Unit) -> Unit,
    panelContent: @Composable (
        data: PanelWindowData,
        style: StyleDefinition,
        font: FontConfig?,
        scale: Float?,
        onAction: (WarlockAction) -> Unit,
    ) -> Unit,
    modifier: Modifier = Modifier,
) {
    val window by uiState.windowInfo
    val scrollState = rememberLazyListState()

    val title = (window?.title ?: uiState.name) + (window?.subtitle ?: "")
    val currentOnSelect by rememberUpdatedState(onSelect)

    surface(
        modifier
            .onFocusChanged { focusState ->
                if (focusState.hasFocus) {
                    onSelect()
                }
            }.onPress(PointerEventPass.Initial) {
                // Initial pass and never consumed, so text selection, links and header buttons
                // still see the press.
                currentOnSelect()
            }.semantics {
                paneTitle = title
            },
    ) {
        Column {
            header(title, onOpenWindowSettings)

            when (val data = uiState.data) {
                is StreamWindowData -> {
                    WindowViewContent(
                        modifier =
                            Modifier.addTextContextMenuOptions(
                                canHide = canHide,
                                showSettingsDialog = onOpenWindowSettings,
                                onClearClick = clearStream,
                                onCloseClick = onCloseClick,
                                selectionController = LocalWindowSelectionController.current,
                                windowName = uiState.name,
                                actions = LocalWindowMenuActions.current,
                                clipboard = LocalClipboard.current,
                            ),
                        windowName = uiState.name,
                        stream = data.stream,
                        scrollState = scrollState,
                        style = uiState.style.mergeWith(defaultStyle),
                        font = uiState.font,
                        backgroundImage = window?.backgroundImage,
                        openWindows = openWindows,
                        menuData = menuData,
                        onActionClick = onActionClick,
                        defaultFontSize = defaultFontSize,
                        listContainer = listContainer,
                        actionContextMenu = actionContextMenu,
                    )
                }

                is PanelWindowData -> {
                    // Panel widgets open the same server-driven menu as stream links: the action
                    // returns a menu id, and the popup anchors where the press landed.
                    var clickOffset by remember { mutableStateOf<Offset?>(null) }
                    var openMenuId by remember { mutableStateOf<Int?>(null) }
                    val currentOnActionClick by rememberUpdatedState(onActionClick)
                    Box(
                        Modifier.onPress(PointerEventPass.Initial) { event ->
                            clickOffset = event.changes.firstOrNull()?.position
                        },
                    ) {
                        panelContent(
                            data,
                            uiState.style.mergeWith(defaultStyle),
                            uiState.font,
                            uiState.scale,
                        ) { action ->
                            openMenuId = currentOnActionClick(action)
                        }
                        if (menuData != null && menuData.id == openMenuId) {
                            actionContextMenu(clickOffset, menuData) { openMenuId = null }
                        }
                    }
                }

                else -> {
                    // Loading
                }
            }
        }
    }
}

@Composable
private fun WindowViewContent(
    windowName: String,
    stream: ComposeTextStream,
    scrollState: LazyListState,
    style: StyleDefinition,
    font: FontConfig?,
    backgroundImage: ClientBackgroundImage?,
    openWindows: List<String>,
    menuData: WarlockMenuData?,
    onActionClick: (WarlockAction) -> Int?,
    defaultFontSize: TextUnit,
    listContainer: @Composable (
        scrollState: LazyListState,
        heightModel: LazyListMeasuredScrollModel,
        content: @Composable () -> Unit,
    ) -> Unit,
    actionContextMenu: @Composable (offset: Offset?, menuData: WarlockMenuData, onDismiss: () -> Unit) -> Unit,
    modifier: Modifier = Modifier,
) {
    val frameStart = remember(windowName) { WindowFrameTiming(windowName) }
    frameStart.start()
    val backgroundColor = flashedBackground(windowName, style.backgroundColor.toColor())
    val textColor = style.textColor.toColor()
    // The window's base (normal) font: its per-window override if set, otherwise the character default.
    val effectiveFont = font ?: LocalBaseStyle.current.toFontConfig()
    val fontFamily = effectiveFont?.family?.let { createFontFamily(it) }
    val fontSize = effectiveFont?.size?.sp ?: defaultFontSize
    val fontWeight = effectiveFont?.weight?.let { FontWeight(it) }
    // The text style shared by the rendered row and the off-screen height measurer, so a measured
    // height matches what the row lays out. (Color does not affect height; the measurer ignores it.)
    val fontStyle = if (style.italic) FontStyle.Italic else null
    val textDecoration = if (style.underline) TextDecoration.Underline else null
    val rowTextStyle =
        remember(textColor, fontFamily, fontSize, fontWeight, fontStyle, textDecoration) {
            TextStyle(
                color = textColor,
                fontFamily = fontFamily,
                fontSize = fontSize,
                fontWeight = fontWeight,
                fontStyle = fontStyle,
                textDecoration = textDecoration,
            )
        }

    // Collected here but read in the places that need it - the list's item provider, effects and
    // layout model - rather than during this scope's composition: reading `lines` here made every
    // appended line recompose the whole window body (selection container, background, scrollbar).
    val linesState = stream.lines.collectAsState(emptyList())

    val measuredHeights = remember { mutableStateMapOf<Long, Int>() }
    SideEffect {
        frameStart.lineCount = linesState.value.size
        frameStart.heights = measuredHeights
        WindowFrameTelemetry.record(frameStart, null)
    }

    val findController = LocalWindowFindController.current
    val findUiState by findController.state.collectAsState()
    val activeFind = findUiState?.takeIf { it.windowName == windowName }

    var clickOffset by remember { mutableStateOf<Offset?>(null) }
    var openMenuId by remember { mutableStateOf<Int?>(null) }

    val currentOnActionClick by rememberUpdatedState(onActionClick)
    DisposableEffect(stream) {
        stream.actionHandler = { action ->
            Logger.d { "action clicked: $action" }
            openMenuId = currentOnActionClick(action)
        }
        onDispose {
            stream.actionHandler = null
        }
    }

    // Keyed because the phone runs every tab through this one call site: a shared state would
    // carry a selection into the next window, anchored in rows that are already gone.
    val state = key(windowName) { rememberWindowSelectionState() }
    // Keeps the rows a selection may be anchored in composed while it lives, and drops the
    // selection when one of them goes anyway; see [SelectionRowPins] for why Compose's own
    // pinning is not enough. The indices only line up once the list has re-measured the
    // current lines; a trim that has arrived since leaves totalItemsCount stale, and
    // visibleRowSerials reports no viewport so the pins guard every composed row instead.
    val rowPins =
        rememberSelectionRowPins(state) {
            val layoutInfo = scrollState.layoutInfo
            val lines = linesState.value
            visibleRowSerials(
                visibleIndices = layoutInfo.visibleItemsInfo.map { it.index },
                totalItemsCount = layoutInfo.totalItemsCount,
                lineCount = lines.size,
                serialAt = { lines.getOrNull(it)?.serialNumber },
            )
        }
    val keyModulusState = remember { KeyModulusState() }

    Box(
        modifier.fillMaxSize().frameTiming(frameStart).onPress(PointerEventPass.Initial) { event ->
            Logger.d { "Click: $event" }
            clickOffset = event.changes.firstOrNull()?.position
        },
    ) {
        // So {copy} and {selectall} can reach this window. The clipboard is a composition local.
        val selectionController = LocalWindowSelectionController.current
        val clipboard = LocalClipboard.current
        DisposableEffect(selectionController, windowName, state, rowPins, clipboard) {
            selectionController.clipboard = clipboard
            selectionController.register(
                windowName,
                object : WindowSelection {
                    override val selectedTexts
                        get() =
                            runCatching { state.selectedTexts }.getOrElse { e ->
                                if (e is CancellationException) throw e
                                Logger.w(e) { "Could not read window selection" }
                                emptyList()
                            }

                    override fun selectAll() = rowPins.selectAll()

                    override val pinnedSerials: Set<Long> get() = rowPins.pinnedSerials.toSet()
                },
            )
            onDispose { selectionController.unregister(windowName) }
        }
        // So the scroll macros can reach this window while it is composed; see [WindowScrollController].
        val scrollController = LocalWindowScrollController.current
        val scrollScope = rememberCoroutineScope()
        DisposableEffect(scrollController, windowName, scrollState) {
            val handler: (ScrollEvent) -> Unit = { event ->
                scrollScope.launch { scrollState.applyScrollEvent(event, windowName) }
            }
            scrollController.register(windowName, handler)
            onDispose { scrollController.unregister(windowName, handler) }
        }
        SelectionContainer(
            state = state,
            modifier = Modifier.pinSelectionRows(rowPins),
        ) {
            BoxWithConstraints(
                Modifier
                    .fillMaxSize()
                    .clipToBounds()
                    .background(backgroundColor),
            ) {
                backgroundImage?.takeIf { it.image.isNotBlank() }?.let { image ->
                    WindowBackgroundImage(
                        backgroundImage = image,
                        width = maxWidth,
                        height = maxHeight,
                        modifier = Modifier.align(image.backgroundAlignment()),
                    )
                }
                val currentOpenWindows = rememberUpdatedState(openWindows)
                val heightModel =
                    remember(measuredHeights) {
                        LazyListMeasuredScrollModel(
                            state = scrollState,
                            itemCount = { linesState.value.size },
                            keyAt = { index -> linesState.value.getOrNull(index)?.serialNumber },
                            isRendered = { index ->
                                val list = linesState.value
                                index in list.indices &&
                                    list.rendersContent(index, currentOpenWindows.value)
                            },
                            measuredHeights = measuredHeights,
                        )
                    }
                // Drop heights for lines that have left the buffer: otherwise the map grows an
                // entry per line ever rendered, and stale values skew the scroll model's average.
                LaunchedEffect(measuredHeights) {
                    snapshotFlow { linesState.value.firstOrNull()?.serialNumber }
                        .filterNotNull()
                        .collect { oldest -> heightModel.removeHeightsBefore(oldest) }
                }
                listContainer(scrollState, heightModel) {
                    LazyColumn(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .padding(vertical = 4.dp)
                                .semantics {
                                    isTraversalGroup = true
                                    liveRegion = LiveRegionMode.Polite
                                },
                        state = scrollState,
                    ) {
                        // Read in the list's item-provider lambda so a new line updates the rows
                        // here without recomposing the window body that hosts this list.
                        val lines = linesState.value
                        frameStart.lineCount = lines.size
                        // A local capture, not a state read in the key lambda: the lambda must use
                        // the modulus that matches the `lines` snapshot it closes over, or prefetch
                        // through an old item provider could pair old serials with a new modulus and
                        // produce duplicate keys.
                        val keyModulus = keyModulusState.next(lines.serialSpan(), rowPins.dragging)
                        // Compose never evicts LazyLayoutItemContentFactory's per-key cache, so
                        // ever-increasing serials retained an entry per line displayed - ~45k a
                        // minute under a heavy stream. Keys only have to be unique among the rows
                        // present at once; see [lazyItemKeyModulus].
                        items(
                            count = lines.size,
                            key = { index -> lines[index].serialNumber % keyModulus },
                        ) { index ->
                            when (val line = lines[index]) {
                                is StreamTextLine -> {
                                    // The single source of truth for whether a line paints a row -
                                    // the scroll model keys its heights off it too - and it
                                    // guarantees non-null text when it does.
                                    if (lines.rendersContent(index, openWindows)) {
                                        val lineText = line.text ?: return@items
                                        rowPins.PinnedRow(line.serialNumber)
                                        Box(
                                            modifier =
                                                Modifier
                                                    .fillMaxWidth()
                                                    // Fires only on a size change.
                                                    .recordRowHeight(line.serialNumber, heightModel::recordHeight)
                                                    .background(
                                                        line.entireLineStyle?.backgroundColor?.toColor()
                                                            ?: Color.Unspecified,
                                                    ).padding(start = streamRowStartPadding, end = streamRowEndPadding),
                                        ) {
                                            BasicText(
                                                text =
                                                    if (activeFind != null) {
                                                        val ranges =
                                                            activeFind.matchRangesBySerial[line.serialNumber]
                                                        if (ranges != null) {
                                                            lineText.withFindHighlight(
                                                                ranges = ranges,
                                                                currentRange =
                                                                    if (line.serialNumber == activeFind.currentSerial) {
                                                                        activeFind.currentRange
                                                                    } else {
                                                                        null
                                                                    },
                                                            )
                                                        } else {
                                                            lineText
                                                        }
                                                    } else {
                                                        lineText
                                                    },
                                                style = rowTextStyle,
                                            )
                                        }
                                    }
                                }

                                is StreamImageLine -> {
                                    val defaultHeight = streamImageRowHeight
                                    Box(
                                        Modifier
                                            .height(defaultHeight)
                                            .fillMaxWidth()
                                            .zIndex(1f)
                                            // The row slot stays at defaultHeight even when a hovered
                                            // image overflows it, so this is what the list lays out.
                                            .recordRowHeight(line.serialNumber, heightModel::recordHeight),
                                    ) {
                                        val painter =
                                            rememberAsyncImagePainter(
                                                ImageRequest
                                                    .Builder(LocalPlatformContext.current)
                                                    .data(line.url)
                                                    .size(Size.ORIGINAL)
                                                    .build(),
                                            )
                                        val painterState by painter.state.collectAsState()
                                        when (val state = painterState) {
                                            is AsyncImagePainter.State.Success -> {
                                                val interactionSource = remember { MutableInteractionSource() }
                                                val hovered by interactionSource.collectIsHoveredAsState()
                                                Logger.d { "Hovered: $hovered" }
                                                val height =
                                                    if (hovered) {
                                                        with(LocalDensity.current) {
                                                            max(
                                                                state.result.image.height
                                                                    .toDp(),
                                                                defaultHeight,
                                                            )
                                                        }
                                                    } else {
                                                        defaultHeight
                                                    }
                                                Image(
                                                    modifier =
                                                        Modifier
                                                            .hoverable(interactionSource)
                                                            .wrapContentSize(unbounded = true, align = Alignment.TopStart)
                                                            .animateContentSize()
                                                            .height(height),
                                                    painter = painter,
                                                    contentDescription = null,
                                                )
                                            }

                                            else -> {}
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (activeFind != null) {
            FindOverlay(
                state = activeFind,
                onQueryChange = findController::setQuery,
                onNext = findController::next,
                onPrevious = findController::previous,
                onClose = findController::close,
                onFocusChanged = findController::setFocused,
                modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
            )
        }
        // Anchors to this box rather than the enclosing Column, which sits above the header.
        if (menuData != null && menuData.id == openMenuId) {
            actionContextMenu(clickOffset, menuData) { openMenuId = null }
        }
    }

    // Jump the current find match into view. While find is active, suppress the sticky auto-scroll
    // below so newly-arriving lines don't yank the view away from the match.
    LaunchedEffect(activeFind?.currentSerial) {
        val serial = activeFind?.currentSerial
        if (serial != null) {
            val index = linesState.value.indexOfFirst { it.serialNumber == serial }
            if (index >= 0) {
                scrollState.scrollToItem(index)
            }
        }
    }

    var sticky by remember { mutableStateOf(true) }
    val currentActiveFind = rememberUpdatedState(activeFind)
    LaunchedEffect(linesState, scrollState, rowPins) {
        // Collected rather than read as effect keys so appending a line never recomposes this
        // scope: only the list's item provider and this scroll follow-up run.
        var followJob: Job? = null
        snapshotFlow { linesState.value.lastOrNull()?.serialNumber }
            .collect { lastSerial ->
                // A newer line supersedes any follow still pending, even when this line is
                // suppressed (drag/find) or the buffer is empty: otherwise the older scroll could
                // later resume and move the viewport away from what the user selected.
                followJob?.cancel()
                followJob = null
                if (lastSerial != null &&
                    shouldFollowLatest(
                        sticky = sticky,
                        hasActiveFind = currentActiveFind.value != null,
                        dragging = rowPins.dragging,
                    )
                ) {
                    val lastIndex = linesState.value.lastIndex
                    if (lastIndex > -1 && linesState.value.lastOrNull()?.serialNumber == lastSerial) {
                        // A child job so a user scroll (higher mutation priority) cancelling this
                        // scroll cannot cancel the collector and stop following future lines.
                        followJob = launch { scrollState.scrollToItem(lastIndex) }
                    }
                }
            }
    }
    LaunchedEffect(scrollState) {
        // If the user scrolled back and they can scroll forward, stop being sticky
        // if the window can't be scrolled forward, be sticky again
        snapshotFlow { scrollState.lastScrolledBackward to scrollState.canScrollForward }
            .collect { (scrolledBackward, canScrollForward) ->
                if (scrolledBackward && canScrollForward) {
                    sticky = false
                } else if (!canScrollForward) {
                    sticky = true
                }
            }
    }
}

/**
 * Whether newly-arriving text should scroll to the latest line. Paused while a find is active or
 * while a selection drag is in progress, so neither gets yanked away from what was chosen.
 */
internal fun shouldFollowLatest(
    sticky: Boolean,
    hasActiveFind: Boolean,
    dragging: Boolean,
): Boolean = sticky && !hasActiveFind && !dragging

/** The story window menu's item keys in order. Copy needs [hasActions] and a selection; Select all needs [hasActions]. */
internal fun storyWindowMenuItemKeys(
    hasSelection: Boolean,
    hasActions: Boolean,
    canHide: Boolean,
): List<Any> =
    buildList {
        if (hasActions && hasSelection) add(CopyContextMenuItemKey)
        if (hasActions) add(SelectAllContextMenuItemKey)
        add(SettingsContextMenuItemKey)
        add(ClearContextMenuItemKey)
        if (canHide) add(CloseContextMenuItemKey)
    }

/** One entry in the story window menu. [onClick] runs the action and then invokes [close]. */
internal class StoryMenuItem(
    val key: Any,
    val label: String,
    val onClick: (close: () -> Unit) -> Unit,
)

/** The story window menu's items in order. Copy needs actions and a selection; Select all needs actions. */
internal fun storyWindowMenuItems(
    hasSelection: Boolean,
    actions: WindowMenuActions?,
    windowName: String,
    clipboard: Clipboard,
    canHide: Boolean,
    showSettingsDialog: () -> Unit,
    onClearClick: () -> Unit,
    onCloseClick: () -> Unit,
): List<StoryMenuItem> {
    val keys = storyWindowMenuItemKeys(hasSelection, actions != null, canHide)
    return buildList {
        if (CopyContextMenuItemKey in keys) {
            add(
                StoryMenuItem(CopyContextMenuItemKey, "Copy") { close ->
                    actions?.copy(windowName, clipboard)
                    close()
                },
            )
        }
        if (SelectAllContextMenuItemKey in keys) {
            add(
                StoryMenuItem(SelectAllContextMenuItemKey, "Select all") { close ->
                    actions?.selectAll(windowName)
                    close()
                },
            )
        }
        add(
            StoryMenuItem(SettingsContextMenuItemKey, "Window settings ...") { close ->
                showSettingsDialog()
                close()
            },
        )
        add(
            StoryMenuItem(ClearContextMenuItemKey, "Clear window") { close ->
                onClearClick()
                close()
            },
        )
        if (canHide) {
            add(
                StoryMenuItem(CloseContextMenuItemKey, "Hide window") { close ->
                    onCloseClick()
                    close()
                },
            )
        }
    }
}

@Composable
internal fun Modifier.addTextContextMenuOptions(
    canHide: Boolean,
    showSettingsDialog: () -> Unit,
    onClearClick: () -> Unit,
    onCloseClick: () -> Unit,
    selectionController: WindowSelectionController,
    windowName: String,
    actions: WindowMenuActions?,
    clipboard: Clipboard,
): Modifier =
    this
        // Compose's SelectionContainer adds its own Copy and Select all; drop those two.
        .filterTextContextMenuComponents {
            it.key != TextContextMenuKeys.CopyKey && it.key != TextContextMenuKeys.SelectAllKey
        }.appendTextContextMenuComponents {
            val hasSelection =
                runCatching {
                    selectionController
                        .selectionFor(windowName)
                        ?.selectedTexts
                        .orEmpty()
                        .isNotEmpty()
                }.getOrElse { e ->
                    if (e is CancellationException) throw e
                    Logger.w(e) { "Could not read window selection for menu" }
                    false
                }
            for (item in storyWindowMenuItems(
                hasSelection,
                actions,
                windowName,
                clipboard,
                canHide,
                showSettingsDialog,
                onClearClick,
                onCloseClick,
            )) {
                if (item.key == SettingsContextMenuItemKey) separator()
                addItem(key = item.key, label = item.label) {
                    item.onClick { close() }
                }
            }
        }

/**
 * The width of the serial-number range the displayed lines occupy: one past the distance from the
 * oldest shown line to the newest. Serial numbers are handed out in order, so however many lines a
 * filter hides, every shown line falls inside this range.
 */
internal fun List<StreamLine>.serialSpan(): Long = if (isEmpty()) 0L else last().serialNumber - first().serialNumber + 1

/**
 * A modulus that folds ever-increasing serial numbers into a bounded set of lazy-list item keys.
 *
 * Keys must be unique among the rows present at once, and nothing more: a key that repeats after a
 * line is gone just reuses its cache entry, which is the point. Rows occupy a contiguous serial
 * range [serialSpan] wide, so any modulus greater than that span maps them to distinct keys. This
 * returns at least twice the span (and never less than [MIN_LAZY_ITEM_KEY_MODULUS]), rounded up to
 * a power of two so it changes rarely - a change re-keys every row, costing one full recomposition
 * of the list, so with the default scrollback it settles during warmup and then holds.
 */
internal fun lazyItemKeyModulus(serialSpan: Long): Long {
    var modulus = MIN_LAZY_ITEM_KEY_MODULUS
    // The rows on screen come out of the scrollback buffer, which removeLines caps, so the span has
    // a ceiling of about a million and this doubles nine times at the very most. Doubling rather
    // than computing a bit length keeps the growth obvious; halving the modulus rather than doubling
    // the span keeps the comparison away from any overflow question.
    while (modulus / 2 <= serialSpan) {
        modulus *= 2
    }
    return modulus
}

// Comfortably above the default scrollback, so the common case never re-keys after warmup.
private const val MIN_LAZY_ITEM_KEY_MODULUS = 4096L

/**
 * Holds the lazy item key modulus between updates of the item provider. A plain holder rather than
 * snapshot state: the provider reads and advances it while rebuilding the rows, and that must not
 * invalidate the composition that hosts the list.
 */
private class KeyModulusState {
    private var modulus: Long? = null

    fun next(
        serialSpan: Long,
        dragging: Boolean,
    ): Long {
        val current = modulus ?: lazyItemKeyModulus(serialSpan)
        return nextKeyModulus(current, serialSpan, dragging).also { modulus = it }
    }
}

/**
 * The modulus to key the lazy list with now, given the one it was keyed with before. While the user
 * is dragging a selection, holding a modulus that still exceeds the current span avoids re-keying
 * every row mid-gesture; a span that catches up forces the growth anyway, since keys must stay
 * distinct among the rows present at once.
 */
internal fun nextKeyModulus(
    currentModulus: Long,
    serialSpan: Long,
    dragging: Boolean,
): Long = if (dragging && currentModulus > serialSpan) currentModulus else lazyItemKeyModulus(serialSpan)
