package warlockfe.warlock3.compose

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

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
    fun slotCreatesOnceAndHandsTheResourceToClose() {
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
        assertSame(resource, slot.close())
        assertFalse(resource.disposed)
        assertNull(slot.close())
        assertFailsWith<IllegalStateException> { slot.get() }
    }

    @Test
    fun slotDoesNotCreateAResourceAfterClose() {
        var creations = 0
        val slot =
            LazyCloseableSlot(
                create = {
                    creations++
                    FakeResource()
                },
                dispose = { it.disposed = true },
            )

        assertNull(slot.close())
        assertFailsWith<IllegalStateException> { slot.get() }
        assertEquals(0, creations)
    }

    @Test
    fun slotDisposesAResourceCreatedWhileShutdownRacesIt() {
        val resource = FakeResource()
        lateinit var slot: LazyCloseableSlot<FakeResource>
        slot =
            LazyCloseableSlot(
                create = {
                    // Shutdown lands after the slot read its open state and before creation commits.
                    slot.close()
                    resource
                },
                dispose = { it.disposed = true },
            )

        assertFailsWith<IllegalStateException> { slot.get() }
        assertTrue(resource.disposed)
        assertNull(slot.close())
    }
}
