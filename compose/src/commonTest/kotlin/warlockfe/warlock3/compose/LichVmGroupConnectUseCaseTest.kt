package warlockfe.warlock3.compose

import kotlinx.coroutines.test.runTest
import warlockfe.warlock3.core.lichvm.LichVmLogFileHandler
import warlockfe.warlock3.core.lichvm.LichVmLogFileSettings
import warlockfe.warlock3.core.lichvm.LichVmUploadPreparer
import warlockfe.warlock3.core.lichvm.LichVmUploadSettings
import warlockfe.warlock3.core.lichvm.LichVmUploads
import warlockfe.warlock3.core.prefs.LichVmSettings
import warlockfe.warlock3.core.sge.ConnectionProtocol
import warlockfe.warlock3.core.sge.ConnectionProxySettings
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.core.sge.StoredConnection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private fun groupLichVmSettings() = LichVmSettings(baseUrl = "https://lich.example.com", controlToken = "test-control-token")

private fun groupConnection(
    name: String,
    code: String = "GS3",
    password: String? = "pw",
    protocol: ConnectionProtocol = ConnectionProtocol.SGE,
    mudMobile: Boolean = false,
) = StoredConnection(
    id = "${code.lowercase()}:${name.lowercase()}",
    name = name,
    username = "acct",
    password = password,
    character = name,
    code = code,
    proxySettings = ConnectionProxySettings.NONE,
    mudMobile = mudMobile,
    protocol = protocol,
)

class LichVmGroupConnectUseCaseTest {
    private class Fixture {
        val events = mutableListOf<String>()
        val statuses = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val authenticated = mutableListOf<String>()
        var settings = groupLichVmSettings()
        var clientClosed = 0
        var agentStartedWith: List<LichVmCharacter>? = null
        var agentUploads: LichVmUploads? = null
        var agentAborted = false
        var onCreateSession: suspend () -> Unit = {}
        var onAuthenticate: suspend (StoredConnection) -> List<String> = { connection ->
            listOf("GAME=STORM", "GAMECODE=GS3", "GAMEHOST=example.invalid", "GAMEPORT=10024", "KEY=key-${connection.name}")
        }
        var onAgentStart: suspend () -> Unit = {}
        var onAgentStarted: suspend () -> Unit = {}
        var createGames: suspend (LichVmAgent, List<GameStarter>) -> List<LichVmClientHandle<Unit>> = { _, starters ->
            events += "clients"
            starters.map {
                LichVmClientHandle(Unit) {
                    events += "client-close"
                    clientClosed++
                }
            }
        }

        val api =
            object : LichVmSessionApi {
                override suspend fun createSession(settings: LichVmSettings): LichVmSession {
                    events += "create"
                    onCreateSession()
                    return LichVmSession("session-1", "wss://example.invalid/ws", "token") {
                        events += "delete"
                        deleted += "session-1"
                    }
                }
            }

        val agent =
            object : LichVmAgent {
                override suspend fun connect(session: LichVmSession) {
                    events += "connect"
                }

                override suspend fun start(
                    character: LichVmCharacter,
                    uploads: LichVmUploads,
                ) {
                    error("group launch should use the list start")
                }

                override suspend fun start(
                    characters: List<LichVmCharacter>,
                    uploads: LichVmUploads,
                ) {
                    events += "start"
                    agentStartedWith = characters
                    agentUploads = uploads
                    onAgentStart()
                }

                override suspend fun awaitStarted() {
                    events += "started"
                    onAgentStarted()
                }

                override suspend fun close() {
                    events += "close"
                }

                override suspend fun abort() {
                    events += "abort"
                    agentAborted = true
                }
            }

        suspend fun connect(
            connections: List<StoredConnection>,
            starters: List<GameStarter> = connections.map { GameStarter { true } },
        ): GameConnectResult {
            val useCase =
                LichVmGroupConnectUseCase(
                    api = api,
                    settingsProvider = { settings },
                    uploadPreparer =
                        object : LichVmUploadPreparer {
                            override suspend fun prepare(settings: LichVmUploadSettings): LichVmUploads {
                                events += "upload"
                                return LichVmUploads("scripts", "db3")
                            }
                        },
                    authenticate = { _, connection, _ ->
                        events += "sge:${connection.name}"
                        authenticated += connection.name
                        onAuthenticate(connection)
                    },
                    createAgent = {
                        events += "agent"
                        agent
                    },
                    createGames = { agent, list -> createGames(agent, list) },
                )
            return useCase(
                sgeSettings = SgeSettings(host = "127.0.0.1", port = 1, certificate = ByteArray(0), secure = false),
                connections = connections,
                starters = starters,
                onStatus = { statuses += it },
            )
        }
    }

