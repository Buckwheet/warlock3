package warlockfe.warlock3.compose.desktop.ui.game

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.FocusRequester

/** Focuses command entry on first show and again when its tab is selected, which a hidden tab cannot take. */
@Composable
fun RequestEntryFocusOnSelection(
    requester: FocusRequester,
    tabVisible: Boolean,
) {
    LaunchedEffect(tabVisible) { if (tabVisible) requester.requestFocus() }
}
