package warlockfe.warlock3.compose.ui.dashboard

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.core.sge.ConnectionProxySettings
import warlockfe.warlock3.core.sge.StoredConnection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private fun conn(id: String) =
    StoredConnection(
        id = id,
        name = id.uppercase(),
        username = "acct",
        password = "pw",
        character = "char-$id",
        code = "C",
        proxySettings = ConnectionProxySettings.NONE,
    )

private class FakeTabs : MultiLaunchTabs {
    val opened = mutableListOf<GameState>()
    val selected = mutableListOf<GameState>()
    val discarded = mutableListOf<GameState>()

    override fun alreadyConnected(): Set<String> = emptySet()

    override fun openTab(): GameState = GameState(startupConnection = null).also { opened += it }

    override fun select(tab: GameState) {
        selected += tab
    }

    override fun discardTab(tab: GameState) {
        discarded += tab
    }
}

class MultiLaunchDialTest {
    private class FakeLogins(
        var hereOutcome: LaunchOutcome = LaunchOutcome.Connected,
        var onOutcome: LaunchOutcome = LaunchOutcome.Connected,
    ) {
        val hereCalls = mutableListOf<StoredConnection>()
        val onCalls = mutableListOf<Pair<StoredConnection, GameState>>()

        suspend fun loginHere(connection: StoredConnection): LaunchOutcome {
            hereCalls += connection
            return hereOutcome
        }

        suspend fun loginOn(
            connection: StoredConnection,
            tab: GameState,
        ): LaunchOutcome {
            onCalls += connection to tab
            return onOutcome
        }
    }

    @Test
    fun `the first launch logs in on the home tab and opens no tab`() =
        runBlockingDial {
            val home = GameState(startupConnection = null)
            val tabs = FakeTabs()
            val logins = FakeLogins()
            val dial = MultiLaunchDial(home, tabs, logins::loginHere, logins::loginOn)

            dial.launch(conn("a"))

            assertEquals(listOf(conn("a")), logins.hereCalls)
            assertTrue(logins.onCalls.isEmpty())
            assertTrue(tabs.opened.isEmpty())
        }

    @Test
    fun `each later launch opens exactly one new tab and logs in on it`() =
        runBlockingDial {
            val home = GameState(startupConnection = null)
            val tabs = FakeTabs()
            val logins = FakeLogins()
            val dial = MultiLaunchDial(home, tabs, logins::loginHere, logins::loginOn)

            dial.launch(conn("a"))
            dial.launch(conn("b"))
            assertEquals(1, tabs.opened.size)

            dial.launch(conn("c"))

            assertEquals(2, tabs.opened.size)
            assertEquals(listOf(tabs.opened[0], tabs.opened[1]), logins.onCalls.map { it.second })
            assertEquals(listOf("b", "c"), logins.onCalls.map { it.first.id })
        }

    @Test
    fun `a later launch never logs in on the home tab`() =
        runBlockingDial {
            val home = GameState(startupConnection = null)
            val tabs = FakeTabs()
            val logins = FakeLogins()
            val dial = MultiLaunchDial(home, tabs, logins::loginHere, logins::loginOn)

            dial.launch(conn("a"))
            dial.launch(conn("b"))
            dial.launch(conn("c"))

            assertTrue(logins.onCalls.isNotEmpty())
            assertTrue(logins.onCalls.all { it.second !== home })
        }

    @Test
    fun `finish selects the home tab once`() =
        runBlockingDial {
            val home = GameState(startupConnection = null)
            val tabs = FakeTabs()
            val logins = FakeLogins()
            val dial = MultiLaunchDial(home, tabs, logins::loginHere, logins::loginOn)

            dial.launch(conn("a"))
            dial.launch(conn("b"))

            assertTrue(tabs.selected.isEmpty())
            dial.finish()
            assertEquals(listOf(home), tabs.selected)
        }

