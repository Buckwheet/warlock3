package warlockfe.warlock3.compose

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals

class ProxyLaunchGateTest {
    @Test
    fun sameListenerSerializesWhileLoopbackAliasesOtherPortsAndDirectBypass() =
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
            gate.run("localhost", 10025) { events += "other-port" }
            gate.run(null, 0) { events += "direct" }
            assertEquals(listOf("first", "other-port", "direct"), events)
            first.cancelAndJoin()
            second.join()
            assertEquals(listOf("first", "other-port", "direct", "second"), events)
            val job = launch(start = CoroutineStart.UNDISPATCHED) { gate.run("127.0.0.1", 10024) { awaitCancellation() } }
            gate.entriesLock.lock()
            try {
                job.cancel()
                yield()
                assertEquals(1, gate.entryCount)
            } finally {
                gate.entriesLock.unlock()
            }
            job.join()
            assertEquals(0, gate.entryCount)
        }
}