    @Test
    fun twoCharactersLaunchInOneSessionWithOneUploadAndOneStart() =
        runTest {
            val fixture = Fixture()
            val connections = listOf(groupConnection("Tholan"), groupConnection("Aelith"))

            val result = fixture.connect(connections)

            assertEquals(GameConnectResult.Started, result)
            assertEquals(
                listOf(
                    "upload",
                    "sge:Tholan",
                    "sge:Aelith",
                    "create",
                    "agent",
                    "connect",
                    "start",
                    "started",
                    "clients",
                ),
                fixture.events,
            )
            assertEquals(listOf("Tholan", "Aelith"), fixture.agentStartedWith?.map { it.name })
            assertEquals(listOf("KEY=key-Tholan", "KEY=key-Aelith"), fixture.agentStartedWith?.map { it.sal.last() })
            assertTrue(fixture.agentUploads?.scriptsTarGzB64 == "scripts")
            assertEquals(
                listOf(
                    "Logging in to SGE...",
                    "Starting cloud session... (can take 10–30 s)",
                    "Connecting to the game...",
                ),
                fixture.statuses,
            )
            assertEquals(0, fixture.clientClosed)
            assertTrue(fixture.deleted.isEmpty())
            assertTrue(!fixture.agentAborted)
        }

    @Test
    fun loginFailureForOneCharacterCreatesNoSession() =
        runTest {
            val fixture = Fixture()
            fixture.onAuthenticate = { connection ->
                if (connection.name == "Aelith") throw LichVmLoginException("bad password")
                listOf("GAME=STORM", "GAMECODE=GS3", "KEY=key-${connection.name}")
            }
            val connections = listOf(groupConnection("Tholan"), groupConnection("Aelith"))

            val result = fixture.connect(connections)

            assertEquals(GameConnectResult.Failure("bad password"), result)
            assertEquals(listOf("upload", "sge:Tholan", "sge:Aelith"), fixture.events)
            assertTrue(fixture.deleted.isEmpty())
        }

    @Test
    fun startFailureAbortsAgentAndDeletesSession() =
        runTest {
            val fixture = Fixture()
            fixture.onAgentStarted = { throw LichVmAgentException() }

            val result = fixture.connect(listOf(groupConnection("Tholan"), groupConnection("Aelith")))

            assertEquals(GameConnectResult.Failure("The Lich agent could not start the game."), result)
            assertTrue(fixture.agentAborted)
            assertEquals(listOf("session-1"), fixture.deleted)
            assertEquals(0, fixture.clientClosed)
        }

    @Test
    fun clientFailureClosesPublishedGamesAndAbortsSession() =
        runTest {
            val fixture = Fixture()
            var published = 0
            fixture.createGames = { _, starters ->
                fixture.events += "clients"
                val handles = mutableListOf<LichVmClientHandle<Unit>>()
                try {
                    starters.forEachIndexed { index, _ ->
                        if (index == 1) error("second game failed")
                        published++
                        handles +=
                            LichVmClientHandle(Unit) {
                                fixture.events += "client-close"
                                fixture.clientClosed++
                            }
                    }
                    handles
                } catch (e: Throwable) {
                    handles.forEach { it.close() }
                    throw e
                }
            }

            val result = fixture.connect(listOf(groupConnection("Tholan"), groupConnection("Aelith")))

            assertIs<GameConnectResult.Failure>(result)
            assertEquals(1, published)
            assertEquals(1, fixture.clientClosed)
            assertTrue(fixture.agentAborted)
            assertEquals(listOf("session-1"), fixture.deleted)
        }

    @Test
    fun invalidGroupsFailBeforeAnySessionWork() =
        runTest {
            val fixture = Fixture()
            val telnet =
                groupConnection("Mud", code = "mud.example.com", protocol = ConnectionProtocol.TELNET)
                    .copy(host = "mud.example.com", port = 4000)

            assertIs<GameConnectResult.Failure>(fixture.connect(emptyList()))
            assertIs<GameConnectResult.Failure>(fixture.connect(listOf(telnet)))
            assertIs<GameConnectResult.Failure>(fixture.connect(listOf(groupConnection("NoPass", password = null))))
            assertIs<GameConnectResult.Failure>(fixture.connect(listOf(groupConnection("MudMobile", mudMobile = true))))
            assertIs<GameConnectResult.Failure>(fixture.connect(List(13) { groupConnection("Char$it") }))
            assertTrue(fixture.events.isEmpty())
        }
}
