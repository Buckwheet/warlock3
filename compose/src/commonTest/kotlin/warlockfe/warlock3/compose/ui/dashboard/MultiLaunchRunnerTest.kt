package warlockfe.warlock3.compose.ui.dashboard

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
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

class MultiLaunchRunnerTest {
    private class FakeLaunch(
        val behavior: suspend (StoredConnection) -> LaunchOutcome,
    ) {
        val calls = mutableListOf<StoredConnection>()
        var inFlight = 0
        var maxInFlight = 0

        suspend fun invoke(connection: StoredConnection): LaunchOutcome {
            calls += connection
            inFlight++
            if (inFlight > maxInFlight) maxInFlight = inFlight
            try {
                return behavior(connection)
            } finally {
                inFlight--
            }
        }
    }

    private fun plan(
        vararg ids: String,
        skipped: List<SkippedLaunch> = emptyList(),
    ) = MultiLaunchPlan(ids.map { conn(it) }, skipped)

    @Test
    fun `each planned launch runs in plan order and a success is recorded as connected`() =
        runTest {
            val a = conn("a")
            val b = conn("b")
            val c = conn("c")
            val fake = FakeLaunch { LaunchOutcome.Connected }
            val record = MultiLaunchRecord()
            val pauses = mutableListOf<Long>()
            val runner = MultiLaunchRunner(fake::invoke, { pauses += it })

            runner.run(MultiLaunchPlan(listOf(a, b, c), emptyList()), record)

            assertEquals(listOf(a, b, c), fake.calls)
            assertEquals(setOf(a, b, c), record.connected.toSet())
            assertTrue(record.failed.isEmpty())
        }

    @Test
    fun `at most three launches are in flight at any time`() =
        runTest {
            val connections = (1..6).map { conn("c$it") }
            val gate = CompletableDeferred<Unit>()
            val fake =
                FakeLaunch {
                    gate.await()
                    LaunchOutcome.Connected
                }
            val record = MultiLaunchRecord()
            val runner = MultiLaunchRunner(fake::invoke, { })

            val job = launch { runner.run(MultiLaunchPlan(connections, emptyList()), record) }
            runCurrent()

            assertEquals(3, fake.maxInFlight)
            assertEquals(3, fake.inFlight)
            assertEquals(3, fake.calls.size)

            gate.complete(Unit)
            job.join()

            assertEquals(3, fake.maxInFlight)
            assertEquals(connections.toSet(), record.connected.toSet())
        }

    @Test
    fun `the gap is waited between launches and not after the last`() =
        runTest {
            assertEquals(200L, MULTI_LAUNCH_GAP_MS)
            assertEquals(3, MULTI_LAUNCH_CONCURRENCY)
            val a = conn("a")
            val b = conn("b")
            val c = conn("c")
            val starts = mutableListOf<Long>()
            val fake =
                FakeLaunch {
                    starts += testScheduler.currentTime
                    LaunchOutcome.Connected
                }
            val record = MultiLaunchRecord()
            val pauses = mutableListOf<Long>()
            val runner =
                MultiLaunchRunner(fake::invoke, {
                    pauses += it
                    delay(it)
                })

            runner.run(MultiLaunchPlan(listOf(a, b, c), emptyList()), record)

            assertEquals(listOf(MULTI_LAUNCH_GAP_MS, MULTI_LAUNCH_GAP_MS), pauses)
            assertEquals(listOf(0L, 200L, 400L), starts)

            val pauses2 = mutableListOf<Long>()
            val runner2 = MultiLaunchRunner(fake::invoke, { pauses2 += it })
            runner2.run(MultiLaunchPlan(listOf(a), emptyList()), MultiLaunchRecord())
            assertTrue(pauses2.isEmpty())
        }

    @Test
    fun `a failing launch does not stop the next`() =
        runTest {
            val a = conn("a")
            val b = conn("b")
            val c = conn("c")
            val fake =
                FakeLaunch { conn ->
                    when (conn.id) {
                        "a" -> LaunchOutcome.Failed("wrong password")
                        "b" -> throw IllegalStateException("boom")
                        else -> LaunchOutcome.Connected
                    }
                }
            val record = MultiLaunchRecord()
            val runner = MultiLaunchRunner(fake::invoke, { })

            runner.run(MultiLaunchPlan(listOf(a, b, c), emptyList()), record)

            assertEquals(listOf(a, b, c), fake.calls)
            assertEquals(setOf(a to "wrong password", b to "Error: boom"), record.failed.toSet())
            assertEquals(setOf(c), record.connected.toSet())
        }

