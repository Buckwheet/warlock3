package warlockfe.warlock3.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * State and window-control actions for [GroupHudWindow], kept outside composition so they can be
 * unit-tested on the JVM without composing a `DecoratedWindow`.
 */
class GroupHudWindowControls(
    initialAlwaysOnTop: Boolean = false,
    private val onMinimizeAction: () -> Unit,
    private val onCloseAction: () -> Unit,
) {
    var alwaysOnTop: Boolean by mutableStateOf(initialAlwaysOnTop)

    fun toggleAlwaysOnTop() {
        alwaysOnTop = !alwaysOnTop
    }

    fun minimize() {
        onMinimizeAction()
    }

    fun close() {
        onCloseAction()
    }
}
