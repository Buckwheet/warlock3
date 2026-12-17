package warlockfe.warlock3.compose

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ConfigStoreLoadTest {
    @Test
    fun loadsBothStoresConcurrently() =
        runBlocking {
            val characterStarted = CompletableDeferred<Unit>()
            val clientStarted = CompletableDeferred<Unit>()

            withTimeout(5.seconds) {
                loadConfigStores(
                    loadCharacter = {
                        characterStarted.complete(Unit)
                        // Sequential execution would deadlock here: the client lambda cannot
                        // start until this one returns.
                        clientStarted.await()
                    },
                    loadClient = {
                        clientStarted.complete(Unit)
                        characterStarted.await()
                    },
                )
            }
        }

    @Test
    fun failureCancelsSiblingAndPropagates() =
        runBlocking {
            val siblingStarted = CompletableDeferred<Unit>()
            val siblingCancelled = CompletableDeferred<Unit>()

            val error =
                withTimeout(5.seconds) {
                    assertFailsWith<IllegalStateException> {
                        loadConfigStores(
                            loadCharacter = {
                                siblingStarted.await()
                                throw IllegalStateException("boom")
                            },
                            loadClient = {
                                siblingStarted.complete(Unit)
                                try {
                                    awaitCancellation()
                                } catch (e: CancellationException) {
                                    siblingCancelled.complete(Unit)
                                    throw e
                                }
                            },
                        )
                    }
                }

            assertEquals("boom", error.message)
            assertTrue(siblingCancelled.isCompleted)
        }
}
