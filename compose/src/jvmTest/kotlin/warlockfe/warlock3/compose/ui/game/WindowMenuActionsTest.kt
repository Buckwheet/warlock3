package warlockfe.warlock3.compose.ui.game

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.NativeClipboard
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import warlockfe.warlock3.compose.AppContainer
import warlockfe.warlock3.compose.GameConnection
import warlockfe.warlock3.compose.deleteTestDir
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.testAppContainer
import warlockfe.warlock3.compose.ui.window.WindowSelection
import warlockfe.warlock3.compose.util.LocalWindowMenuActions
import warlockfe.warlock3.compose.util.WindowMenuActions
import warlockfe.warlock3.compose.util.plainText
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The story window's Copy and Select all come from the game's view model, the same functions the
 * hot keys reach through MacroCommands - not from a reimplementation of them.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WindowMenuActionsTest {
    private lateinit var dir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("window-menu-actions-test")
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        deleteTestDir(dir)
    }

    private suspend fun appContainer(ioDispatcher: CoroutineDispatcher): AppContainer = testAppContainer(dir, ioDispatcher)

    private fun runContainerTest(block: suspend TestScope.(AppContainer) -> Unit) =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val app = appContainer(StandardTestDispatcher(testScheduler))
            try {
                block(app)
            } finally {
                app.externalScope.cancel()
                val job = app.externalScope.coroutineContext[Job]
                val deadline = System.nanoTime() + 5_000_000_000L
                while (job?.isCompleted == false && System.nanoTime() < deadline) {
                    advanceUntilIdle()
                    if (!job.isCompleted) Thread.sleep(5)
                }
                app.close()
                advanceUntilIdle()
            }
        }

    private suspend fun TestScope.startViewModel(container: AppContainer): GameViewModel {
        val windowRegistry = container.windowRegistryFactory.create()
        val client = FakeWarlockClient(windowRegistry)
        val gameState = GameState()
        container.gameViewModelFactory.start(
            connection = GameConnection(client, windowRegistry, key = "key", reconnect = null),
            gameState = gameState,
        )
        advanceUntilIdle()
        return assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
    }

    private suspend fun TestScope.withViewModel(
        container: AppContainer,
        block: suspend (GameViewModel) -> Unit,
    ) {
        val vm = startViewModel(container)
        try {
            block(vm)
        } finally {
            vm.close()
        }
    }

    @Test
    fun copyWindowSelectionUsesTheClickedWindowEvenWhenTheEntryIsFocused() =
        runContainerTest { container ->
            val vm = startViewModel(container)
            val clipboard = FakeClipboard()
            vm.windowSelectionController.register("main", FakeSelection("other window"))
            vm.windowSelectionController.register("story", FakeSelection("first", "second"))
            vm.entryTextState.setTextAndPlaceCursorAtEnd("entry text")
            vm.entryTextState.edit { selection = TextRange(0, "entry text".length) }
            vm.setEntryFocused(true)

            windowMenuActions(vm, this).copy("story", clipboard)
            advanceUntilIdle()

            // The entry has a live selection, so a Copy that still prioritizes the focused entry
            // would write "entry text" here instead of the clicked window's lines.
            assertEquals("first\nsecond", clipboard.entry?.plainText())
            assertEquals(1, clipboard.writes)
            vm.close()
        }

    @Test
    fun copySelectionSurvivesAThrowingClipboardWrite() =
        runContainerTest { container ->
            withViewModel(container) { vm ->
                val clipboard = ThrowingClipboard()
                vm.windowSelectionController.register("main", FakeSelection("copy me"))
                vm.windowSelectionController.clipboard = clipboard

                vm.copySelection()

                assertEquals(1, clipboard.writes)
            }
        }

    @Test
    fun copyWindowSelectionSurvivesAThrowingClipboardWrite() =
        runContainerTest { container ->
            withViewModel(container) { vm ->
                val clipboard = ThrowingClipboard()
                vm.windowSelectionController.register("story", FakeSelection("copy me"))

                vm.copyWindowSelection("story", clipboard)

                assertEquals(1, clipboard.writes)
            }
        }

    @Test
    fun copySelectionSurvivesAThrowingSelectionRead() =
        runContainerTest { container ->
            withViewModel(container) { vm ->
                val clipboard = FakeClipboard()
                vm.windowSelectionController.register("main", ThrowingSelection)
                vm.windowSelectionController.clipboard = clipboard

                vm.copySelection()

                assertEquals(0, clipboard.writes)
            }
        }

    @Test
    fun copyWindowSelectionSurvivesAThrowingSelectionRead() =
        runContainerTest { container ->
            withViewModel(container) { vm ->
                val clipboard = FakeClipboard()
                vm.windowSelectionController.register("story", ThrowingSelection)

                vm.copyWindowSelection("story", clipboard)

                assertEquals(0, clipboard.writes)
            }
        }

    @Test
    fun selectAllInWindowSelectsTheClickedWindowEvenWhenTheEntryIsFocused() =
        runContainerTest { container ->
            val vm = startViewModel(container)
            val target = FakeSelection()
            val other = FakeSelection()
            vm.windowSelectionController.register("main", other)
            vm.windowSelectionController.register("story", target)
            vm.setEntryFocused(true)

            windowMenuActions(vm, this).selectAll("story")

            assertEquals(1, target.selectAllCalls)
            assertEquals(0, other.selectAllCalls)
            vm.close()
        }

    @Test
    fun gameWindowStylesProvidesTheMenuActions() =
        runContainerTest { container ->
            val vm = startViewModel(container)
            var captured: WindowMenuActions? = null

            val thread = Executors.newSingleThreadExecutor()
            val dispatcher = thread.asCoroutineDispatcher()
            val scene = ImageComposeScene(width = 200, height = 100, density = Density(1f), coroutineContext = dispatcher)
            try {
                scene.setContent {
                    GameWindowStyles(vm) {
                        captured = LocalWindowMenuActions.current
                    }
                }
                scene.render()
                assertNotNull(captured)
            } finally {
                scene.close()
                thread.shutdown()
            }
            vm.close()
        }

    @Test
    fun gameWindowStylesWithoutTheProviderHasNoMenuActions() {
        val thread = Executors.newSingleThreadExecutor()
        val dispatcher = thread.asCoroutineDispatcher()
        val scene = ImageComposeScene(width = 200, height = 100, density = Density(1f), coroutineContext = dispatcher)
        try {
            var captured: WindowMenuActions? = null
            scene.setContent {
                captured = LocalWindowMenuActions.current
            }
            scene.render()
            assertNull(captured)
        } finally {
            scene.close()
            thread.shutdown()
        }
    }

    private class FakeSelection(
        vararg texts: String,
    ) : WindowSelection {
        override val selectedTexts: List<AnnotatedString> = texts.map { AnnotatedString(it) }
        var selectAllCalls = 0

        override fun selectAll() = run { selectAllCalls += 1 }
    }

    private object ThrowingSelection : WindowSelection {
        override val selectedTexts: List<AnnotatedString>
            get() = throw IllegalStateException("selection unavailable")

        override fun selectAll() = Unit
    }

    private class ThrowingClipboard : Clipboard {
        var writes = 0

        override suspend fun getClipEntry(): ClipEntry? = null

        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            writes++
            throw IOException("clipboard unavailable")
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override val nativeClipboard: NativeClipboard
            get() = Any() as NativeClipboard
    }

    private class FakeClipboard : Clipboard {
        var entry: ClipEntry? = null
        var writes = 0

        override suspend fun getClipEntry(): ClipEntry? = entry

        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            writes++
            entry = clipEntry
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override val nativeClipboard: NativeClipboard
            get() = Any() as NativeClipboard
    }
}
