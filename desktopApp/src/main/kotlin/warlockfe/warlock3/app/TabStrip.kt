package warlockfe.warlock3.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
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
    onMoveTab: (tab: GameState, toIndex: Int) -> Unit = { _, _ -> },
) {
    val textColor = ColorProducer { contentColor }
    var draggedTab by remember { mutableStateOf<GameState?>(null) }
    var draggedLeft by remember { mutableFloatStateOf(0f) }
    val tabBounds = remember { mutableStateMapOf<GameState, Rect>() }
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
                val currentTabs by rememberUpdatedState(tabs)
                val currentOnMoveTab by rememberUpdatedState(onMoveTab)
                val isDragged = draggedTab === tab
                DisposableEffect(tab) {
                    onDispose {
                        tabBounds.remove(tab)
                        draggedTab = null
                        draggedLeft = 0f
                    }
                }
                Row(
                    Modifier
                        .zIndex(if (isDragged) 1f else 0f)
                        .onGloballyPositioned { tabBounds[tab] = it.boundsInParent() }
                        .clickable { onSelect(tab) }
                        .pointerInput(tab) {
                            var order = emptyList<GameState>()
                            var bounds = emptyMap<GameState, Rect>()
                            var fromIndex = -1
                            var grabOffsetX = Float.NaN

                            fun finishDrag() {
                                order = emptyList()
                                bounds = emptyMap()
                                fromIndex = -1
                                grabOffsetX = Float.NaN
                                if (draggedTab === tab) {
                                    draggedTab = null
                                    draggedLeft = 0f
                                }
                            }

                            try {
                                detectHorizontalDragGestures(
                                    onDragStart = {
                                        order = currentTabs.toList()
                                        bounds = tabBounds.toMap()
                                        fromIndex = order.indexOf(tab)
                                        grabOffsetX = Float.NaN
                                        draggedLeft = bounds[tab]?.left ?: 0f
                                        draggedTab = tab
                                    },
                                    onHorizontalDrag = { change, dragAmount ->
                                        if (draggedTab !== tab || currentTabs.size != order.size || currentTabs.any { it !in order }) {
                                            finishDrag()
                                            return@detectHorizontalDragGestures
                                        }
                                        if (order == currentTabs &&
                                            order.all { it in tabBounds } &&
                                            order.zipWithNext().all { (l, r) -> tabBounds.getValue(l).left < tabBounds.getValue(r).left }
                                        ) {
                                            bounds = tabBounds.toMap()
                                        }
                                        if (grabOffsetX.isNaN()) grabOffsetX = change.position.x - dragAmount
                                        val layoutLeft = tabBounds[tab]?.left ?: bounds[tab]?.left ?: 0f
                                        val nextLeft = layoutLeft + change.position.x - grabOffsetX
                                        val step = (nextLeft - draggedLeft).compareTo(0f).coerceIn(-1, 1)
                                        draggedLeft = nextLeft
                                        if (fromIndex !in order.indices || step == 0) return@detectHorizontalDragGestures
                                        while (fromIndex + step in order.indices) {
                                            val draggedBounds = bounds[tab] ?: break
                                            val centerX = draggedLeft + draggedBounds.width * 0.5f
                                            val neighborIndex = fromIndex + step
                                            val neighbor = order[neighborIndex]
                                            val neighborBounds = bounds[neighbor] ?: break
                                            if ((centerX - neighborBounds.center.x) * step <= 0f) break
                                            currentOnMoveTab(tab, neighborIndex)
                                            val toRight = step > 0
                                            val nLeft = if (toRight) draggedBounds.left else neighborBounds.left + draggedBounds.width
                                            val dLeft = if (toRight) draggedBounds.left + neighborBounds.width else neighborBounds.left
                                            bounds = bounds + (neighbor to neighborBounds.atLeft(nLeft))
                                            bounds = bounds + (tab to draggedBounds.atLeft(dLeft))
                                            order = order.toMutableList().apply { add(neighborIndex, removeAt(fromIndex)) }
                                            fromIndex = neighborIndex
                                        }
                                    },
                                    onDragEnd = { finishDrag() },
                                    onDragCancel = { finishDrag() },
                                )
                            } finally {
                                // A density change can cancel this coroutine without onDragCancel or disposal.
                                finishDrag()
                            }
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        Modifier
                            .graphicsLayer {
                                translationX = if (isDragged) draggedLeft - (tabBounds[tab]?.left ?: draggedLeft) else 0f
                            }.background(contentColor.copy(alpha = if (tab === activeTab) 0.12f else 0f))
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicText(title, Modifier, style = textStyle, color = textColor, maxLines = 1)
                        BasicText("×", Modifier.padding(start = 6.dp).clickable { onClose(tab) }, style = textStyle, color = textColor)
                    }
                }
            }
        }
        BasicText("+", Modifier.padding(4.dp).clickable(onClick = onAddTab), style = textStyle, color = textColor)
    }
}

private fun Rect.atLeft(left: Float) = copy(left = left, right = left + width)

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
