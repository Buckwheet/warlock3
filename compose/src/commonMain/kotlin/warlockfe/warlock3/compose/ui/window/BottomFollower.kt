package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import warlockfe.warlock3.core.macro.ScrollEvent

/**
 * Whether a window keeps its newest line in view as text arrives.
 *
 * A scroll back stops following and reaching the bottom again resumes it, which [FollowTheBottom]
 * reads off the list's own state. `{BufferBottom}` and `{BufferTop}` say so outright instead (see
 * [scroll]), because a jump cannot be read that way. It is not a scroll in Compose's terms, so it
 * leaves `lastScrolledBackward` as the last real scroll set it. And in a busy window more text
 * can land between the jump and the next frame, so no frame ever lays the window out at the bottom.
 */
@Stable
internal class BottomFollower {
    var isFollowing by mutableStateOf(true)
}

@Composable
internal fun rememberBottomFollower(): BottomFollower = remember { BottomFollower() }

/**
 * Applies a scroll macro to this window, with what it means for following: `{BufferBottom}` resumes
 * it and `{BufferTop}` stops it, unless the text all fits and the top is the bottom too. The other
 * scrolls move the list, and [FollowTheBottom] sees them.
 */
internal suspend fun BottomFollower.scroll(
    state: LazyListState,
    event: ScrollEvent,
    windowName: String? = null,
    itemCount: () -> Int = { state.layoutInfo.totalItemsCount },
) {
    if (event == ScrollEvent.BUFFER_BOTTOM) isFollowing = true
    state.applyScrollEvent(event, windowName, itemCount)
    if (event == ScrollEvent.BUFFER_TOP && state.canScrollForward) isFollowing = false
}

/**
 * Keeps [scrollState] on the newest line while [follower] is following, and decides from the list's
 * scrolling when it should. [lines] is read in a snapshot-flow collector, never during composition,
 * so appending a line neither recomposes the caller nor restarts the follow effect. [lineKey]
 * identifies the newest line; [paused] holds the view where it is (find keeps its match in view)
 * without changing whether the window is following.
 */
@Composable
internal fun <T> FollowTheBottom(
    follower: BottomFollower,
    scrollState: LazyListState,
    lines: () -> List<T>,
    paused: () -> Boolean,
    lineKey: (T) -> Any? = { it },
) {
    val currentLines = rememberUpdatedState(lines)
    val currentPaused = rememberUpdatedState(paused)
    val currentLineKey = rememberUpdatedState(lineKey)
    LaunchedEffect(follower, scrollState) {
        var followJob: Job? = null
        snapshotFlow { currentLines.value().lastOrNull()?.let { currentLineKey.value(it) } }
            .collect { lastKey ->
                // A newer line supersedes any follow still pending, even when this line is
                // suppressed (drag/find) or the buffer is empty: otherwise the older scroll could
                // later resume and move the viewport away from what the user selected.
                followJob?.cancel()
                followJob = null
                val list = currentLines.value()
                val last = list.lastOrNull()
                if (lastKey != null && last != null && currentLineKey.value(last) == lastKey && follower.isFollowing &&
                    !currentPaused.value()
                ) {
                    // A child job so a user scroll (higher mutation priority) cancelling this
                    // scroll cannot cancel the collector and stop following future lines.
                    // Wait for the next frame before calling scrollToItem so we don't trigger
                    // LayoutNode.forceRemeasure() re-entrantly inside FlushCoroutineDispatcher.flush(),
                    // which can crash with "Place was called on a node which was placed already".
                    followJob =
                        launch {
                            withFrameNanos { }
                            val targetIndex = currentLines.value().lastIndex
                            if (targetIndex >= 0 && follower.isFollowing && !currentPaused.value()) {
                                scrollState.scrollToItem(targetIndex)
                            }
                        }
                }
            }
    }
    LaunchedEffect(follower, scrollState) {
        snapshotFlow { scrollState.lastScrolledBackward to scrollState.canScrollForward }
            .collect { (scrolledBackward, canScrollForward) ->
                if (scrolledBackward && canScrollForward) {
                    follower.isFollowing = false
                } else if (!canScrollForward) {
                    follower.isFollowing = true
                    // At the bottom, a scroll back is history. A jump here (a scrollbar drag, say)
                    // did not clear it, and left set it would stop following as soon as the next
                    // line arrives.
                    if (scrolledBackward) {
                        withFrameNanos { }
                        scrollState.scrollBy(0f)
                    }
                }
            }
    }
}
