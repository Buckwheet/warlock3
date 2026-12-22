package warlockfe.warlock3.core.lichvm

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import warlockfe.warlock3.core.prefs.LichVmSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LichVmStartUploadsTest {
    private fun character() =
        LichVmCharacter(
            name = "Aether",
            gameCode = "GS3",
            sal = listOf("GAME=GS3", "KEY=test-key"),
        )

    private fun startJson(
        scripts: String? = null,
        database: String? = null,
    ) = LichVmProtocol
        .encodeStart(
            LichVmStartRequest(
                requestId = "request-1",
                characters = listOf(character()),
                scriptsTarGzBase64 = scripts,
                lichDb3Base64 = database,
            ),
        ).let {
            kotlinx.serialization.json.Json
                .parseToJsonElement(it)
                .jsonObject
        }

    @Test
    fun startOmitsBothUploadFieldsByDefault() {
        val json = startJson()

        assertFalse("scripts_tar_gz_b64" in json)
        assertFalse("lich_db3_b64" in json)
    }

    @Test
    fun startIncludesScriptsIndependently() {
        val json = startJson(scripts = "YWJj")

        assertEquals("YWJj", json.getValue("scripts_tar_gz_b64").jsonPrimitive.content)
        assertFalse("lich_db3_b64" in json)
    }

    @Test
    fun startIncludesDatabaseIndependently() {
        val json = startJson(database = "ZGVm")

        assertEquals("ZGVm", json.getValue("lich_db3_b64").jsonPrimitive.content)
        assertFalse("scripts_tar_gz_b64" in json)
    }

    @Test
    fun startIncludesBothUploadFields() {
        val json = startJson(scripts = "YWJj", database = "ZGVm")

        assertEquals("YWJj", json.getValue("scripts_tar_gz_b64").jsonPrimitive.content)
        assertEquals("ZGVm", json.getValue("lich_db3_b64").jsonPrimitive.content)
    }

    @Test
    fun uploadStringRepresentationExcludesPayloads() {
        val uploads =
            LichVmUploads(
                scriptsTarGzB64 = "sensitive-script-payload",
                lichDb3B64 = "sensitive-database-payload",
            )

        val description = uploads.toString()

        assertFalse("sensitive-script-payload" in description)
        assertFalse("sensitive-database-payload" in description)
        assertTrue(uploads.hasScripts)
        assertTrue(uploads.hasDatabase)
    }

    @Test
    fun emptyUploadValuesAreTreatedAsAbsent() {
        val uploads = LichVmUploads(scriptsTarGzB64 = "", lichDb3B64 = "")

        assertNull(uploads.scriptsTarGzB64)
        assertNull(uploads.lichDb3B64)
        assertFalse(uploads.hasScripts)
        assertFalse(uploads.hasDatabase)
    }

    @Test
    fun resolverPrefersOverridesAndUsesLichHomeDefaults() {
        val resolved =
            resolveLichVmUploadSettings(
                lichHome = "/opt/lich",
                uploadScripts = true,
                uploadDatabase = true,
                scriptsDirectoryOverride = "/custom/scripts",
                databasePathOverride = null,
            )

        assertEquals("/custom/scripts", resolved.scriptsDirectory)
        assertEquals("/opt/lich/data/lich.db3", resolved.databasePath)
    }

    @Test
    fun resolverLeavesPathsAbsentWithoutHomeOrOverrides() {
        val resolved =
            resolveLichVmUploadSettings(
                lichHome = null,
                uploadScripts = true,
                uploadDatabase = true,
                scriptsDirectoryOverride = "  ",
                databasePathOverride = "",
            )

        assertNull(resolved.scriptsDirectory)
        assertNull(resolved.databasePath)
    }

    @Test
    fun settingsExtensionCarriesTogglesAndOverrides() {
        val resolved =
            LichVmSettings(
                uploadScripts = true,
                uploadDatabase = false,
                scriptsDirectoryOverride = "/tmp/scripts",
                databasePathOverride = "/tmp/lich.db3",
            ).toLichVmUploadSettings()

        assertTrue(resolved.uploadScripts)
        assertFalse(resolved.uploadDatabase)
        assertEquals("/tmp/scripts", resolved.scriptsDirectory)
        assertEquals("/tmp/lich.db3", resolved.databasePath)
    }
}
