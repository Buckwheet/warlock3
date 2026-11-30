package warlockfe.warlock3.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FindProcessMainThreadTest {
    @Test
    fun `findProcessMainThread returns a thread named main or null`() {
        val result = findProcessMainThread()
        assertTrue(result == null || result.name == "main")
    }

    @Test
    fun `findProcessMainThread can return a started thread named main`() {
        val existing = Thread.getAllStackTraces().keys.any { it.name == "main" }
        if (existing) {
            val result = findProcessMainThread()
            assertNotNull(result)
            assertEquals("main", result.name)
            return
        }
        val thread = Thread({ Thread.sleep(500) }, "main")
        thread.start()
        try {
            val result = findProcessMainThread()
            assertNotNull(result)
            assertEquals("main", result.name)
        } finally {
            thread.join(1000)
        }
    }
}
