package warlockfe.warlock3.core.lichvm

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class LichVmCreatedSession(
    @SerialName("session_id")
    val sessionId: String,
    val token: String,
    @SerialName("ws_url")
    val wsUrl: String,
    @SerialName("machine_id")
    val machineId: String,
    val region: String,
    @SerialName("created_at")
    val createdAt: String,
) {
    override fun toString(): String =
        "LichVmCreatedSession(sessionId=$sessionId, token=<redacted>, " +
            "wsUrl=<redacted>, machineId=$machineId, region=$region, " +
            "createdAt=$createdAt)"
}

@Serializable
data class LichVmSession(
    @SerialName("session_id")
    val sessionId: String,
    val state: String,
    @SerialName("machine_id")
    val machineId: String,
    val region: String,
    @SerialName("created_at")
    val createdAt: String,
)

@Serializable
internal data class LichVmDeleteResponse(
    val status: String,
    @SerialName("session_id")
    val sessionId: String,
)

@Serializable
internal data class LichVmErrorResponse(
    val error: String,
)

sealed interface LichVmResult<out T> {
    data class Success<T>(
        val value: T,
    ) : LichVmResult<T>

    data object Unauthorized : LichVmResult<Nothing>

    data object Disabled : LichVmResult<Nothing>

    data object NotFound : LichVmResult<Nothing>

    data class Unavailable(
        val message: String,
        val statusCode: Int? = null,
    ) : LichVmResult<Nothing>

    data class Error(
        val message: String,
    ) : LichVmResult<Nothing>
}
