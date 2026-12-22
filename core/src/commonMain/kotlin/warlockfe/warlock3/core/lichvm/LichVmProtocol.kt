@file:OptIn(ExperimentalSerializationApi::class)

package warlockfe.warlock3.core.lichvm

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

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
        require(characters.size == 1) {
            "Exactly one character is supported"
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
internal class LichVmControlMessage(
    val type: String,
    @SerialName("request_id")
    val requestId: String? = null,
    val message: String? = null,
    val character: String? = null,
    val code: Int? = null,
)

sealed interface LichVmControl {
    data class Started(
        val requestId: String?,
    ) : LichVmControl

    class Error(
        val message: String,
    ) : LichVmControl

    data class Exit(
        val character: String?,
        val code: Int?,
    ) : LichVmControl

    data object Unknown : LichVmControl
}

enum class LichVmChannel(
    val id: Int,
) {
    GAME(0),
    LOG(1),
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

    fun encodeStart(request: LichVmStartRequest): String = json.encodeToString(request)

    fun decodeControl(text: String): LichVmControl {
        val message = json.decodeFromString<LichVmControlMessage>(text)

        return when (message.type) {
            "started" -> {
                LichVmControl.Started(message.requestId)
            }

            "error" -> {
                LichVmControl.Error(
                    message.message ?: "Lich MicroVM agent error",
                )
            }

            "exit" -> {
                LichVmControl.Exit(
                    character = message.character,
                    code = message.code,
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

        val channel =
            when (bytes[0].toInt() and 0xff) {
                LichVmChannel.GAME.id -> LichVmChannel.GAME
                LichVmChannel.LOG.id -> LichVmChannel.LOG
                else -> return null
            }

        return LichVmBinaryMessage(
            channel = channel,
            payload = bytes.copyOfRange(1, bytes.size),
        )
    }

    fun encodeGame(payload: ByteArray): ByteArray =
        ByteArray(payload.size + 1).also { frame ->
            frame[0] = LichVmChannel.GAME.id.toByte()
            payload.copyInto(frame, destinationOffset = 1)
        }
}
