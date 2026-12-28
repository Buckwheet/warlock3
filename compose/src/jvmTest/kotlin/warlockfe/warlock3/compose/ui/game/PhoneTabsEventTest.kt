package warlockfe.warlock3.compose.ui.game

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import warlockfe.warlock3.compose.GameConnection
import warlockfe.warlock3.compose.deleteTestDir
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.testAppContainer
import warlockfe.warlock3.core.client.ClientOpenWindowEvent
import warlockfe.warlock3.core.window.WindowInfo
import warlockfe.warlock3.core.window.WindowLocation
import warlockfe.warlock3.core.window.WindowType
import warlockfe.warlock3.wrayth.util.TIMERS_WINDOW
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The game screen's open-window events reach the phone's tab strip: a Timers window that was only
 * described stays off an explicit strip until the game opens it, and then joins.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneTabsEventTest {
    private lateinit var dir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("phone-tabs-event-test")
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        deleteTestDir(dir)
    }

    private fun window(
        name: String,
        title: String,
        location: WindowLocation = WindowLocation.CENTER,
    ) = WindowInfo(
        name = name,
        title = title,
        subtitle = null,
        windowType = WindowType.PANEL,
        showTimestamps = false,
        backgroundImage = null,
        location = location,
    )

    private fun awaitWithin(
        description: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + 15_000
        while (!condition() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertTrue(condition(), description)
    }

    @Test
    fun `the game opening Timers adds its tab to an explicit phone strip`() =
        runBlocking {
            val container = testAppContainer(dir, Dispatchers.IO)
            val windowRegistry = container.windowRegistryFactory.create()
            val client = FakeWarlockClient(windowRegistry)
            container.characterSettingsRepository.save(
                CHARACTER,
                PHONE_TAB_ORDER_KEY,
                encodePhoneTabOrder(listOf(MAIN_WINDOW_NAME, "debug")),
            )
            val gameState = GameState()
            container.gameViewModelFactory.start(
                connection = GameConnection(client, windowRegistry, key = "key", reconnect = null),
                gameState = gameState,
            )
            try {
                val viewModel = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
                client.characterId.value = CHARACTER
                client.windowInfo.value =
                    listOf(
                        window(MAIN_WINDOW_NAME, "Story"),
                        window("debug", "Debug"),
                        window(TIMERS_WINDOW, "Timers", WindowLocation.RIGHT),
                    )
                awaitWithin("the saved explicit strip never loaded") {
                    viewModel.phoneTabs.tabs.value == listOf(MAIN_WINDOW_NAME, "debug")
                }
                assertFalse(TIMERS_WINDOW in viewModel.phoneTabs.tabs.value, "the description alone must not add the tab")

                client.eventFlow.emit(ClientOpenWindowEvent(TIMERS_WINDOW))

                awaitWithin("the open event never reached the phone tab strip") {
                    TIMERS_WINDOW in viewModel.phoneTabs.tabs.value
                }
                viewModel.close()
            } finally {
                container.externalScope.coroutineContext[Job]?.cancel()
            }
        }

    private companion object {
        const val CHARACTER = "dr:grhim"
    }
}
