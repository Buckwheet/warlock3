package warlockfe.warlock3.compose

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class ProxyLaunchGateTest {
    @Test
    fun samePortWaitsForHandoffWhileOtherPortsAndDirectConnectionsBypassTheQueue() =
        runTest {
            val gate = ProxyLaunchGate()
            val events = mutableListOf<String>()
            val first =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    gate.run("localhost", 10024) {
                        events += "first"
                        awaitCancellation()
                    }
                }
            val second =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    gate.run("localhost", 10024) { events += "second" }
                }
            gate.run("localhost", 10025) { events += "other-port" }
            gate.run(null, 0) { events += "direct" }
            assertEquals(listOf("first", "other-port", "direct"), events)
            first.cancelAndJoin()
            second.join()
            assertEquals(listOf("first", "other-port", "direct", "second"), events)
        }

    @Test
    fun equivalentLoopbackHostsShareOneGateWhileOtherPortsOverlap() =
        runTest {
            val gate = ProxyLaunchGate()
            val events = mutableListOf<String>()
            val first =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    gate.run("localhost", 10024) {
                        events += "first"
                        awaitCancellation()
                    }
                }
            val second =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    gate.run("127.0.0.1", 10024) { events += "second" }
                }
            val third =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    gate.run("::1", 10024) { events += "third" }
                }
            gate.run("127.0.0.1", 10025) { events += "other-port" }
            assertEquals(listOf("first", "other-port"), events)
            first.cancelAndJoin()
            second.join()
            third.join()
            assertEquals(listOf("first", "other-port"), events.take(2))
            assertEquals(setOf("second", "third"), events.drop(2).toSet())
        }

    @Test
    fun cancellationWhileTheEntryBookkeepingLockIsHeldStillReleasesTheEntry() =
        runTest {
            val gate = ProxyLaunchGate()
            val entered = CompletableDeferred<Unit>()
            val launch =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    gate.run("127.0.0.1", 10024) {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                }
            entered.await()
            gate.entriesLock.lock()
            try {
                launch.cancel()
                runCurrent()
                assertEquals(1, gate.entryCount)
            } finally {
                gate.entriesLock.unlock()
            }
            launch.join()
            assertEquals(0, gate.entryCount, "a cancelled launch must not retain its gate entry")
        }
}
