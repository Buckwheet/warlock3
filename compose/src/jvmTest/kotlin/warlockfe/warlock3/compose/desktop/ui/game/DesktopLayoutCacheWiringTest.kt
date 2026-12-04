package warlockfe.warlock3.compose.desktop.ui.game

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopLayoutCacheWiringTest {
    // The view cannot be rendered in this JVM test, so guard the wiring instead.
    @Test
    fun `theGameViewPassesTheCachedLayoutInAndWritesTheFullLayoutBack`() {
        val source =
            File("src/jvmMain/kotlin/warlockfe/warlock3/compose/desktop/ui/game/DesktopGameView.kt").readText()
        assertTrue(
            source.contains("cachedLayout = dockHost?.cachedLayoutFor(viewModel)"),
            "the game view must pass the cached layout in",
        )
        assertTrue(
            source.contains("onCacheLayout = { dockHost?.cacheLayout(viewModel, it) }"),
            "the game view must write the full layout back out",
        )
    }

    @Test
    fun `theDiskWriteStillDropsTheMirrors`() {
        val source =
            File("src/commonMain/kotlin/warlockfe/warlock3/compose/ui/game/GameDocking.kt").readText()
        assertTrue(
            source.contains("recordLayout { DockingPersistence.encode(state.captureLayout().withoutMirrors()) }"),
            "the disk write must still drop the mirrors",
        )
        assertFalse(
            source.contains("recordLayout { DockingPersistence.encode(state.layoutToCache())"),
            "the disk write must not use layoutToCache",
        )
        assertFalse(
            source.contains("recordLayout { DockingPersistence.encode(state.captureLayout())"),
            "the disk write must not keep the mirrors",
        )
    }
}
