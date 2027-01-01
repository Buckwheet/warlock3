@file:OptIn(ExperimentalSerializationApi::class)

package warlockfe.warlock3.core.lichvm

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

@Serializable
class LichVmStartRequest(
    @SerialName("request_id")
    val requestId: String,
    val characters: List<LichVmCharacter>,
    @SerialName("scripts_tar_gz_b64")
    val scriptsTarGzBase64: String? = null,
    @SerialName("lich_db3_b64")
    val lichDb3Base64: String? = null,
) {
    val type: String = "start"

    init {
        require(requestId.isNotBlank()) {
            "A request ID is required"
        }
        require(characters.size in 1..LichVmChannel.MAX_CHARACTERS) {
            "Between 1 and ${LichVmChannel.MAX_CHARACTERS} characters are supported"
        }
    }
}

@Serializable
class LichVmCharacter(
    val name: String,
    @SerialName("game_code")
    val gameCode: String,
    val frontend: String = "stormfront",
    val sal: List<String>,
)

@Serializable
data class LichVmStartedCharacter(
    val index: Int = 0,
    val name: String? = null,
    @SerialName("game_code")
    val gameCode: String? = null,
)

@Serializable
internal class LichVmControlMessage(
    val type: String,
    @SerialName("request_id")
    val requestId: String? = null,
    val message: String? = null,
    // `exit` and `log_file` both carry the 0-based character index.
    val character: JsonElement? = null,
    val code: Int? = null,
    val characters: List<LichVmStartedCharacter>? = null,
    @SerialName("lich_db3_b64")
    val lichDb3Base64: String? = null,
    val path: String? = null,
    @SerialName("data_b64")
    val dataB64: String? = null,
)

sealed interface LichVmControl {
    data class Started(
        val requestId: String?,
        val characters: List<LichVmStartedCharacter> = emptyList(),
    ) : LichVmControl

    class Error(
        val message: String,
    ) : LichVmControl

    data class Exit(
        val character: Int?,
        val code: Int?,
    ) : LichVmControl

    /** The agent stopped the session; [lichDb3Base64] is optional and must never be logged. */
    data class Stopped(
        val requestId: String?,
        val lichDb3Base64: String?,
    ) : LichVmControl {
        override fun toString(): String = "Stopped(requestId=$requestId, hasLichDb3=${lichDb3Base64 != null})"
    }

    /** One raw chunk appended to a Lich log file on the remote agent. */
    data class LogFile(
        val character: Int,
        val path: String,
        val dataB64: String,
    ) : LichVmControl {
        override fun toString(): String = "LogFile(character=$character, path=$path, dataB64Length=${dataB64.length})"
    }

    data object Unknown : LichVmControl
}

enum class LichVmChannelKind(
    val offset: Int,
) {
    GAME(0),
    LOG(1),
}

/** One binary channel: character [character] (0-based) and whether it carries game or log bytes. */
data class LichVmChannel(
    val character: Int,
    val kind: LichVmChannelKind,
) {
    init {
        require(character in 0 until MAX_CHARACTERS) { "Character index out of range" }
    }

    val id: Int get() = character * CHANNELS_PER_CHARACTER + kind.offset

    companion object {
        const val MAX_CHARACTERS = 12
        const val CHANNELS_PER_CHARACTER = 2

        // Character 0 aliases for single-character callers.
        val GAME = LichVmChannel(0, LichVmChannelKind.GAME)
        val LOG = LichVmChannel(0, LichVmChannelKind.LOG)

        fun fromId(id: Int): LichVmChannel? {
            if (id < 0 || id >= MAX_CHARACTERS * CHANNELS_PER_CHARACTER) return null
            val kind = LichVmChannelKind.entries.getOrNull(id % CHANNELS_PER_CHARACTER) ?: return null
            return LichVmChannel(id / CHANNELS_PER_CHARACTER, kind)
        }
    }
}

class LichVmBinaryMessage(
    val channel: LichVmChannel,
    val payload: ByteArray,
)