    @Test
    fun `the outcome of each launch is returned unchanged`() =
        runBlockingDial {
            val home = GameState(startupConnection = null)
            val tabs = FakeTabs()
            val failed = LaunchOutcome.Failed("wrong password")
            val logins = FakeLogins(hereOutcome = failed, onOutcome = LaunchOutcome.Connected)
            val dial = MultiLaunchDial(home, tabs, logins::loginHere, logins::loginOn)

            assertEquals(failed, dial.launch(conn("a")))
            assertEquals(LaunchOutcome.Connected, dial.launch(conn("b")))
        }

    @Test
    fun `a failed first launch still makes later launches open new tabs`() =
        runBlockingDial {
            val home = GameState(startupConnection = null)
            val tabs = FakeTabs()
            val logins = FakeLogins(hereOutcome = LaunchOutcome.Failed("nope"))
            val dial = MultiLaunchDial(home, tabs, logins::loginHere, logins::loginOn)

            val first = dial.launch(conn("a"))
            val second = dial.launch(conn("b"))

            assertEquals(LaunchOutcome.Failed("nope"), first)
            assertEquals(LaunchOutcome.Connected, second)
            assertEquals(1, tabs.opened.size)
            assertTrue(logins.onCalls.first().second !== home)
        }

    @Test
    fun `a launch that fails closes the tab it opened`() =
        runBlockingDial {
            val home = GameState(startupConnection = null)
            val tabs = FakeTabs()
            val logins = FakeLogins(onOutcome = LaunchOutcome.Failed("wrong password"))
            val dial = MultiLaunchDial(home, tabs, logins::loginHere, logins::loginOn)

            dial.launch(conn("a"))
            dial.launch(conn("b"))

            assertEquals(tabs.opened, tabs.discarded)
        }

    @Test
    fun `a connected launch keeps its tab`() =
        runBlockingDial {
            val home = GameState(startupConnection = null)
            val tabs = FakeTabs()
            val logins = FakeLogins()
            val dial = MultiLaunchDial(home, tabs, logins::loginHere, logins::loginOn)

            dial.launch(conn("a"))
            dial.launch(conn("b"))

            assertTrue(tabs.discarded.isEmpty())
            assertEquals(1, tabs.opened.size)
        }

    @Test
    fun `the home tab is never discarded, even when its login fails`() =
        runBlockingDial {
            val home = GameState(startupConnection = null)
            val tabs = FakeTabs()
            val logins = FakeLogins(hereOutcome = LaunchOutcome.Failed("nope"))
            val dial = MultiLaunchDial(home, tabs, logins::loginHere, logins::loginOn)

            dial.launch(conn("a"))

            assertTrue(tabs.discarded.isEmpty())
        }

    @Test
    fun `a cancelled launch closes its tab and the cancellation propagates`() =
        runBlockingDial {
            val home = GameState(startupConnection = null)
            val tabs = FakeTabs()
            val started = CompletableDeferred<Unit>()
            val logins = FakeLogins()
            val dial =
                MultiLaunchDial(home, tabs, logins::loginHere, { _, _ ->
                    started.complete(Unit)
                    awaitCancellation()
                })

            dial.launch(conn("a"))
            kotlinx.coroutines.coroutineScope {
                val job = launch { dial.launch(conn("b")) }
                started.await()
                job.cancelAndJoin()

                assertTrue(job.isCancelled)
                assertEquals(1, tabs.discarded.size)
            }
        }

    @Test
    fun `a launch whose login throws closes its tab and rethrows`() =
        runBlockingDial {
            val home = GameState(startupConnection = null)
            val tabs = FakeTabs()
            val logins = FakeLogins()
            val dial =
                MultiLaunchDial(home, tabs, logins::loginHere, { _, _ ->
                    throw IllegalStateException("boom")
                })

            dial.launch(conn("a"))
            assertFailsWith<IllegalStateException> { dial.launch(conn("b")) }

            assertEquals(1, tabs.discarded.size)
        }

    private fun runBlockingDial(block: suspend () -> Unit) {
        kotlinx.coroutines.runBlocking { block() }
    }
}
