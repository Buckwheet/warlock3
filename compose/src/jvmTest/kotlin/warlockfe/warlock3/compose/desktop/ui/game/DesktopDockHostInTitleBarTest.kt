package warlockfe.warlock3.compose.desktop.ui.game

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

class DesktopDockHostInTitleBarTest {
    // The detached title bar already draws dock, maximize and close buttons of its own, so the
    // actions there must arrive as inTitleBar = true; the menu would otherwise repeat them. The
    // composable cannot be rendered in this JVM test, so guard the wiring instead.
    @Test
    fun `the detached title bar passes inTitleBar = true`() {
        val source =
            File("src/jvmMain/kotlin/warlockfe/warlock3/compose/desktop/ui/game/DesktopDockHost.kt").readText()
        assertTrue(
            source.contains("DesktopDockWindowActions(state, viewModel, it, mirrors = mirrors, inTitleBar = true)"),
            "the detached title bar must pass inTitleBar = true",
        )
    }
}
