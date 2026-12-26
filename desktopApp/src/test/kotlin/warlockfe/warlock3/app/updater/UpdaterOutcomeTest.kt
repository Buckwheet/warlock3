package warlockfe.warlock3.app.updater

import dev.nucleusframework.updater.UpdateResult
import dev.nucleusframework.updater.exception.ChecksumException
import dev.nucleusframework.updater.exception.NetworkException
import dev.nucleusframework.updater.exception.ParseException
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import kotlin.test.Test
import kotlin.test.assertEquals

class UpdaterOutcomeTest {
    @Test
    fun `updater failures classify into normalized categories`() {
        assertEquals("http", updaterErrorCategory(NetworkException("HTTP 404 for https://example.invalid/latest.yml", null)))
        assertEquals("network", updaterErrorCategory(NetworkException("Download failed", ConnectException("refused"))))
        assertEquals("network", updaterErrorCategory(UnknownHostException("updates.invalid")))
        assertEquals("network", updaterErrorCategory(NetworkException("Download failed", null)))
        assertEquals("io", updaterErrorCategory(IOException("disk full")))
        assertEquals("io", updaterErrorCategory(NetworkException("Download failed", FileNotFoundException("/tmp/update.zip"))))
        assertEquals("other", updaterErrorCategory(ParseException("bad yaml")))
        assertEquals("other", updaterErrorCategory(ChecksumException("expected", "actual")))
        assertEquals("other", updaterErrorCategory(null))
    }

    @Test
    fun `a check reports success or the failure category`() {
        val outcomes = mutableListOf<Pair<Boolean, String?>>()
        val onOutcome: (Boolean, String?) -> Unit = { success, errorCategory -> outcomes += success to errorCategory }
        reportUpdaterCheckOutcome(UpdateResult.NotAvailable, onOutcome)
        reportUpdaterCheckOutcome(UpdateResult.Error(NetworkException("HTTP 503 for https://example.invalid", null)), onOutcome)
        assertEquals(listOf(true to null, false to "http"), outcomes)
    }
}
