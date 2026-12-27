package warlockfe.warlock3.core.prefs

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.execSQL

/**
 * Wraps a [SQLiteDriver] so every connection it opens holds only a bounded native cache. SQLite's
 * page cache, memory-mapped window and temp tables live outside the JVM heap, invisible to heap
 * telemetry; a negative `cache_size` is KiB regardless of page size, and temp storage goes to disk.
 */
class BoundedSqliteDriver(
    private val delegate: SQLiteDriver,
    private val pageCacheKiB: Int = PAGE_CACHE_KIB,
) : SQLiteDriver {
    init {
        require(pageCacheKiB > 0) { "pageCacheKiB must be positive" }
    }

    override fun open(fileName: String): SQLiteConnection {
        val connection = delegate.open(fileName)
        try {
            connection.execSQL("PRAGMA cache_size = -$pageCacheKiB")
            connection.execSQL("PRAGMA mmap_size = 0")
            connection.execSQL("PRAGMA temp_store = FILE")
            return connection
        } catch (e: Throwable) {
            try {
                connection.close()
            } catch (closeFailure: Throwable) {
                if (closeFailure !== e) e.addSuppressed(closeFailure)
            }
            throw e
        }
    }

    companion object {
        /** 2 MiB page cache per connection. */
        const val PAGE_CACHE_KIB: Int = 2_000
    }
}
