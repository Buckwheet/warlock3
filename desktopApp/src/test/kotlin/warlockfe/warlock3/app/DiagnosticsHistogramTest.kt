package warlockfe.warlock3.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticsHistogramTest {
    private fun fixture(rows: Int): String {
        val sb = StringBuilder()
        sb.append("  num     #instances         #bytes  class (module)\n")
        sb.append("----------------------------------------------------------------------------------------\n")
        for (i in 1..rows) {
            sb.append("%4d: %12d %14d  java.lang.Class$i (java.base)\n".format(i, 1000L + i, 2000L + i))
        }
        sb.append("----------------------------------------------------------------------------------------\n")
        sb.append("Total: %12d %14d\n".format(1000L * rows, 2000L * rows))
        return sb.toString()
    }

    @Test
    fun `each row yields its instance count, byte count and class name`() {
        val text = fixture(3)
        val rows = parseClassHistogram(text, top = 10)
        assertEquals(3, rows.size)
        assertEquals("1001 2001 java.lang.Class1 (java.base)", rows[0])
        assertEquals("1002 2002 java.lang.Class2 (java.base)", rows[1])
        assertEquals("1003 2003 java.lang.Class3 (java.base)", rows[2])
    }

    @Test
    fun `exactly the top 60 rows are kept when the histogram has 61`() {
        val rows = parseClassHistogram(fixture(61))
        assertEquals(60, rows.size)
        assertTrue(rows.any { it.contains("java.lang.Class60") })
        assertFalse(rows.any { it.contains("java.lang.Class61") })
    }

    @Test
    fun `all rows are kept when the histogram has exactly 60`() {
        val rows = parseClassHistogram(fixture(60))
        assertEquals(60, rows.size)
        assertTrue(rows.any { it.contains("java.lang.Class60") })
    }

    @Test
    fun `the header, the dashed rule and the Total line are not rows`() {
        val text = fixture(5)
        val rows = parseClassHistogram(text, top = 100)
        assertEquals(5, rows.size)
    }

    @Test
    fun `text with no rows parses to an empty list`() {
        val rows = parseClassHistogram("no rows here\njust text\n")
        assertTrue(rows.isEmpty())
    }

    @Test
    fun `a row without a colon after its index is not a row`() {
        val rows = parseClassHistogram("  12  34  java.lang.String\n")
        assertTrue(rows.isEmpty())
    }
}
