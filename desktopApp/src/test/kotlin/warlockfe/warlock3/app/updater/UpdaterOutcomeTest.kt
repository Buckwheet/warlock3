package warlockfe.warlock3.app.updater

import dev.nucleusframework.updater.DownloadProgress
import dev.nucleusframework.updater.UpdateFile
import dev.nucleusframework.updater.UpdateInfo
import dev.nucleusframework.updater.exception.ChecksumException
import dev.nucleusframework.updater.exception.NetworkException
import dev.nucleusframework.updater.exception.ParseException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import kotlin.test.Test
import kotlin.test.assertEquals

class UpdaterOutcomeTest {
    private val info = UpdateInfo("2", "", emptyList(), UpdateFile("u", "", 0, fileName = "f"))

    @Test
    fun `updater failures classify into normalized categories`() {
        listOf(
            NetworkException("HTTP 404", null) to "http",
            NetworkException("HTTP 503 for https://example.invalid", null) to "http",
            NetworkException("GitHub latest release lookup failed for Buckwheet/warlock3: HTTP 503", null) to "http",
            NetworkException("GitHub releases feed failed for Buckwheet/warlock3: HTTP 503", null) to "http",
            NetworkException("Download failed", ConnectException("refused")) to "network",
            UnknownHostException("updates.invalid") to "network",
            NetworkException("Download failed", null) to "network",
            IOException("disk full") to "io",
            NetworkException("Download failed", FileNotFoundException("/tmp/update.zip")) to "io",
            ParseException("bad yaml") to "other",
            ChecksumException("expected", "actual") to "other",
            null to "other",
        ).forEach { (error, category) -> assertEquals(category, updaterErrorCategory(error)) }
    }

    @Test
    fun `success is reported and flushed before restart and failures report their category`() =
        runBlocking {
            val order = mutableListOf<String>()
            val installer = File("warlock-update.zip")
            downloadAndInstallUpdate(
                info,
                download = { flowOf(DownloadProgress(1, 100, 100.0, installer, false)) },
                installAndRestart = { file ->
                    assertEquals(installer, file)
                    assertEquals(listOf("success", "flush"), order)
                    order += "restart"
                },
                onProgress = {},
                onOutcome = { success, category -> order += if (success && category == null) "success" else "error" },
                onBeforeRestart = { order += "flush" },
            )
            assertEquals(listOf("success", "flush", "restart"), order)

            val outcomes = mutableListOf<Pair<Boolean, String?>>()
            var restarts = 0
            downloadAndInstallUpdate(
                info,
                download = { flow { throw IOException("disk full") } },
                installAndRestart = { restarts++ },
                onProgress = {},
                onOutcome = { success, category -> outcomes += success to category },
                onBeforeRestart = { restarts++ },
            )
            assertEquals(listOf<Pair<Boolean, String?>>(false to "io"), outcomes)
            assertEquals(0, restarts)
        }
}
