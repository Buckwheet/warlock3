package warlockfe.warlock3.compose

import kotlin.test.Test
import kotlin.test.assertEquals

class ConnectToGameUseCaseBackoffTest {
    @Test
    fun backoffSequence() {
        assertEquals(50L, nextProxyRetryDelayMs(0))
        assertEquals(100L, nextProxyRetryDelayMs(1))
        assertEquals(200L, nextProxyRetryDelayMs(2))
        assertEquals(400L, nextProxyRetryDelayMs(3))
        assertEquals(500L, nextProxyRetryDelayMs(4))
        assertEquals(500L, nextProxyRetryDelayMs(10))
    }
}
