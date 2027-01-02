package warlockfe.warlock3.compose.ui.dashboard

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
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
import warlockfe.warlock3.compose.desktop.ui.dashboard.MicroVmGroupEditor
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.testAppContainer
import warlockfe.warlock3.core.prefs.models.AccountEntity
import warlockfe.warlock3.core.sge.AutoConnectResult
import warlockfe.warlock3.core.sge.MicroVmGroup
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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class MicroVmGroupDashboardTest {
    private lateinit var dir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("microvm-group-dashboard-test")
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        deleteTestDir(dir)
    }

    private fun fakeSgeClientFactory() =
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
                    ) = AutoConnectResult.Failure("not used")

                    override fun close() {}
                }
        }

    private suspend fun buildVm(
        gameState: GameState,
        container: AppContainer,
    ): DashboardViewModel {
        val sgeSettings = SgeSettings(host = "127.0.0.1", port = 1, certificate = ByteArray(0), secure = false)
        return DashboardViewModel(
            gameState = gameState,
            sgeSettings = sgeSettings,
            connectionRepository = container.connectionRepository,
            connectionSettingsRepository = container.connectionSettingsRepository,
            sgeClientFactory = fakeSgeClientFactory(),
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
    }

    private suspend fun seed(appContainer: AppContainer) {
        appContainer.accountRepository.save(AccountEntity(username = "acct", password = "pw"))
        appContainer.connectionRepository.save("acct", "Tholan", "GS4", "Tholan")
        appContainer.connectionRepository.save("acct", "Aelith", "GS4", "Aelith")
        appContainer.connectionRepository.save("acct", "Bryn", "GS4", "Bryn")
        appContainer.connectionRepository.saveTelnetConnection(
            existingId = null,
            name = "Mud",
            host = "mud.example.com",
            port = 4000,
            tls = false,
            character = "Muddy",
            windowTitle = null,
        )
    }

    @Test
    fun `dashboard shows Saved MicroVM Groups tab, New button and saved groups`() =
        runComposeUiTest {
            val gameState = GameState()
            val appContainer = testAppContainer(dir, Dispatchers.Default)
            seed(appContainer)
            val viewModel = buildVm(gameState, appContainer)

            setContent {
                IntUiTheme(
                    theme = JewelTheme.lightThemeDefinition(),
                    styling = ComponentStyling.default(),
                ) {
                    DesktopDashboardView(viewModel, connectToSGE = {})
                }
            }
            waitForIdle()
            onNodeWithText("Saved Connections").assertIsDisplayed()
            onNodeWithText("Saved MicroVM Groups").performClick()
            waitForIdle()

            onNodeWithContentDescription("New MicroVM group").assertIsDisplayed()
            onNodeWithText("No MicroVM groups yet", substring = true).assertIsDisplayed()

            runBlocking {
                appContainer.connectionRepository.saveMicroVmGroup(
                    null,
                    "Hunt team",
                    listOf("gs4:tholan", "gs4:aelith"),
                )
            }
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText("Hunt team").fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("Hunt team").assertIsDisplayed()
            onNodeWithText("2 characters", substring = true).assertIsDisplayed()
            onNodeWithText("Tholan, Aelith", substring = true).assertIsDisplayed()
            onNodeWithContentDescription("Launch Hunt team").assertIsDisplayed()
        }

    @Test
    fun `group editor offers only play net connections, preselects members and saves edits`() =
        runComposeUiTest {
            val existing = MicroVmGroup(id = "g1", name = "Old name", connectionIds = listOf("gs4:tholan"))
            val connections =
                listOf(
                    StoredConnection(
                        id = "gs4:tholan",
                        name = "Tholan",
                        username = "acct",
                        password = "pw",
                        character = "Tholan",
                        code = "GS4",
                        proxySettings = warlockfe.warlock3.core.sge.ConnectionProxySettings.NONE,
                    ),
                    StoredConnection(
                        id = "gs4:aelith",
                        name = "Aelith",
                        username = "acct",
                        password = "pw",
                        character = "Aelith",
                        code = "GS4",
                        proxySettings = warlockfe.warlock3.core.sge.ConnectionProxySettings.NONE,
                    ),
                    StoredConnection(
                        id = "mud.example.com:muddy",
                        name = "Mud",
                        username = "",
                        password = null,
                        character = "Muddy",
                        code = "mud.example.com",
                        proxySettings = warlockfe.warlock3.core.sge.ConnectionProxySettings.NONE,
                        protocol = warlockfe.warlock3.core.sge.ConnectionProtocol.TELNET,
                        host = "mud.example.com",
                        port = 4000,
                    ),
                )
            var saved: Pair<String, List<String>>? = null
            var dismissed = false
            setContent {
                IntUiTheme(
                    theme = JewelTheme.lightThemeDefinition(),
                    styling = ComponentStyling.default(),
                ) {
                    MicroVmGroupEditor(
                        existing = existing,
                        connections = connections,
                        onSave = { name, ids -> saved = name to ids },
                        onDismiss = { dismissed = true },
                    )
                }
            }
            waitForIdle()
            onNodeWithContentDescription("Assign Tholan").assertIsDisplayed()
            onNodeWithContentDescription("Assign Aelith").assertIsDisplayed()
            assertTrue(onAllNodesWithContentDescription("Assign Mud").fetchSemanticsNodes().isEmpty())
            onNode(hasSetTextAction()).performTextReplacement("New name")
            onNodeWithContentDescription("Assign Aelith").performClick()
            onNodeWithText("Save").performClick()
            waitForIdle()

            val (name, ids) = assertNotNull(saved)
            assertEquals("New name", name)
            assertEquals(listOf("gs4:tholan", "gs4:aelith"), ids)
            assertTrue(!dismissed)
        }
}
