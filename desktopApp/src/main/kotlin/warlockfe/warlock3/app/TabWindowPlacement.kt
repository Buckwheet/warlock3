package warlockfe.warlock3.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.model.WindowBounds
import warlockfe.warlock3.core.client.GameCharacter
import warlockfe.warlock3.core.prefs.repositories.MainWindowBounds
import kotlin.time.Duration.Companion.seconds

/**
 * The window's geometry as the bounds store keeps it, sampled from what it actually shows. Null until the platform places the window: a
 * fabricated (0, 0) must not reach a saved record.
 */
internal fun WindowState.currentBounds(): MainWindowBounds? {
    val size = this.size
    val position = this.position as? WindowPosition.Absolute ?: return null
    return MainWindowBounds(
        position.x.value.toInt(),
        position.y.value.toInt(),
        size.width.value.toInt(),
        size.height.value.toInt(),
    )
}

/**
 * What the outgoing tab was showing, captured when another tab takes the window. Unlike [currentBounds], the size is sampled even before
 * the platform places the window: a tab whose lone launch axis is still pending must return to its own size, not the one the next tab
 * shows. Position axes stay null in that case rather than becoming a fabricated zero.
 */
internal fun WindowState.shownBounds(): WindowBounds {
    val size = this.size
    val position = this.position as? WindowPosition.Absolute
    return WindowBounds(
        width = size.width.value.toInt(),
        height = size.height.value.toInt(),
        positionX = position?.x?.value?.toInt(),
        positionY = position?.y?.value?.toInt(),
    )
}

/** The tab's character, collected per tab so a switch cannot restore the window for the outgoing id. */
@Composable
internal fun rememberCharacterId(
    tab: GameState,
    character: Flow<GameCharacter?>,
): String? {
    var characterId by remember(tab) { mutableStateOf<String?>(null) }
    LaunchedEffect(tab, character) {
        characterId = null
        character.collect { characterId = it?.id }
    }
    return characterId
}

internal fun restoredWindowSize(
    launch: WindowBounds?,
    saved: MainWindowBounds?,
    current: DpSize,
    pinned: WindowBounds? = null,
    live: WindowBounds? = null,
): DpSize {
    // Per axis: launch override, then a live axis already on screen, then the character's record, then the outgoing tab's.
    val width =
        launch?.width?.dp
            ?: pinned?.width?.let { live?.width?.dp ?: current.width }
            ?: saved?.width?.takeIf { it >= 240 }?.dp
            ?: live?.width?.takeIf { it >= 240 }?.dp
            ?: current.width
    val height =
        launch?.height?.dp
            ?: pinned?.height?.let { live?.height?.dp ?: current.height }
            ?: saved?.height?.takeIf { it >= 240 }?.dp
            ?: live?.height?.takeIf { it >= 240 }?.dp
            ?: current.height
    return DpSize(width = width, height = height)
}

internal fun restoredWindowPosition(
    launch: WindowBounds?,
    saved: MainWindowBounds?,
    pinned: WindowBounds? = null,
    current: WindowPosition? = null,
    live: WindowBounds? = null,
): WindowPosition? {
    val onScreen = current as? WindowPosition.Absolute
    // As with the size: launched axis, then the character's record, then the outgoing tab's value.
    val x =
        launch?.positionX
            ?: pinned?.positionX?.let { live?.positionX ?: onScreen?.x?.value?.toInt() ?: it }
            ?: saved?.x
            ?: live?.positionX
            ?: return null
    val y =
        launch?.positionY
            ?: pinned?.positionY?.let { live?.positionY ?: onScreen?.y?.value?.toInt() ?: it }
            ?: saved?.y
            ?: live?.positionY
            ?: return null
    return WindowPosition(x.dp, y.dp)
}

/**
 * Places [tab] in [windowState] from its saved record, its unapplied launch overrides, then the platform's own axis for a lone CLI
 * position. Overrides are consumed only by the write that applies them, so an identification restarting this keeps the live size and the
 * requested axis.
 */
internal suspend fun placeTabWindow(
    bounds: TabWindowBounds,
    windowState: WindowState,
    tab: GameState,
    characterId: String?,
    load: suspend (String) -> MainWindowBounds?,
    isActive: () -> Boolean,
    platform: suspend () -> WindowPosition?,
) {
    val restored = bounds.restore(tab, characterId, { windowState.shownBounds() }, load)
    val launch = restored.launchBounds
    val pinned = restored.pinnedBounds
    // A lone CLI axis waits for the platform's other one; that wait can outlive this effect.
    val pendingAxis = launch?.takeIf { (it.positionX == null) != (it.positionY == null) }
    val applied =
        bounds.commit(tab, restored, isActive, characterId, pendingAxis) {
            windowState.size =
                restoredWindowSize(launch, restored.bounds, windowState.size, pinned, restored.liveBounds)
            restoredWindowPosition(launch, restored.bounds, pinned, windowState.position, restored.liveBounds)?.let {
                windowState.position = it
            }
            // Publish only once the position is complete; a waiting axis would persist a fabricated zero.
            if (pendingAxis == null) bounds.resume(tab, characterId, restored)
        }
    if (!applied) return // a later switch already claimed the window
    val completed = platformAxisPosition(pendingAxis, { windowState.position }, platform) ?: return
    bounds.commit(tab, restored, isActive, characterId) {
        windowState.position = completed
        // This commit supplies the missing axis, so it also clears the pending one.
        bounds.resume(tab, characterId, restored)
    }
}

/** A launch position whose omitted axis comes from [native], the platform's own placement; never
 *  Dp.Unspecified, which the Tao runtime passes to setOuterPosition as NaN. */
internal fun WindowBounds.withPlatformAxis(native: WindowPosition): WindowPosition? {
    val base = native as? WindowPosition.Absolute ?: return null
    return WindowPosition(positionX?.dp ?: base.x, positionY?.dp ?: base.y)
}

/**
 * The launch position with its omitted axis filled from the platform's placement. A lone CLI axis waits up to two seconds for the window to
 * be placed; null means there is no axis to complete. The wait can outrun the caller's ownership of the window, so the caller commits the
 * result through [TabWindowBounds.commit].
 */
internal suspend fun platformAxisPosition(
    launch: WindowBounds?,
    current: () -> WindowPosition?,
    platform: suspend () -> WindowPosition?,
): WindowPosition? {
    if ((launch?.positionX == null) == (launch?.positionY == null)) return null
    var native: WindowPosition? = null
    withTimeoutOrNull(2.seconds) {
        while (native == null) {
            native = current() as? WindowPosition.Absolute ?: platform()
            if (native == null) delay(50)
        }
    }
    return launch?.withPlatformAxis(native ?: return null)
}
