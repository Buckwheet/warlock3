package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UncaughtExceptionBodyTest {
    private fun body(
        t: Throwable,
        stats: SelectionStats? = null,
        window: String? = null,
        tab: String? = null,
    ) = uncaughtExceptionBody(t, "AWT-EventQueue-0", stats, window, tab, 1234L)

    private fun text(
        body: kotlinx.serialization.json.JsonObject,
        key: String,
    ) = (body[key] as JsonPrimitive).content

    @Test
    fun `the body records the exception class, thread name and atMs`() {
        val b = body(IllegalStateException("boom"))
        assertEquals("java.lang.IllegalStateException", text(b, "exceptionClass"))
        assertEquals("AWT-EventQueue-0", text(b, "thread"))
        assertEquals("1234", text(b, "atMs"))
    }

    @Test
    fun `a message of exactly 300 characters is kept whole`() {
        val msg = "x".repeat(300)
        val b = body(RuntimeException(msg))
        assertEquals(300, text(b, "message").length)
    }

    @Test
    fun `a message of 301 characters is cut to 300`() {
        val msg = "y".repeat(301)
        val b = body(RuntimeException(msg))
        val m = text(b, "message")
        assertEquals(300, m.length)
        assertTrue(msg.startsWith(m))
    }

    @Test
    fun `a null message is written as JSON null`() {
        val b = body(IllegalStateException())
        assertTrue(b["message"] is JsonNull)
    }

    @Test
    fun `the stack keeps its first 25 frames`() {
        val t =
            Throwable("m").apply {
                stackTrace = Array(30) { StackTraceElement("a.B", "m$it", "B.kt", it + 1) }
            }
        val stack = body(t)["stackTop"] as JsonArray
        assertEquals(25, stack.size)
        assertEquals("a.B.m0(B.kt:1)", (stack[0] as JsonPrimitive).content)
        assertEquals("a.B.m24(B.kt:25)", (stack[24] as JsonPrimitive).content)
    }

    @Test
    fun `a stack of exactly 25 frames is kept whole`() {
        val t =
            Throwable("m").apply {
                stackTrace = Array(25) { StackTraceElement("a.B", "m$it", "B.kt", it + 1) }
            }
        val stack = body(t)["stackTop"] as JsonArray
        assertEquals(25, stack.size)
        val t26 =
            Throwable("m").apply {
                stackTrace = Array(26) { StackTraceElement("a.B", "m$it", "B.kt", it + 1) }
            }
        assertEquals(25, (body(t26)["stackTop"] as JsonArray).size)
    }

    @Test
    fun `the cause chain lists at most 5 causes`() {
        fun chainWithCauses(n: Int): Throwable {
            var t: Throwable = RuntimeException("leaf")
            repeat(n) { t = RuntimeException("cause$it", t) }
            return t
        }
        val b6 = body(chainWithCauses(6))
        assertEquals(5, (b6["causeChain"] as JsonArray).size)
        val b5 = body(chainWithCauses(5))
        assertEquals(5, (b5["causeChain"] as JsonArray).size)
        val b4 = body(chainWithCauses(4))
        assertEquals(4, (b4["causeChain"] as JsonArray).size)
    }

    @Test
    fun `a throwable with no cause has an empty causeChain`() {
        val b = body(RuntimeException("x"))
        val cc = b["causeChain"] as JsonArray
        assertEquals(0, cc.size)
    }

    @Test
    fun `each cause entry carries its class and first frame`() {
        val cause = IllegalArgumentException("c")
        val t = RuntimeException("root", cause)
        val b = body(t)
        val cc = b["causeChain"] as JsonArray
        assertEquals(1, cc.size)
        val entry = cc[0] as kotlinx.serialization.json.JsonObject
        assertTrue("class" in entry)
        assertTrue("firstFrame" in entry)
    }

    @Test
    fun `a selection object is written when stats are given`() {
        val stats =
            SelectionStats(
                windowName = "Main",
                hasSelection = true,
                selectedLineCount = 4,
                pinnedRowCount = 3,
                oldestSerial = 5L,
                newestSerial = 9L,
            )
        val b = body(RuntimeException("x"), stats = stats)
        val sel = b["selection"] as kotlinx.serialization.json.JsonObject
        assertEquals("Main", text(sel, "windowName"))
        assertEquals("true", text(sel, "hasSelection"))
        assertEquals("4", text(sel, "selectedLineCount"))
        assertEquals("3", text(sel, "pinnedRowCount"))
        assertEquals("5", text(sel, "oldestSerial"))
        assertEquals("9", text(sel, "newestSerial"))
    }

    @Test
    fun `no selection key when stats are null`() {
        val b = body(RuntimeException("x"))
        assertFalse("selection" in b)
    }

    @Test
    fun `the selection object holds only counts and serials, no text`() {
        val stats = SelectionStats("Main", true, 4, 3, 5L, 9L)
        val b = body(RuntimeException("x"), stats = stats)
        val sel = b["selection"] as kotlinx.serialization.json.JsonObject
        assertEquals(
            setOf("windowName", "hasSelection", "selectedLineCount", "pinnedRowCount", "oldestSerial", "newestSerial"),
            sel.keys,
        )
    }

    @Test
    fun `focusedWindowName and activeTab are written only when known`() {
        val b = body(RuntimeException("x"), window = "Main", tab = null)
        assertEquals("Main", text(b, "focusedWindowName"))
        assertFalse("activeTab" in b)
    }

    @Test
    fun `a window name with a path or '=' is filtered`() {
        val b = body(RuntimeException("x"), window = "/tmp/x=1")
        assertEquals("[filtered]", text(b, "focusedWindowName"))
    }

    @Test
    fun `a thread name containing a colon is filtered`() {
        val t = RuntimeException("x")
        val b = uncaughtExceptionBody(t, "bad:name", null, null, null, 1234L)
        assertEquals("[filtered]", text(b, "thread"))
    }
}
