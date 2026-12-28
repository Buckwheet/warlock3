package warlockfe.warlock3.compose

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class ProxyLaunchGateTest {
    @Test
    fun samePortWaitsForHandoffWhileOtherPortsAndDirectConnectionsBypassTheQueue() =
        runTest {
            val gate = ProxyLaunchGate()
            val events = mutableListOf<String>()
            val first =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    gate.run("localhost:10024") {
                        events += "first"
                        awaitCancellation()
                    }
                }
            val second =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    gate.run("localhost:10024") { events += "second" }
                }
            gate.run("localhost:10025") { events += "other-port" }
            gate.run(null) { events += "direct" }
            assertEquals(listOf("first", "other-port", "direct"), events)
            first.cancelAndJoin()
            second.join()
            assertEquals(listOf("first", "other-port", "direct", "second"), events)
        }
}
