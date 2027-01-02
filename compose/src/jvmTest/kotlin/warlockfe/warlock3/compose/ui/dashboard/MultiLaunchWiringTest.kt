package warlockfe.warlock3.compose.ui.dashboard

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.intui.standalone.theme.IntUiTheme
import org.jetbrains.jewel.intui.standalone.theme.default
import org.jetbrains.jewel.intui.standalone.theme.lightThemeDefinition
import org.jetbrains.jewel.ui.ComponentStyling
import warlockfe.warlock3.compose.AppContainer
import warlockfe.warlock3.compose.deleteTestDir
import warlockfe.warlock3.compose.desktop.ui.dashboard.DesktopDashboardView
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.testAppContainer
import warlockfe.warlock3.compose.ui.dashboard.MultiLaunchTabs
import warlockfe.warlock3.core.mudmobile.MudMobileCharacter
import warlockfe.warlock3.core.prefs.models.AccountEntity
import warlockfe.warlock3.core.sge.AutoConnectResult
import warlockfe.warlock3.core.sge.SgeClient
import warlockfe.warlock3.core.sge.SgeClientFactory
import warlockfe.warlock3.core.sge.SgeEvent
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.core.sge.StoredConnection
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The slice-7 wiring proof: driving the real dashboard composes the list, the checkboxes and the
 * launch button, and the ticked rows reach the dial in list order. The VM is built exactly as in
 * [MultiLaunchViewModelTest], with a fake `SgeClientFactory` that always fails and a fake tab group.
 */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class MultiLaunchWiringTest {
    private lateinit var dir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("multi-launch-wiring-test")
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        deleteTestDir(dir)
    }

    private fun fakeSgeClientFactory(result: AutoConnectResult) =
        object : SgeClientFactory {
            override fun create() =
                object : SgeClient {
                    override val eventFlow = MutableSharedFlow<SgeEvent>()

                    override suspend fun connect(settings: SgeSettings) = false

                    override suspend fun login(
                        username: String,
                        password: String,
                    ) {}

                    override suspend fun requestGameList() {}

                    override suspend fun requestCharacterList() {}

                    override suspend fun selectGame(gameCode: String) {}

                    override suspend fun selectCharacter(characterCode: String) {}

                    override suspend fun autoConnect(
                        settings: SgeSettings,
                        connection: StoredConnection,
                    ) = result

                    override fun close() {}
                }
        }

    private class FakeTabs : MultiLaunchTabs {
        val opened = mutableListOf<GameState>()
        val selected = mutableListOf<GameState>()

        override fun alreadyConnected(): Set<String> = emptySet()

        override fun openTab(): GameState = GameState(startupConnection = null).also { opened += it }

        override fun select(tab: GameState) {
            selected += tab
        }
    }

    private suspend fun seedConnections(appContainer: AppContainer) {
        appContainer.accountRepository.save(AccountEntity(username = "acct-a", password = "pw-a"))
        appContainer.accountRepository.save(AccountEntity(username = "acct-b", password = "pw-b"))
        appContainer.accountRepository.save(AccountEntity(username = "acct-c", password = "pw-c"))
        appContainer.connectionRepository.save("acct-a", "char-a", "C", "A")
        appContainer.connectionRepository.save("acct-b", "char-b", "C", "B")
        appContainer.connectionRepository.save("acct-c", "char-c", "C", "C")
        appContainer.connectionRepository.saveTelnetConnection(
            existingId = null,
            name = "T",
            host = "mud.example.com",
            port = 4000,
            tls = false,
            character = "char-t",
            windowTitle = null,
        )
        appContainer.connectionRepository.syncMudMobileConnections(
            listOf(
                MudMobileCharacter(
                    id = "mud:char-m",
                    account = "acct-m",
                    game = "M",
                    characterCode = "M",
                    characterName = "M",
                ),
            ),
        )
    }

    private suspend fun buildVm(
        gameState: GameState,
        fakeTabs: FakeTabs,
    ): Pair<AppContainer, DashboardViewModel> {
        val appContainer = testAppContainer(dir, Dispatchers.Default)
        val sgeSettings = SgeSettings(host = "127.0.0.1", port = 1, certificate = ByteArray(0), secure = false)
        val container = appContainer
        val viewModel =
            DashboardViewModel(
                gameState = gameState,
                sgeSettings = sgeSettings,
                connectionRepository = container.connectionRepository,
                connectionSettingsRepository = container.connectionSettingsRepository,
                sgeClientFactory = fakeSgeClientFactory(AutoConnectResult.Failure("no such account")),
                connectToGame = container.connectToGameUseCase,
                gameStarter = container.gameViewModelFactory.starter(gameState),
                tabStarter = { tab -> container.gameViewModelFactory.starter(tab) },
                clientSettingRepository = container.clientSettings,
                accountRepository = container.accountRepository,
                mudMobileApi = container.mudMobileApi,
                mudMobileConnect = container.mudMobileConnectUseCase,
                mudMobileDiscover = container.mudMobileDiscoverUseCase,
                warlockSettingsSync = container.warlockSettingsSync,
                connectToTelnet = container.connectToTelnetUseCase,
                lichVmConnectUseCase = container.lichVmConnectUseCase,
            )
        gameState.multiLaunchTabs = fakeTabs
        return appContainer to viewModel
    }

    private fun waitForConnectError(viewModel: DashboardViewModel) {
        val deadline = System.currentTimeMillis() + 15_000
        while (viewModel.connectError == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertNotNull(viewModel.connectError)
    }

    @Test
    fun `ticking two play net rows and pressing Launch selected dials both in list order`() =
        runComposeUiTest {
            val gameState = GameState()
            val fakeTabs = FakeTabs()
            val (appContainer, viewModel) = buildVm(gameState, fakeTabs)
            seedConnections(appContainer)

            setContent {
                IntUiTheme(
                    theme = JewelTheme.lightThemeDefinition(),
                    styling = ComponentStyling.default(),
                ) {
                    DesktopDashboardView(viewModel, connectToSGE = {})
                }
            }
            waitForIdle()

            // Both tickable rows are found; tick A and C.
            onNodeWithContentDescription("Select A for multi launch").performClick()
            onNodeWithContentDescription("Select C for multi launch").performClick()
            waitForIdle()

            onNodeWithContentDescription("Launch selected connections").performClick()

            waitForConnectError(viewModel)
            val summary = viewModel.connectError!!
            assertTrue(summary.contains("Failed: A (no such account), C (no such account)"), summary)
            assertFalse(summary.contains("B"), summary)
        }

    @Test
    fun `a telnet row and a MUD Mobile row show no multi-launch checkbox`() =
        runComposeUiTest {
            val gameState = GameState()
            val fakeTabs = FakeTabs()
            val (appContainer, viewModel) = buildVm(gameState, fakeTabs)
            seedConnections(appContainer)

            setContent {
                IntUiTheme(
                    theme = JewelTheme.lightThemeDefinition(),
                    styling = ComponentStyling.default(),
                ) {
                    DesktopDashboardView(viewModel, connectToSGE = {})
                }
            }
            waitForIdle()

            assertEquals(0, onAllNodesWithContentDescription("Select T for multi launch").fetchSemanticsNodes().size)
            assertEquals(0, onAllNodesWithContentDescription("Select M for multi launch").fetchSemanticsNodes().size)
            onNodeWithContentDescription("Select A for multi launch").assertIsDisplayed()
        }

    @Test
    fun `an unticked row is not dialed`() =
        runComposeUiTest {
            val gameState = GameState()
            val fakeTabs = FakeTabs()
            val (appContainer, viewModel) = buildVm(gameState, fakeTabs)
            seedConnections(appContainer)

            setContent {
                IntUiTheme(
                    theme = JewelTheme.lightThemeDefinition(),
                    styling = ComponentStyling.default(),
                ) {
                    DesktopDashboardView(viewModel, connectToSGE = {})
                }
            }
            waitForIdle()

            onNodeWithContentDescription("Select A for multi launch").performClick()
            onNodeWithContentDescription("Select C for multi launch").performClick()
            waitForIdle()
            onNodeWithContentDescription("Launch selected connections").performClick()

            waitForConnectError(viewModel)
            val summary = viewModel.connectError!!
            assertTrue(summary.contains("Failed: A (no such account), C (no such account)"), summary)
            assertFalse(summary.contains("B"), summary)
        }

    @Test
    fun `the Launch selected button is absent or disabled with no ticks`() =
        runComposeUiTest {
            val gameState = GameState()
            val fakeTabs = FakeTabs()
            val (appContainer, viewModel) = buildVm(gameState, fakeTabs)
            seedConnections(appContainer)

            setContent {
                IntUiTheme(
                    theme = JewelTheme.lightThemeDefinition(),
                    styling = ComponentStyling.default(),
                ) {
                    DesktopDashboardView(viewModel, connectToSGE = {})
                }
            }
            waitForIdle()

            val button = onNodeWithContentDescription("Launch selected connections")
            button.assertIsNotEnabled()

            button.performClick()
            waitForIdle()
            assertNull(viewModel.connectError)
        }
}
