package warlockfe.warlock3.core.sge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SimuGameCredentialsTest {
    private val properties =
        linkedMapOf(
            "GAMEHOST" to "gs3.example.test",
            "GAMEPORT" to "4900",
            "KEY" to "test-session-secret",
            "GAME" to "STORM",
            "GAMECODE" to "GS3",
        )

    @Test
    fun createsCredentialsWithCompleteSalData() {
        val credentials =
            assertNotNull(
                SimuGameCredentials.fromSgeProperties(properties),
            )

        assertEquals("gs3.example.test", credentials.host)
        assertEquals(4900, credentials.port)
        assertEquals("test-session-secret", credentials.key)

        assertEquals(
            listOf(
                "GAMEHOST=gs3.example.test",
                "GAMEPORT=4900",
                "KEY=test-session-secret",
                "GAME=STORM",
                "GAMECODE=GS3",
            ),
            credentials.salLines,
        )
    }

    @Test
    fun preservesOptionalProperties() {
        val input =
            properties +
                mapOf(
                    "CHARACTER" to "Example",
                    "CUSTOM_OPTION" to "some=value",
                    "EMPTY_OPTION" to "",
                )

        val credentials =
            assertNotNull(
                SimuGameCredentials.fromSgeProperties(input),
            )

        assertEquals(8, credentials.salLines.size)
        assertTrue("CHARACTER=Example" in credentials.salLines)
        assertTrue("CUSTOM_OPTION=some=value" in credentials.salLines)
        assertTrue("EMPTY_OPTION=" in credentials.salLines)
    }

    @Test
    fun preservesEqualsSignsInSessionKey() {
        val input = properties + ("KEY" to "abc=def==")

        val credentials =
            assertNotNull(
                SimuGameCredentials.fromSgeProperties(input),
            )

        assertEquals("abc=def==", credentials.key)
        assertTrue("KEY=abc=def==" in credentials.salLines)
    }

    @Test
    fun existingConstructorRemainsUsable() {
        val credentials =
            SimuGameCredentials(
                "gs3.example.test",
                4900,
                "legacy-key",
            )

        assertEquals("gs3.example.test", credentials.host)
        assertEquals(4900, credentials.port)
        assertEquals("legacy-key", credentials.key)
        assertTrue(credentials.salLines.isEmpty())
    }

    @Test
    fun rejectsMissingRequiredProperties() {
        for (name in properties.keys) {
            assertNull(
                SimuGameCredentials.fromSgeProperties(properties - name),
                "Expected missing $name to be rejected",
            )
        }
    }

    @Test
    fun rejectsBlankHostAndKey() {
        for (name in listOf("GAMEHOST", "KEY")) {
            for (value in listOf("", "   ")) {
                assertNull(
                    SimuGameCredentials.fromSgeProperties(
                        properties + (name to value),
                    ),
                )
            }
        }
    }

    @Test
    fun rejectsInvalidGameCodes() {
        val invalid =
            listOf(
                "",
                "G",
                "gs3",
                "GS-3",
                "GS_3",
                "ABCDEFGHI",
                " GS3",
            )

        for (value in invalid) {
            assertNull(
                SimuGameCredentials.fromSgeProperties(
                    properties + ("GAMECODE" to value),
                ),
            )
        }
    }

    @Test
    fun rejectsInvalidGames() {
        val invalid =
            listOf(
                "",
                "A",
                "storm",
                "STORM!",
                "STORM GAME",
                "A".repeat(17),
            )

        for (value in invalid) {
            assertNull(
                SimuGameCredentials.fromSgeProperties(
                    properties + ("GAME" to value),
                ),
            )
        }
    }

    @Test
    fun acceptsGameIdentifierBoundaries() {
        for (length in listOf(2, 16)) {
            assertNotNull(
                SimuGameCredentials.fromSgeProperties(
                    properties + ("GAME" to "A".repeat(length)),
                ),
            )
        }

        for (length in listOf(2, 8)) {
            assertNotNull(
                SimuGameCredentials.fromSgeProperties(
                    properties + ("GAMECODE" to "B".repeat(length)),
                ),
            )
        }
    }

    @Test
    fun rejectsInvalidPorts() {
        val invalid =
            listOf(
                "",
                "0",
                "-1",
                "65536",
                "999999999999999999999",
                "not-a-port",
                "+4900",
                "4900 ",
                "49.00",
            )

        for (value in invalid) {
            assertNull(
                SimuGameCredentials.fromSgeProperties(
                    properties + ("GAMEPORT" to value),
                ),
            )
        }
    }

    @Test
    fun acceptsPortBoundaries() {
        for (port in listOf(1, 65535)) {
            val credentials =
                assertNotNull(
                    SimuGameCredentials.fromSgeProperties(
                        properties + ("GAMEPORT" to port.toString()),
                    ),
                )

            assertEquals(port, credentials.port)
        }
    }

    @Test
    fun rejectsInvalidPropertyNames() {
        val invalid =
            listOf(
                "",
                "lowercase",
                "MixedCase",
                "1INVALID",
                "_INVALID",
                "BAD-NAME",
                "BAD NAME",
                "BAD=NAME",
                "A".repeat(33),
            )

        for (name in invalid) {
            assertNull(
                SimuGameCredentials.fromSgeProperties(
                    properties + (name to "value"),
                ),
            )
        }
    }

    @Test
    fun acceptsValidPropertyNameBoundaries() {
        val input =
            properties +
                mapOf(
                    "A" to "one",
                    "A".repeat(32) to "two",
                    "OPTION_123" to "three",
                )

        assertNotNull(
            SimuGameCredentials.fromSgeProperties(input),
        )
    }

    @Test
    fun rejectsControlCharactersInAllValues() {
        val names = properties.keys + "EXTRA"

        for (name in names) {
            for (character in listOf('\r', '\n', '\u0000')) {
                val value = "before${character}after"

                assertNull(
                    SimuGameCredentials.fromSgeProperties(
                        properties + (name to value),
                    ),
                    "Expected control character rejection in $name",
                )
            }
        }
    }

    @Test
    fun acceptsExactly64Properties() {
        val input = properties.toMutableMap()

        repeat(59) { index ->
            input["EXTRA_$index"] = "value"
        }

        val credentials =
            assertNotNull(
                SimuGameCredentials.fromSgeProperties(input),
            )

        assertEquals(64, credentials.salLines.size)
    }

    @Test
    fun rejectsMoreThan64Properties() {
        val input = properties.toMutableMap()

        repeat(60) { index ->
            input["EXTRA_$index"] = "value"
        }

        assertNull(
            SimuGameCredentials.fromSgeProperties(input),
        )
    }

    @Test
    fun snapshotsProperties() {
        val input = properties.toMutableMap()

        val credentials =
            assertNotNull(
                SimuGameCredentials.fromSgeProperties(input),
            )

        input.clear()

        assertEquals(5, credentials.salLines.size)
        assertTrue("GAME=STORM" in credentials.salLines)
        assertTrue("GAMECODE=GS3" in credentials.salLines)
    }

    @Test
    fun toStringNeverRevealsSessionKeyOrSalValues() {
        val input = properties + ("EXTRA" to "private-extra-value")

        val credentials =
            assertNotNull(
                SimuGameCredentials.fromSgeProperties(input),
            )

        val output = credentials.toString()

        assertFalse(output.contains("test-session-secret"))
        assertFalse(output.contains("private-extra-value"))
        assertTrue(output.contains("<redacted>"))
    }

    @Test
    fun legacyCredentialsToStringDoesNotRevealSessionKey() {
        val credentials =
            SimuGameCredentials(
                host = "gs3.example.test",
                port = 4900,
                key = "legacy-session-secret",
            )

        assertFalse(credentials.toString().contains("legacy-session-secret"))
    }
}
