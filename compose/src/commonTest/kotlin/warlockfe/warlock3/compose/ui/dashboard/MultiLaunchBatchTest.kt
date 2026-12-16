package warlockfe.warlock3.compose.ui.dashboard

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.core.sge.ConnectionProxySettings
import warlockfe.warlock3.core.sge.StoredConnection
import kotlin.test.Test
import kotlin.test.assertEquals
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

private class RecordingTabs : MultiLaunchTabs {
    val events = mutableListOf<String>()
    val opened = mutableListOf<GameState>()
    val selected = mutableListOf<GameState>()

    override fun alreadyConnected(): Set<String> = emptySet()

    override fun openTab(): GameState = GameState(startupConnection = null).also { opened += it }

    override fun select(tab: GameState) {
        selected += tab
        events += "select"
    }
}

class MultiLaunchBatchTest {
    @Test
    fun `a three-launch batch opens three tabs`() =
        runTest {
            val tabs = RecordingTabs()
            val logins = mutableListOf<Pair<StoredConnection, GameState>>()
            val dial =
                MultiLaunchDial(tabs) { connection, tab ->
                    logins += connection to tab
                    tabs.events += "login:${connection.id}"
                    LaunchOutcome.Connected
                }
            val runner = MultiLaunchRunner(dial::launch, pause = { })

            val a = conn("a")
            val b = conn("b")
            val c = conn("c")
            runner.run(MultiLaunchPlan(listOf(a, b, c), emptyList()), MultiLaunchRecord())
            dial.finish()

            assertEquals(setOf("a", "b", "c"), logins.map { it.first.id }.toSet())
            assertEquals(3, tabs.opened.size)
        }

    @Test
    fun `logins run with bounded concurrency, each on its own opened tab`() =
        runTest {
            val tabs = RecordingTabs()
            val logins = mutableListOf<Pair<StoredConnection, GameState>>()
            var inFlight = 0
            var maxInFlight = 0
            val gate = CompletableDeferred<Unit>()
            val dial =
                MultiLaunchDial(tabs) { connection, tab ->
                    logins += connection to tab
                    tabs.events += "login:${connection.id}"
                    inFlight++
                    if (inFlight > maxInFlight) maxInFlight = inFlight
                    try {
                        gate.await()
                        LaunchOutcome.Connected
                    } finally {
                        inFlight--
                    }
                }
            val runner = MultiLaunchRunner(dial::launch, pause = { })

            val connections = listOf(conn("a"), conn("b"), conn("c"), conn("d"))
            val job = launch { runner.run(MultiLaunchPlan(connections, emptyList()), MultiLaunchRecord()) }
            runCurrent()

            assertEquals(3, inFlight)
            assertEquals(3, maxInFlight)

            gate.complete(Unit)
            job.join()
            dial.finish()

            assertEquals(3, maxInFlight)
            assertEquals(4, logins.size)
            assertEquals(4, tabs.opened.toSet().size)
            assertEquals(tabs.opened.toSet(), logins.map { it.second }.toSet())
        }

    @Test
    fun `no login is ever given the dashboard's own tab`() =
        runTest {
            val tabs = RecordingTabs()
            val home = GameState(startupConnection = null)
            val logins = mutableListOf<Pair<StoredConnection, GameState>>()
            val dial =
                MultiLaunchDial(tabs) { connection, tab ->
                    logins += connection to tab
                    tabs.events += "login:${connection.id}"
                    LaunchOutcome.Connected
                }
            val runner = MultiLaunchRunner(dial::launch, pause = { })

            val a = conn("a")
            val b = conn("b")
            val c = conn("c")
            runner.run(MultiLaunchPlan(listOf(a, b, c), emptyList()), MultiLaunchRecord())
            dial.finish()

            assertEquals(3, logins.size)
            assertFalse(logins.any { it.second === home })
        }

    @Test
    fun `the first opened tab is selected once, after the last login`() =
        runTest {
            val tabs = RecordingTabs()
            val dial =
                MultiLaunchDial(tabs) { connection, tab ->
                    tabs.events += "login:${connection.id}"
                    LaunchOutcome.Connected
                }
            val runner = MultiLaunchRunner(dial::launch, pause = { })

            val a = conn("a")
            val b = conn("b")
            val c = conn("c")
            runner.run(MultiLaunchPlan(listOf(a, b, c), emptyList()), MultiLaunchRecord())
            dial.finish()

            assertEquals(setOf("login:a", "login:b", "login:c"), tabs.events.dropLast(1).toSet())
            assertEquals("select", tabs.events.last())
            assertEquals(4, tabs.events.size)
            assertEquals(listOf(tabs.opened[0]), tabs.selected)
            assertEquals(1, tabs.selected.size)
        }

    @Test
    fun `a failed middle login does not stop the third`() =
        runTest {
            val tabs = RecordingTabs()
            val logins = mutableListOf<Pair<StoredConnection, GameState>>()
            val outcomes =
                mapOf(
                    "b" to LaunchOutcome.Failed("wrong password"),
                )
            val dial =
                MultiLaunchDial(tabs) { connection, tab ->
                    logins += connection to tab
                    tabs.events += "login:${connection.id}"
                    outcomes[connection.id] ?: LaunchOutcome.Connected
                }
            val runner = MultiLaunchRunner(dial::launch, pause = { })
            val record = MultiLaunchRecord()

            val a = conn("a")
            val b = conn("b")
            val c = conn("c")
            runner.run(MultiLaunchPlan(listOf(a, b, c), emptyList()), record)
            dial.finish()

            assertEquals(setOf(a, c), record.connected.toSet())
            assertEquals(setOf(b to "wrong password"), record.failed.toSet())
            assertEquals(3, logins.size)
            assertEquals(3, tabs.opened.size)
        }

    @Test
    fun `a cancelled batch still selects the first opened tab`() =
        runTest {
            val tabs = RecordingTabs()
            val never = CompletableDeferred<LaunchOutcome>()
            val logins = mutableListOf<Pair<StoredConnection, GameState>>()
            val dial =
                MultiLaunchDial(tabs) { connection, tab ->
                    logins += connection to tab
                    tabs.events += "login:${connection.id}"
                    if (connection.id == "b") never.await() else LaunchOutcome.Connected
                }
            val runner = MultiLaunchRunner(dial::launch, pause = { delay(it) })
            val record = MultiLaunchRecord()

            val a = conn("a")
            val b = conn("b")
            val c = conn("c")
            val job =
                launch {
                    try {
                        runner.run(MultiLaunchPlan(listOf(a, b, c), emptyList()), record)
                    } finally {
                        dial.finish()
                    }
                }
            advanceTimeBy(MULTI_LAUNCH_GAP_MS)
            runCurrent()
            job.cancel()
            job.join()

            assertEquals(listOf(tabs.opened[0]), tabs.selected)
            assertEquals(2, tabs.opened.size)
            assertEquals(listOf("a", "b"), logins.map { it.first.id })
        }

    @Test
    fun `an empty plan opens no tab and selects nothing`() =
        runTest {
            val tabs = RecordingTabs()
            val dial =
                MultiLaunchDial(tabs) { connection, tab ->
                    tabs.events += "login:${connection.id}"
                    LaunchOutcome.Connected
                }
            val runner = MultiLaunchRunner(dial::launch, pause = { })

            runner.run(MultiLaunchPlan(emptyList(), emptyList()), MultiLaunchRecord())
            dial.finish()

            assertTrue(tabs.opened.isEmpty())
            assertTrue(tabs.selected.isEmpty())
        }
}
