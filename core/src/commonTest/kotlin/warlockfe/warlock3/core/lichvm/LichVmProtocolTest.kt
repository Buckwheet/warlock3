package warlockfe.warlock3.core.lichvm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class LichVmProtocolTest {
    @Test
    fun startRequestHasExpectedWireShape() {
        val request = startRequest()

        val actual =
            Json.parseToJsonElement(
                LichVmProtocol.encodeStart(request),
            )

        val expected =
            Json.parseToJsonElement(
                """
                {
                  "type": "start",
                  "request_id": "request-1",
                  "characters": [
                    {
                      "name": "Aether",
                      "game_code": "GS3",
                      "frontend": "stormfront",
                      "sal": [
                        "GAME=STORM",
                        "GAMECODE=GS3",
                        "GAMEHOST=example.invalid",
                        "GAMEPORT=10024",
                        "KEY=test-key"
                      ]
                    }
                  ]
                }
                """.trimIndent(),
            )

        assertEquals(expected, actual)
    }

    @Test
    fun absentOptionalPayloadsAreOmitted() {
        val json =
            Json
                .parseToJsonElement(
                    LichVmProtocol.encodeStart(startRequest()),
                ).jsonObject

        assertFalse("scripts_tar_gz_b64" in json)
        assertFalse("lich_db3_b64" in json)
    }

    @Test
    fun optionalPayloadsUseProtocolFieldNames() {
        val request =
            LichVmStartRequest(
                requestId = "request-1",
                characters = startRequest().characters,
                scriptsTarGzBase64 = "YWJj",
                lichDb3Base64 = "ZGVm",
            )

        val json =
            Json
                .parseToJsonElement(
                    LichVmProtocol.encodeStart(request),
                ).jsonObject

        assertEquals(
            Json.parseToJsonElement(""""YWJj""""),
            json["scripts_tar_gz_b64"],
        )
        assertEquals(
            Json.parseToJsonElement(""""ZGVm""""),
            json["lich_db3_b64"],
        )
    }

    @Test
    fun startedAllowsAdditionalProperties() {
        val result =
            LichVmProtocol.decodeControl(
                """
                {
                  "type": "started",
                  "request_id": "request-1",
                  "additional_property": true
                }
                """.trimIndent(),
            )

        val started = assertIs<LichVmControl.Started>(result)

        assertEquals("request-1", started.requestId)
    }

    @Test
    fun errorPreservesAgentMessage() {
        val result =
            LichVmProtocol.decodeControl(
                """{"type":"error","message":"Invalid SAL"}""",
            )

        val error = assertIs<LichVmControl.Error>(result)

        assertEquals("Invalid SAL", error.message)
    }

    @Test
    fun exitDecodesCharacterIndexAndCode() {
        val result =
            LichVmProtocol.decodeControl(
                """{"type":"exit","character":1,"code":1}""",
            )

        val exit = assertIs<LichVmControl.Exit>(result)

        assertEquals(1, exit.character)
        assertEquals(1, exit.code)
    }

    @Test
    fun startedDecodesCharacterList() {
        val result =
            LichVmProtocol.decodeControl(
                """{"type":"started","request_id":"request-1","characters":[{"index":0,"name":"Aether","game_code":"GS3"},{"index":1,"name":"Beryl","game_code":"GS3"}]}""",
            )

        val started = assertIs<LichVmControl.Started>(result)

        assertEquals("request-1", started.requestId)
        assertEquals(listOf(0, 1), started.characters.map { it.index })
        assertEquals(listOf("Aether", "Beryl"), started.characters.map { it.name })
    }

    @Test
    fun gameFramePreservesNonUtf8Bytes() {
        val payload =
            byteArrayOf(
                0x41,
                0x92.toByte(),
                0x42,
                0x0a,
            )

        val frame = LichVmProtocol.encodeGame(payload)

        assertContentEquals(
            byteArrayOf(0) + payload,
            frame,
        )

        val decoded =
            assertNotNull(
                LichVmProtocol.decodeBinary(frame),
            )

        assertEquals(LichVmChannel.GAME, decoded.channel)
        assertContentEquals(payload, decoded.payload)
    }

    @Test
    fun logFrameIsNotGameData() {
        val decoded =
            assertNotNull(
                LichVmProtocol.decodeBinary(
                    byteArrayOf(1) + "Starting".encodeToByteArray(),
                ),
            )

        assertEquals(LichVmChannel.LOG, decoded.channel)
        assertEquals("Starting", decoded.payload.decodeToString())
    }

    @Test
    fun secondCharacterChannelsDecodeByIndexAndKind() {
        val game = assertNotNull(LichVmProtocol.decodeBinary(byteArrayOf(2, 65, 66)))
        assertEquals(LichVmChannel(1, LichVmChannelKind.GAME), game.channel)
        assertContentEquals(byteArrayOf(65, 66), game.payload)

        val log = assertNotNull(LichVmProtocol.decodeBinary(byteArrayOf(3, 65, 66)))
        assertEquals(LichVmChannel(1, LichVmChannelKind.LOG), log.channel)
    }

    @Test
    fun outOfRangeChannelsAreNotGameData() {
        assertNull(LichVmProtocol.decodeBinary(byteArrayOf(24, 65, 66)))
        assertNull(LichVmProtocol.decodeBinary(byteArrayOf(25, 65, 66)))
        assertNull(LichVmProtocol.decodeBinary(byteArrayOf(255.toByte(), 65, 66)))
        assertNull(LichVmProtocol.decodeBinary(byteArrayOf()))
    }

    @Test
    fun stopHasExactWireShape() {
        assertEquals(
            """{"type":"stop"}""",
            LichVmProtocol.STOP,
        )
        assertEquals(
            """{"type":"stop","request_id":"request-1"}""",
            LichVmProtocol.encodeStop("request-1"),
        )
    }

    @Test
    fun stoppedDecodesOptionalDatabasePayload() {
        val result =
            LichVmProtocol.decodeControl(
                """{"type":"stopped","request_id":"request-1","lich_db3_b64":"U1FMaXRlIGZvcm1hdCAzAA=="}""",
            )

        val stopped = assertIs<LichVmControl.Stopped>(result)

        assertEquals("request-1", stopped.requestId)
        assertEquals("U1FMaXRlIGZvcm1hdCAzAA==", stopped.lichDb3Base64)
        assertFalse(stopped.toString().contains("U1FMaXRlIGZvcm1hdCAzAA=="))
    }

    @Test
    fun stoppedWithoutOptionalFieldsDecodes() {
        val result =
            LichVmProtocol.decodeControl(
                """{"type":"stopped"}""",
            )

        val stopped = assertIs<LichVmControl.Stopped>(result)

        assertNull(stopped.requestId)
        assertNull(stopped.lichDb3Base64)
    }

    @Test
    fun stoppedWithOmittedDatabasePayloadDecodesNull() {
        val result =
            LichVmProtocol.decodeControl(
                """{"type":"stopped","request_id":"request-2"}""",
            )

        val stopped = assertIs<LichVmControl.Stopped>(result)

        assertEquals("request-2", stopped.requestId)
        assertNull(stopped.lichDb3Base64)
    }

    @Test
    fun logFileDecodesCharacterPathAndPayload() {
        val result =
            LichVmProtocol.decodeControl(
                """{"type":"log_file","character":0,"path":"GS3-Aether/2026/12/2026-12-22_06-15-00.xml","data_b64":"PHJvb3QvPg=="}""",
            )

        val logFile = assertIs<LichVmControl.LogFile>(result)

        assertEquals(0, logFile.character)
        assertEquals("GS3-Aether/2026/12/2026-12-22_06-15-00.xml", logFile.path)
        assertEquals("PHJvb3QvPg==", logFile.dataB64)
        assertFalse(logFile.toString().contains("PHJvb3QvPg=="))
    }

    @Test
    fun logFileToleratesMissingOptionalFields() {
        val result =
            LichVmProtocol.decodeControl(
                """{"type":"log_file","path":"GS3-Aether/2026/12/2026-12-22.log"}""",
            )

        val logFile = assertIs<LichVmControl.LogFile>(result)

        assertEquals(0, logFile.character)
        assertEquals("GS3-Aether/2026/12/2026-12-22.log", logFile.path)
        assertEquals("", logFile.dataB64)
    }

    @Test
    fun multipleCharactersEncodeInOrder() {
        val character = startRequest().characters.single()
        val second = LichVmCharacter(name = "Beryl", gameCode = character.gameCode, sal = character.sal)
        val request =
            LichVmStartRequest(
                requestId = "request-1",
                characters = listOf(character, second),
            )

        val json = Json.parseToJsonElement(LichVmProtocol.encodeStart(request)).jsonObject
        val encodedCharacters = json.getValue("characters").jsonArray
        val names =
            encodedCharacters.map {
                it.jsonObject
                    .getValue("name")
                    .jsonPrimitive
                    .content
            }
        assertEquals(listOf("Aether", "Beryl"), names)
    }

    @Test
    fun moreThanTwelveCharactersAreRejected() {
        val character = startRequest().characters.single()

        assertFailsWith<IllegalArgumentException> {
            LichVmStartRequest(
                requestId = "request-1",
                characters =
                    List(13) {
                        LichVmCharacter(name = "Char$it", gameCode = character.gameCode, sal = character.sal)
                    },
            )
        }
    }

    @Test
    fun requestToStringDoesNotExposeSalKeyOrUploadPayloads() {
        val request =
            LichVmStartRequest(
                requestId = "request-1",
                characters = startRequest().characters,
                scriptsTarGzBase64 = "sensitive-script-payload",
                lichDb3Base64 = "sensitive-database-payload",
            )

        assertFalse(request.toString().contains("test-key"))
        assertFalse(request.toString().contains("sensitive-script-payload"))
        assertFalse(request.toString().contains("sensitive-database-payload"))
        assertFalse(
            request.characters
                .single()
                .toString()
                .contains("test-key"),
        )
    }

    private fun startRequest() =
        LichVmStartRequest(
            requestId = "request-1",
            characters =
                listOf(
                    LichVmCharacter(
                        name = "Aether",
                        gameCode = "GS3",
                        sal =
                            listOf(
                                "GAME=STORM",
                                "GAMECODE=GS3",
                                "GAMEHOST=example.invalid",
                                "GAMEPORT=10024",
                                "KEY=test-key",
                            ),
                    ),
                ),
        )
}
