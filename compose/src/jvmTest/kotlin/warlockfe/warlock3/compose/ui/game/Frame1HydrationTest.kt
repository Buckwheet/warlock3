package warlockfe.warlock3.compose.ui.game

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import warlockfe.warlock3.compose.GameConnection
import warlockfe.warlock3.compose.deleteTestDir
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.testAppContainer
import warlockfe.warlock3.compose.ui.window.WindowUiState
import warlockfe.warlock3.compose.util.SAFE_DEFAULT_STYLE
import warlockfe.warlock3.core.window.WindowInfo
import warlockfe.warlock3.core.window.WindowLocation
import warlockfe.warlock3.core.window.WindowType
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A tab remounting must render its windows on the first frame: the composition reads the window
 * map, the preset styles and the open-window list before any effect or cold-flow collector has run.
 */
@OptIn(ExperimentalTestApi::class)
class Frame1HydrationTest {
    private lateinit var dir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("frame1-hydration-test")
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        deleteTestDir(dir)
    }

    private fun openWindow(
        name: String,
        title: String = name,
    ): OpenGameWindow =
        OpenGameWindow(
            WindowUiState(
                name = name,
                windowInfo =
                    mutableStateOf(
                        WindowInfo(
                            name = name,
                            title = title,
                            subtitle = null,
                            windowType = WindowType.STREAM,
                            showTimestamps = false,
                            backgroundImage = null,
                            location = WindowLocation.CENTER,
                        ),
                    ),
                style = SAFE_DEFAULT_STYLE,
                data = null,
            ),
        )

    @Test
    fun `the first composition already sees the live window`() =
        runComposeUiTest {
            val window = openWindow(MAIN_WINDOW_NAME)
            val open = mutableStateOf(mapOf(MAIN_WINDOW_NAME to window))
            var firstFrame: OpenGameWindow? = null
            var latest: OpenGameWindow? = null
            var composed = false
            setContent {
                val windowsByName = rememberWindowsByName(open.value)
                if (!composed) {
                    composed = true
                    // What a dockable's title/content lambda reads during the first composition,
                    // before the side effect has had a chance to fill the map.
                    firstFrame = windowsByName[MAIN_WINDOW_NAME]
                }
                latest = windowsByName[MAIN_WINDOW_NAME]
            }
            waitForIdle()

            assertSame(window, firstFrame, "Frame 1 renders before effects run, so the map must already hold the window")
            assertSame(window, latest)

            // The side effect still carries later frames: the map follows the open set.
            val replacement = openWindow(MAIN_WINDOW_NAME, title = "replaced")
            open.value = mapOf(MAIN_WINDOW_NAME to replacement)
            waitForIdle()
            assertSame(replacement, latest)
        }

    @Test
    fun `open windows and the restore flag are readable without collecting`() =
        runComposeUiTest {
            val container = testAppContainer(dir, Dispatchers.IO)
            val windowRegistry = container.windowRegistryFactory.create()
            val client = FakeWarlockClient(windowRegistry)
            val gameState = GameState()
            container.gameViewModelFactory.start(
                connection = GameConnection(client, windowRegistry, key = "key", reconnect = null),
                gameState = gameState,
            )
            val viewModel = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
            try {
                // A StateFlow, so the dock reads the live list without waiting for a collector.
                assertIs<StateFlow<List<String>>>(viewModel.openWindows)
                assertEquals(emptyList(), viewModel.openWindows.value)
                assertFalse(viewModel.isWindowsRestored, "nothing has been restored before the character is known")

                client.characterId.value = CHARACTER
                val deadline = System.currentTimeMillis() + 15_000
                while (!viewModel.isWindowsRestored && System.currentTimeMillis() < deadline) {
                    Thread.sleep(10)
                }
                assertTrue(viewModel.isWindowsRestored, "restoration completed but the accessor still reads false")
            } finally {
                runBlocking { viewModel.close() }
                container.externalScope.coroutineContext[Job]?.cancel()
            }
        }

    private companion object {
        const val CHARACTER = "dr:grhim"
    }
}
