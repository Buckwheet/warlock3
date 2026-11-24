package warlockfe.warlock3.compose.util

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LatestValueWriterTest {
    @Test
    fun aSlowWriteDoesNotLandAfterANewerOne() =
        runTest {
            val stored = mutableListOf<String>()
            // The first write blocks until we let it go, which is the shape that inverts a pair of
            // plain concurrent writes: the older one is still in the store when the newer finishes.
            val firstWriteReached = CompletableDeferred<Unit>()
            val releaseFirstWrite = CompletableDeferred<Unit>()
            val writer =
                LatestValueWriter<String> { value ->
                    if (stored.isEmpty()) {
                        firstWriteReached.complete(Unit)
                        releaseFirstWrite.await()
                    }
                    stored += value
                    true
                }

            val old = launch { writer.write("old") }
            firstWriteReached.await()
            val new = launch { writer.write("new") }
            releaseFirstWrite.complete(Unit)
            old.join()
            new.join()

            assertEquals("new", stored.last(), "the newest layout must be the last one stored")
        }

    @Test
    fun aFlushQueuedBehindAWriteStillStoresTheNewestValue() =
        runTest {
            val stored = mutableListOf<String>()
            val firstWriteReached = CompletableDeferred<Unit>()
            val releaseFirstWrite = CompletableDeferred<Unit>()
            val writer =
                LatestValueWriter<String> { value ->
                    if (stored.isEmpty()) {
                        firstWriteReached.complete(Unit)
                        releaseFirstWrite.await()
                    }
                    stored += value
                    true
                }

            // A save is in flight, the user changes the layout again, and the app is closing: the
            // close path's flush must not write the value the in-flight save was carrying.
            val inFlight = launch { writer.write("old") }
            firstWriteReached.await()
            val closing =
                launch {
                    writer.write("new")
                    writer.flush()
                }
            releaseFirstWrite.complete(Unit)
            inFlight.join()
            closing.join()

            assertEquals("new", stored.last())
        }

    @Test
    fun aFlushWithNothingRecordedWritesNothing() =
        runTest {
            val stored = mutableListOf<String>()
            assertTrue(
                LatestValueWriter<String> {
                    stored += it
                    true
                }.flush(),
            )
            assertEquals(emptyList(), stored)
        }

    @Test
    fun aFlushDoesNotReplayAValueItAlreadyWrote() =
        runTest {
            val stored = mutableListOf<String>()
            val writer =
                LatestValueWriter<String> {
                    stored += it
                    true
                }
            writer.write("layout")
            // Another owner saved a newer arrangement for the same record after this write landed.
            stored += "newer"

            writer.flush()

            assertEquals(listOf("layout", "newer"), stored, "an already-written value must not be replayed")
        }

    /**
     * SQLite failures are reported to the user rather than thrown, so a save that returns false is
     * the only sign the store still holds the older value. Holding the value is what lets the close
     * flush retry it once storage recovers.
     */
    @Test
    fun aFailedSaveLeavesTheValueForALaterFlush() =
        runTest {
            val stored = mutableListOf<String>()
            var failing = true
            val writer =
                LatestValueWriter<String> { value ->
                    if (failing) {
                        false
                    } else {
                        stored += value
                        true
                    }
                }

            assertFalse(writer.write("layout"), "a write that did not land is not a success")
            assertEquals(emptyList(), stored)

            failing = false
            assertTrue(writer.flush(), "the retry stored the value")
            assertEquals(listOf("layout"), stored)
        }

    @Test
    fun aForgottenValueIsNotReplayed() =
        runTest {
            val stored = mutableListOf<String>()
            var failing = true
            val writer =
                LatestValueWriter<String> { value ->
                    if (failing) {
                        false
                    } else {
                        stored += value
                        true
                    }
                }

            assertFalse(writer.write("default"))
            failing = false
            // The caller stored a current value another way: the failed default must not replace it.
            writer.forgetPending()

            assertTrue(writer.flush())
            assertEquals(emptyList(), stored)
        }
}
