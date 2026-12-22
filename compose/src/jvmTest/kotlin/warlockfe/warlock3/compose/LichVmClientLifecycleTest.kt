package warlockfe.warlock3.compose

import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private class FakeResource {
    var disposed = false
}

class LichVmClientLifecycleTest {
    @Test
    fun createLichVmApiCannotCreateAClientAfterClose() =
        runTest {
            val dir = Files.createTempDirectory("lich-vm-client-lifecycle")
            try {
                val container = testAppContainer(dir, Dispatchers.IO)
                container.externalScope.cancel()
                container.close()

                assertFailsWith<IllegalStateException> {
                    container.createLichVmApi("https://lich-vm.example.test")
                }
            } finally {
                deleteTestDir(dir)
            }
        }

    @Test
    fun slotCreatesOnceAndHandsTheResourceToClose() =
        runTest {
            val resource = FakeResource()
            var creations = 0
            val slot =
                LazyCloseableSlot(
                    create = {
                        creations++
                        resource
                    },
                    dispose = { it.disposed = true },
                )

            assertSame(resource, slot.get())
            assertSame(resource, slot.get())
            assertEquals(1, creations)
            assertEquals(listOf(resource), slot.close())
            assertFalse(resource.disposed)
            assertTrue(slot.close().isEmpty())
            assertFailsWith<IllegalStateException> { slot.get() }
        }

    @Test
    fun slotDoesNotCreateAResourceAfterClose() =
        runTest {
            var creations = 0
            val slot =
                LazyCloseableSlot(
                    create = {
                        creations++
                        FakeResource()
                    },
                    dispose = { it.disposed = true },
                )

            assertTrue(slot.close().isEmpty())
            assertFailsWith<IllegalStateException> { slot.get() }
            assertEquals(0, creations)
        }

    @Test
    fun closeWaitsForAResourceCreatedWhileShutdownRacesIt() {
        runBlocking {
            val resource = FakeResource()
            val constructionStarted = CountDownLatch(1)
            val finishConstruction = CountDownLatch(1)
            val slot =
                LazyCloseableSlot(
                    create = {
                        constructionStarted.countDown()
                        finishConstruction.await()
                        resource
                    },
                    dispose = { it.disposed = true },
                )
            var creationFailure: Throwable? = null
            val creator =
                thread(name = "slot-first-use") {
                    creationFailure =
                        try {
                            slot.get()
                            null
                        } catch (t: Throwable) {
                            t
                        }
                }
            try {
                assertTrue(constructionStarted.await(5, TimeUnit.SECONDS))
                val closing = async(start = CoroutineStart.UNDISPATCHED) { slot.close() }
                assertFalse(closing.isCompleted, "close() returned while construction was in progress")

                // A caller arriving during shutdown is refused without constructing another value.
                assertFailsWith<IllegalStateException> { slot.get() }

                finishConstruction.countDown()
                val closed = closing.await()
                creator.join()

                assertEquals(listOf(resource), closed)
                assertFalse(resource.disposed)
                assertIs<IllegalStateException>(creationFailure)
            } finally {
                finishConstruction.countDown()
                creator.join()
            }
        }
    }

    @Test
    fun cancelledCloseStillClosesAClientRacingFirstUse() {
        runBlocking {
            val dir = Files.createTempDirectory("lich-vm-cancelled-close")
            val constructionStarted = CountDownLatch(1)
            val finishConstruction = CountDownLatch(1)
            val constructed = AtomicReference<HttpClient?>()
            var creationFailure: Throwable? = null
            var closingJob: Job? = null
            val closeCompletedNormally = AtomicBoolean(false)
            try {
                val container =
                    testAppContainer(
                        dir = dir,
                        ioDispatcher = Dispatchers.IO,
                        lichVmClientFactory = {
                            constructionStarted.countDown()
                            finishConstruction.await()
                            newLichVmHttpClient(Dispatchers.IO).also { constructed.set(it) }
                        },
                    )
                container.externalScope.cancel()
                val creator =
                    thread(name = "lich-vm-first-use") {
                        creationFailure =
                            try {
                                container.createLichVmApi("https://lich-vm.example.test")
                                null
                            } catch (t: Throwable) {
                                t
                            }
                    }
                try {
                    assertTrue(constructionStarted.await(5, TimeUnit.SECONDS))
                    val closing =
                        launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                            container.close()
                            closeCompletedNormally.set(true)
                        }
                    closingJob = closing
                    assertFalse(closing.isCompleted, "close() returned while the client was still being constructed")
                    // close() has marked the slot closed before it waits for first use.
                    assertFailsWith<IllegalStateException> {
                        container.createLichVmApi("https://lich-vm.example.test")
                    }

                    closing.cancel()
                    finishConstruction.countDown()
                    withTimeout(5.seconds) { closing.join() }
                    creator.join()

                    assertIs<IllegalStateException>(creationFailure)
                    assertTrue(closeCompletedNormally.get(), "the cancelled close stopped before teardown completed")
                    val client = assertNotNull(constructed.get())
                    assertTrue(
                        client.engine.coroutineContext.job.isCompleted,
                        "the cancelled close stranded the racing client's engine",
                    )
                } finally {
                    finishConstruction.countDown()
                    closingJob?.cancel()
                    creator.join()
                    closingJob?.let { withTimeoutOrNull(5.seconds) { it.join() } }
                }
            } finally {
                deleteTestDir(dir)
            }
        }
    }

    @Test
    fun closeWaitsForTheEngineOfAClientRacingFirstUse() {
        runBlocking {
            val dir = Files.createTempDirectory("lich-vm-client-lifecycle")
            val constructionStarted = CountDownLatch(1)
            val finishConstruction = CountDownLatch(1)
            val constructed = AtomicReference<HttpClient?>()
            var creationFailure: Throwable? = null
            try {
                val container =
                    testAppContainer(
                        dir = dir,
                        ioDispatcher = Dispatchers.IO,
                        lichVmClientFactory = {
                            constructionStarted.countDown()
                            finishConstruction.await()
                            newLichVmHttpClient(Dispatchers.IO).also { constructed.set(it) }
                        },
                    )
                container.externalScope.cancel()
                val creator =
                    thread(name = "lich-vm-first-use") {
                        creationFailure =
                            try {
                                container.createLichVmApi("https://lich-vm.example.test")
                                null
                            } catch (t: Throwable) {
                                t
                            }
                    }
                try {
                    assertTrue(constructionStarted.await(5, TimeUnit.SECONDS))
                    val closing = async(start = CoroutineStart.UNDISPATCHED) { container.close() }
                    assertFalse(closing.isCompleted, "close() returned while the client was still being constructed")

                    finishConstruction.countDown()
                    closing.await()
                    creator.join()

                    assertIs<IllegalStateException>(creationFailure)
                    val client = assertNotNull(constructed.get())
                    assertTrue(
                        client.engine.coroutineContext.job.isCompleted,
                        "the racing client's engine outlived container teardown",
                    )
                } finally {
                    finishConstruction.countDown()
                    creator.join()
                }
            } finally {
                deleteTestDir(dir)
            }
        }
    }
}
