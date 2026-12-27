package warlockfe.warlock3.core.prefs

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.execSQL

class BoundedSqliteDriver(
    private val delegate: SQLiteDriver,
) : SQLiteDriver {
    override fun open(fileName: String): SQLiteConnection {
        val connection = delegate.open(fileName)
        try {
            connection.execSQL("PRAGMA cache_size = -2000")
            connection.execSQL("PRAGMA mmap_size = 0")
            connection.execSQL("PRAGMA temp_store = FILE")
            return connection
        } catch (e: Throwable) {
            runCatching { connection.close() }.onFailure { if (it !== e) e.addSuppressed(it) }
            throw e
        }
    }
}
