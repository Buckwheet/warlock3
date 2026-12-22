package warlockfe.warlock3.compose.lichvm.fixtures

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * The agent side's wire encoding, kept independent of the production encoder so a production
 * encoding regression cannot be mirrored by the fake server and pass the tests.
 */
internal object FakeAgentWire {
    const val PATH = "/v1/ws"
    const val GAME_CHANNEL = 0
    const val LOG_CHANNEL = 1

    fun parseControl(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    fun type(message: JsonObject): String? = (message["type"] as? JsonPrimitive)?.contentOrNull

    fun requestId(message: JsonObject): String? = (message["request_id"] as? JsonPrimitive)?.contentOrNull

    fun started(requestId: String? = null): String =
        buildJsonObject {
            put("type", "started")
            if (requestId != null) {
                put("request_id", requestId)
            }
        }.toString()

    fun error(message: String): String =
        buildJsonObject {
            put("type", "error")
            put("message", message)
        }.toString()

    fun exit(
        character: String? = null,
        code: Int? = null,
    ): String =
        buildJsonObject {
            put("type", "exit")
            if (character != null) {
                put("character", character)
            }
            if (code != null) {
                put("code", code)
            }
        }.toString()

    fun stopped(
        requestId: String? = null,
        lichDb3Base64: String? = null,
    ): String =
        buildJsonObject {
            put("type", "stopped")
            if (requestId != null) {
                put("request_id", requestId)
            }
            if (lichDb3Base64 != null) {
                put("lich_db3_b64", lichDb3Base64)
            }
        }.toString()

    fun logFile(
        character: Int = 0,
        path: String,
        dataB64: String,
    ): String =
        buildJsonObject {
            put("type", "log_file")
            put("character", character)
            put("path", path)
            put("data_b64", dataB64)
        }.toString()

    fun binary(
        channel: Int,
        payload: ByteArray,
    ): ByteArray {
        require(channel in 0..255) {
            "Channel must fit in one byte: $channel"
        }
        return byteArrayOf(channel.toByte()) + payload
    }

    fun log(message: String): ByteArray = binary(LOG_CHANNEL, message.encodeToByteArray())

    fun decodeBinary(bytes: ByteArray): ReceivedBinary {
        require(bytes.isNotEmpty()) {
            "Binary message is missing its channel"
        }
        return ReceivedBinary(
            channel = bytes.first().toInt() and 0xff,
            payload = bytes.copyOfRange(1, bytes.size),
        )
    }
}
