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
    paused: Boolean,
    lineKey: (T) -> Any? = { it },
) {
    FollowLatest(
        follower = follower,
        scrollState = scrollState,
        target = {
            val current = lines()
            current.lastOrNull()?.let { FollowTarget(key = lineKey(it), index = current.lastIndex) }
        },
        paused = paused,
    )
}

/** The line a follow is aiming at; its key changes when a line arrives. */
private data class FollowTarget(
    val key: Any?,
    val index: Int,
)

/**
 * Compatibility overload for a caller that already knows the newest line. Production observes the
 * line list through the overload above; both share the snapshot-flow follow effect.
 */
@Composable
internal fun FollowTheBottom(
    follower: BottomFollower,
    scrollState: LazyListState,
    lastKey: Any?,
    lastIndex: Int,
    paused: Boolean,
) {
    val latest = rememberUpdatedState(lastKey?.let { FollowTarget(key = it, index = lastIndex) })
    FollowLatest(
        follower = follower,
        scrollState = scrollState,
        target = { latest.value },
        paused = paused,
    )
}

@Composable
private fun FollowLatest(
    follower: BottomFollower,
    scrollState: LazyListState,
    target: () -> FollowTarget?,
    paused: Boolean,
) {
    val currentTarget = rememberUpdatedState(target)
    val currentPaused = rememberUpdatedState(paused)
    LaunchedEffect(follower, scrollState) {
        var followJob: Job? = null
        snapshotFlow { currentTarget.value()?.key }
            .collect { lastKey ->
                // A newer line supersedes any follow still pending, even when this line is
                // suppressed (drag/find) or the buffer is empty: otherwise the older scroll could
                // later resume and move the viewport away from what the user selected.
                followJob?.cancel()
                followJob = null
                val latest = currentTarget.value()
                if (lastKey != null && latest?.key == lastKey && latest.index >= 0 && follower.isFollowing && !currentPaused.value) {
                    // A child job so a user scroll (higher mutation priority) cancelling this
                    // scroll cannot cancel the collector and stop following future lines.
                    followJob = launch { scrollState.scrollToItem(latest.index) }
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
                    if (scrolledBackward) scrollState.scrollBy(0f)
                }
            }
    }
}