    @Test
    fun `cancelling during a launch stops the rest and keeps the launched ones`() =
        runTest {
            val a = conn("a")
            val b = conn("b")
            val c = conn("c")
            val never = CompletableDeferred<LaunchOutcome>()
            val bStarted = CompletableDeferred<Unit>()
            val fake =
                FakeLaunch { conn ->
                    when (conn.id) {
                        "a" -> {
                            LaunchOutcome.Connected
                        }

                        "b" -> {
                            bStarted.complete(Unit)
                            never.await()
                        }

                        else -> {
                            never.await()
                        }
                    }
                }
            val record = MultiLaunchRecord()
            val runner = MultiLaunchRunner(fake::invoke, { delay(it) })

            val job = launch { runner.run(MultiLaunchPlan(listOf(a, b, c), emptyList()), record) }
            bStarted.await()
            job.cancel()
            job.join()

            assertEquals(listOf(a, b), fake.calls)
            assertEquals(setOf(a), record.connected.toSet())
            assertTrue(record.failed.isEmpty())
            assertFalse(fake.calls.any { it.id == "c" })
        }

    @Test
    fun `a dial cancelled by exception cancels the batch and stops siblings and pending launches`() =
        runTest {
            val a = conn("a")
            val b = conn("b")
            val c = conn("c")
            val aGate = CompletableDeferred<Unit>()
            var aCleanedUp = false
            val fake =
                FakeLaunch { connection ->
                    when (connection.id) {
                        "a" -> {
                            try {
                                aGate.await()
                            } finally {
                                aCleanedUp = true
                            }
                            LaunchOutcome.Connected
                        }

                        "b" -> {
                            throw CancellationException("dial cancelled")
                        }

                        else -> {
                            LaunchOutcome.Connected
                        }
                    }
                }
            val record = MultiLaunchRecord()
            val runner = MultiLaunchRunner(fake::invoke, { delay(it) })
            val failure = CompletableDeferred<Throwable>()
            val job =
                launch {
                    try {
                        runner.run(MultiLaunchPlan(listOf(a, b, c), emptyList()), record)
                        failure.complete(IllegalStateException("batch completed normally"))
                    } catch (e: CancellationException) {
                        failure.complete(e)
                    }
                }
            runCurrent()
            assertEquals(listOf(a), fake.calls)
            assertEquals(1, fake.inFlight)

            advanceTimeBy(MULTI_LAUNCH_GAP_MS)
            runCurrent()
            try {
                withTimeout(1_000) { job.join() }
            } finally {
                aGate.complete(Unit)
                job.cancel()
            }

            val cancelled = failure.await()
            assertTrue(cancelled is CancellationException)
            assertEquals("dial cancelled", cancelled.message)
            assertEquals(listOf(a, b), fake.calls)
            assertTrue(aCleanedUp)
            assertEquals(0, fake.inFlight)
            assertTrue(record.connected.isEmpty())
            assertTrue(record.failed.isEmpty())
        }

    @Test
    fun `the summary lists launched, failed and skipped with reasons`() =
        runTest {
            val a = conn("a")
            val b = conn("b")
            val c = conn("c")
            val plan = MultiLaunchPlan(listOf(a, c), listOf(SkippedLaunch(b, MultiLaunchSkip.ALREADY_CONNECTED)))
            val record = MultiLaunchRecord()
            record.connected += a
            record.failed += c to "wrong password"

            val text = multiLaunchSummary(plan, record, cancelled = false)

            assertEquals("Launched: A\nFailed: C (wrong password)\nSkipped: B (already connected)", text)
            assertFalse(text.contains("Launch cancelled."))
        }

    @Test
    fun `a cancelled summary says what was not started`() =
        runTest {
            val a = conn("a")
            val b = conn("b")
            val c = conn("c")
            val plan = MultiLaunchPlan(listOf(a, c), listOf(SkippedLaunch(b, MultiLaunchSkip.ALREADY_CONNECTED)))
            val record = MultiLaunchRecord()
            record.connected += a

            val text = multiLaunchSummary(plan, record, cancelled = true)

            assertTrue(text.contains("Launch cancelled."))
            assertTrue(text.contains("Not started: C"))
        }

    @Test
    fun `a non-cancelled summary does not report not started`() =
        runTest {
            val a = conn("a")
            val c = conn("c")
            val plan = MultiLaunchPlan(listOf(a, c), emptyList())
            val record = MultiLaunchRecord()
            record.connected += a

            val text = multiLaunchSummary(plan, record, cancelled = false)

            assertFalse(text.contains("Not started"))
        }

    @Test
    fun `a batch with nothing to launch reports so`() =
        runTest {
            val plan = MultiLaunchPlan(emptyList(), emptyList())
            val record = MultiLaunchRecord()

            val text = multiLaunchSummary(plan, record, cancelled = false)

            assertEquals("Nothing to launch.", text)
            assertFalse(text.isEmpty())
        }
}
