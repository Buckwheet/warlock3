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
    fun proxiesWaitForHandoffButDirectConnectionsBypassTheQueue() =
        runTest {
            val gate = ProxyLaunchGate()
            val events = mutableListOf<String>()
            val first =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    gate.run(true) {
                        events += "first"
                        awaitCancellation()
                    }
                }
            val second =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    gate.run(true) { events += "second" }
                }
            gate.run(false) { events += "direct" }
            assertEquals(listOf("first", "direct"), events)
            first.cancelAndJoin()
            second.join()
            assertEquals(listOf("first", "direct", "second"), events)
        }
}