object LichVmProtocol {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }

    const val STOP: String = """{"type":"stop"}"""

    fun encodeStop(requestId: String): String {
        require(requestId.isNotBlank()) { "A request ID is required" }
        return """{"type":"stop","request_id":${quoted(requestId)}}"""
    }

    fun encodeStart(request: LichVmStartRequest): String = encodeStartBytes(request).decodeToString()

    /** Serializes the start frame directly to UTF-8 bytes to avoid a second copy of large uploads. */
    fun encodeStartBytes(request: LichVmStartRequest): ByteArray {
        val scripts = request.scriptsTarGzBase64
        val database = request.lichDb3Base64
        val prefix =
            buildString {
                append("{\"request_id\":").append(quoted(request.requestId))
                append(",\"characters\":[")
                request.characters.forEachIndexed { index, character ->
                    if (index > 0) append(',')
                    append("{\"name\":").append(quoted(character.name))
                    append(",\"game_code\":").append(quoted(character.gameCode))
                    append(",\"frontend\":").append(quoted(character.frontend))
                    append(",\"sal\":[")
                    character.sal.forEachIndexed { salIndex, entry ->
                        if (salIndex > 0) append(',')
                        append(quoted(entry))
                    }
                    append("]}")
                }
                append(']')
                if (scripts != null) append(",\"scripts_tar_gz_b64\":\"")
            }
        val middle = (if (scripts != null) "\"" else "") + (if (database != null) ",\"lich_db3_b64\":\"" else "")
        val suffix = (if (database != null) "\"" else "") + ",\"type\":\"start\"}"
        val prefixBytes = prefix.encodeToByteArray()
        val middleBytes = middle.encodeToByteArray()
        val suffixBytes = suffix.encodeToByteArray()
        val output =
            ByteArray(
                prefixBytes.size + (scripts?.length ?: 0) + middleBytes.size + (database?.length ?: 0) + suffixBytes.size,
            )
        prefixBytes.copyInto(output)
        var offset = prefixBytes.size
        if (scripts != null) offset = output.writeAscii(offset, scripts)
        middleBytes.copyInto(output, offset)
        offset += middleBytes.size
        if (database != null) offset = output.writeAscii(offset, database)
        suffixBytes.copyInto(output, offset)
        return output
    }

    private fun quoted(value: String): String = json.encodeToString(JsonPrimitive(value))

    private fun ByteArray.writeAscii(
        offset: Int,
        value: String,
    ): Int {
        for (index in value.indices) this[offset + index] = value[index].code.toByte()
        return offset + value.length
    }

    fun decodeControl(text: String): LichVmControl {
        val message = json.decodeFromString<LichVmControlMessage>(text)

        return when (message.type) {
            "started" -> {
                LichVmControl.Started(
                    requestId = message.requestId,
                    characters = message.characters.orEmpty(),
                )
            }

            "error" -> {
                LichVmControl.Error(
                    message.message ?: "Lich MicroVM agent error",
                )
            }

            "exit" -> {
                LichVmControl.Exit(
                    character = (message.character as? JsonPrimitive)?.intOrNull,
                    code = message.code,
                )
            }

            "stopped" -> {
                LichVmControl.Stopped(
                    requestId = message.requestId,
                    lichDb3Base64 = message.lichDb3Base64,
                )
            }

            "log_file" -> {
                LichVmControl.LogFile(
                    character = (message.character as? JsonPrimitive)?.intOrNull ?: 0,
                    path = message.path.orEmpty(),
                    dataB64 = message.dataB64.orEmpty(),
                )
            }

            else -> {
                LichVmControl.Unknown
            }
        }
    }

    fun decodeBinary(bytes: ByteArray): LichVmBinaryMessage? {
        if (bytes.isEmpty()) {
            return null
        }

        val channel = LichVmChannel.fromId(bytes[0].toInt() and 0xff) ?: return null

        return LichVmBinaryMessage(
            channel = channel,
            payload = bytes.copyOfRange(1, bytes.size),
        )
    }

    fun encodeGame(payload: ByteArray): ByteArray = encodeGame(0, payload)

    fun encodeGame(
        character: Int,
        payload: ByteArray,
    ): ByteArray = encodeGame(LichVmChannel(character, LichVmChannelKind.GAME), payload)

    fun encodeGame(
        channel: LichVmChannel,
        payload: ByteArray,
    ): ByteArray {
        require(channel.kind == LichVmChannelKind.GAME) { "Only game channels accept client input" }
        return ByteArray(payload.size + 1).also { frame ->
            frame[0] = channel.id.toByte()
            payload.copyInto(frame, destinationOffset = 1)
        }
    }
}
