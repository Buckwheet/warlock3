package warlockfe.warlock3.core.prefs

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File
import java.nio.file.Files
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class BoundedSqliteDriverTest {
    @OptIn(ExperimentalPathApi::class)
    @Test
    fun `every connection is capped and keeps temp storage out of memory`() {
        val dir = Files.createTempDirectory("bounded-sqlite-driver-test")
        try {
            val driver = BoundedSqliteDriver(BundledSQLiteDriver())
            val file = File(dir.toFile(), "prefs.db").absolutePath
            driver.open(file).use { connection ->
                connection.execSQL("CREATE TABLE t (v INTEGER)")
                connection.execSQL("INSERT INTO t VALUES (7)")
                assertBounded(connection)
            }
            // Room and the snapshot probes each open a connection: the second gets the same bounds.
            driver.open(file).use { connection ->
                assertBounded(connection)
                connection.prepare("SELECT v FROM t").use { statement ->
                    assertTrue(statement.step())
                    assertEquals(7L, statement.getLong(0))
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a connection is closed when a pragma fails`() {
        val failure = IllegalStateException("pragma failed")
        var real: SQLiteConnection? = null
        var closed = false
        val driver =
            object : SQLiteDriver {
                override fun open(fileName: String): SQLiteConnection {
                    val connection = BundledSQLiteDriver().open(fileName).also { real = it }
                    return object : SQLiteConnection by connection {
                        override fun prepare(sql: String): SQLiteStatement {
                            if (sql == "PRAGMA mmap_size = 0") throw failure
                            return connection.prepare(sql)
                        }

                        override fun close() {
                            closed = true
                            connection.close()
                        }
                    }
                }
            }
        try {
            val thrown = assertFailsWith<IllegalStateException> { BoundedSqliteDriver(driver).open(":memory:") }
            assertSame(failure, thrown, "the pragma failure was replaced")
            assertTrue(closed, "the native connection leaked after a failed pragma")
        } finally {
            if (!closed) real?.close()
        }
    }

    private fun assertBounded(connection: SQLiteConnection) {
        assertEquals(-BoundedSqliteDriver.PAGE_CACHE_KIB.toLong(), connection.pragma("cache_size"))
        assertEquals(0L, connection.pragma("mmap_size"))
        assertEquals(1L, connection.pragma("temp_store")) // FILE; the bundled build defaults to memory
    }

    private fun SQLiteConnection.pragma(name: String): Long =
        prepare("PRAGMA $name").use { statement ->
            check(statement.step()) { "PRAGMA $name returned no row" }
            statement.getLong(0)
        }
}
