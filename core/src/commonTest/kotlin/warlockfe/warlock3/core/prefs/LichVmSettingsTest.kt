package warlockfe.warlock3.core.prefs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LichVmSettingsTest {
    @Test
    fun defaultsAreNotConfigured() {
        assertFalse(LichVmSettings().isConfigured)
    }

    @Test
    fun urlWithoutTokenIsNotConfigured() {
        assertFalse(LichVmSettings(baseUrl = "https://lich.example.com").isConfigured)
    }

    @Test
    fun tokenWithoutUrlIsNotConfigured() {
        assertFalse(LichVmSettings(controlToken = "test-token").isConfigured)
    }

    @Test
    fun whitespaceTokenIsNotConfigured() {
        assertFalse(LichVmSettings(baseUrl = "https://lich.example.com", controlToken = "   ").isConfigured)
    }

    @Test
    fun configuredSettingsAreRecognized() {
        assertTrue(
            LichVmSettings(
                baseUrl = "https://lich.example.com",
                controlToken = "test-token",
            ).isConfigured,
        )
    }

    @Test
    fun stringRepresentationDoesNotExposeCredentials() {
        val secret = "sensitive-test-token"
        val url = "https://private.example.com"
        val settings = LichVmSettings(baseUrl = url, controlToken = secret)
        assertFalse(settings.toString().contains(secret))
        assertFalse(settings.toString().contains(url))
    }

    @Test
    fun normalizesTrailingSlashesAndPreservesPathPrefix() {
        assertEquals(
            "https://lich.example.com",
            normalizeLichVmBaseUrl("https://lich.example.com/").getOrThrow(),
        )
        assertEquals(
            "https://lich.example.com/api/v1",
            normalizeLichVmBaseUrl("https://lich.example.com/api/v1/").getOrThrow(),
        )
    }

    @Test
    fun preservesExplicitPort() {
        assertEquals(
            "https://lich.example.com:8443/api",
            normalizeLichVmBaseUrl("https://lich.example.com:8443/api/").getOrThrow(),
        )
    }

    @Test
    fun acceptsLoopbackHttpForLocalDevelopment() {
        assertEquals(
            "http://127.0.0.1:8080",
            normalizeLichVmBaseUrl("http://127.0.0.1:8080/").getOrThrow(),
        )
        assertEquals(
            "http://localhost:3000/base",
            normalizeLichVmBaseUrl("http://localhost:3000/base").getOrThrow(),
        )
    }

    @Test
    fun rejectsNonHttpsRemoteUrls() {
        assertTrue(normalizeLichVmBaseUrl("http://lich.example.com").isFailure)
        assertTrue(normalizeLichVmBaseUrl("ftp://lich.example.com").isFailure)
        assertTrue(normalizeLichVmBaseUrl("lich.example.com").isFailure)
        assertTrue(normalizeLichVmBaseUrl("not a url").isFailure)
    }

    @Test
    fun rejectsEmbeddedCredentialsQueryAndFragment() {
        assertTrue(normalizeLichVmBaseUrl("https://user:pass@lich.example.com").isFailure)
        assertTrue(normalizeLichVmBaseUrl("https://user@lich.example.com").isFailure)
        assertTrue(normalizeLichVmBaseUrl("https://lich.example.com/?a=1").isFailure)
        assertTrue(normalizeLichVmBaseUrl("https://lich.example.com/#frag").isFailure)
    }

    @Test
    fun rejectsUrlWithoutHost() {
        assertTrue(normalizeLichVmBaseUrl("https://").isFailure)
        assertTrue(normalizeLichVmBaseUrl("https:///path").isFailure)
        assertTrue(normalizeLichVmBaseUrl("https://:8443").isFailure)
        assertTrue(normalizeLichVmBaseUrl("http://:8080").isFailure)
        assertTrue(normalizeLichVmBaseUrl("https://:8443/api").isFailure)
        assertTrue(normalizeLichVmBaseUrl("https://[]:8443").isFailure)
        assertTrue(normalizeLichVmBaseUrl("https://user@:8443").isFailure)
    }

    @Test
    fun validateSettingsNormalizesAndTrims() {
        val validated =
            validateLichVmSettings(
                LichVmSettings(baseUrl = " https://lich.example.com/ ", controlToken = "  token  "),
            ).getOrThrow()
        assertEquals("https://lich.example.com", validated.baseUrl)
        assertEquals("token", validated.controlToken)
    }

    @Test
    fun validateSettingsPreservesUploadSettingsAndNormalizesBlankPaths() {
        val validated =
            validateLichVmSettings(
                LichVmSettings(
                    baseUrl = "https://lich.example.com",
                    controlToken = "token",
                    uploadScripts = true,
                    uploadDatabase = true,
                    scriptsDirectoryOverride = "  /local/scripts  ",
                    databasePathOverride = "   ",
                ),
            ).getOrThrow()

        assertTrue(validated.uploadScripts)
        assertTrue(validated.uploadDatabase)
        assertEquals("/local/scripts", validated.scriptsDirectoryOverride)
        assertEquals(null, validated.databasePathOverride)
    }

    @Test
    fun validateSettingsTrimsAndRedactsLocalLogsDirectory() {
        val validated =
            validateLichVmSettings(
                LichVmSettings(
                    baseUrl = "https://lich.example.com",
                    controlToken = "token",
                    lichLogsDir = "  /local/lich/logs  ",
                ),
            ).getOrThrow()
        assertEquals("/local/lich/logs", validated.lichLogsDir)
        assertFalse(validated.toString().contains("/local/lich/logs"))

        val cleared =
            validateLichVmSettings(
                LichVmSettings(lichLogsDir = "   "),
            ).getOrThrow()
        assertEquals("", cleared.lichLogsDir)
    }

    @Test
    fun validateSettingsRejectsSchemeUrisForLocalLogsDirectory() {
        val result =
            validateLichVmSettings(
                LichVmSettings(
                    baseUrl = "https://lich.example.com",
                    controlToken = "token",
                    lichLogsDir = "content://com.android.externalstorage.documents/tree/primary%3ALich",
                ),
            )
        assertTrue(result.isFailure)
    }

    @Test
    fun validateSettingsAllowsClearingBothValues() {
        val validated = validateLichVmSettings(LichVmSettings()).getOrThrow()
        assertEquals("", validated.baseUrl)
        assertEquals("", validated.controlToken)
        assertFalse(validated.isConfigured)
    }

    @Test
    fun validateSettingsRejectsMalformedUrl() {
        assertTrue(
            validateLichVmSettings(LichVmSettings(baseUrl = "not-a-url", controlToken = "token")).isFailure,
        )
    }

    @Test
    fun deploymentOriginIgnoresPath() {
        assertEquals(
            deploymentOriginOrNull("https://lich.example.com/a"),
            deploymentOriginOrNull("https://lich.example.com/b"),
        )
        assertTrue(
            deploymentOriginOrNull("https://one.example.com") !=
                deploymentOriginOrNull("https://two.example.com"),
        )
        assertEquals(null, deploymentOriginOrNull("https://:8443"))
        assertEquals(null, deploymentOriginOrNull("http://:8080"))
    }
}
