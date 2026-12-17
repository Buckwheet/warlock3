package warlockfe.warlock3.core.webui

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement

/**
 * Models and strict JSON codec for the `Lich::WebUI` wire protocol
 * (Lich 5 `lib/webui/protocol.rb`).
 */
@Serializable
data class WebUiPageDescriptor(
    val address: String,
    val title: String = "",
    val id: String = "",
)

@Serializable
data class WebUiNode(
    val cid: String = "",
    val type: String,
    val props: Map<String, JsonElement> = emptyMap(),
    val children: List<WebUiNode> = emptyList(),
)

/** Messages sent from the Lich server to the client, dispatched by top-level `"type"`. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("type")
sealed interface WebUiServerMessage {
    @Serializable
    @SerialName("hello")
    data class Hello(
        @SerialName("contract_version") val contractVersion: Int,
        val viewer: String,
        val pages: List<WebUiPageDescriptor> = emptyList(),
    ) : WebUiServerMessage

    @Serializable
    @SerialName("pages")
    data class Pages(
        val pages: List<WebUiPageDescriptor> = emptyList(),
    ) : WebUiServerMessage

    @Serializable
    @SerialName("render")
    data class Render(
        val page: String,
        val generation: Int,
        val tree: WebUiNode,
        val bindings: Map<String, List<String>> = emptyMap(),
        val submissions: Map<String, List<String>> = emptyMap(),
        val resume: String? = null,
    ) : WebUiServerMessage

    @Serializable
    @SerialName("page_closed")
    data class PageClosed(
        val page: String,
        val reason: String,
    ) : WebUiServerMessage

    @Serializable
    @SerialName("refusal")
    data class Refusal(
        val reason: String,
        val message: String,
        val page: String? = null,
        val cid: String? = null,
        val event: String? = null,
        val request: String? = null,
    ) : WebUiServerMessage
}

/** Messages sent from the client to the Lich server, tagged with top-level `"type"`. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("type")
sealed interface WebUiClientMessage {
    @Serializable
    @SerialName("attach")
    data class Attach(
        val page: String,
        val version: Int,
        val resume: String? = null,
    ) : WebUiClientMessage

    @Serializable
    @SerialName("detach")
    data class Detach(
        val page: String,
        val generation: Int,
    ) : WebUiClientMessage

    @Serializable
    @SerialName("event")
    data class Event(
        val page: String,
        val cid: String,
        val event: String,
        val generation: Int,
        val payload: JsonElement? = null,
        val submission: Map<String, JsonElement>? = null,
        val request: String? = null,
    ) : WebUiClientMessage
}

object LichWebUiCodec {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }

    /**
     * Decodes one server message, dispatching on the top-level `"type"` string. Missing, non-string
     * and unknown types throw [IllegalArgumentException].
     */
    fun decodeServerMessage(raw: String): WebUiServerMessage {
        val element = json.parseToJsonElement(raw)
        val type =
            ((element as? JsonObject)?.get("type") as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content
                ?: throw IllegalArgumentException("WebUI message is missing a string \"type\" field")
        return when (type) {
            "hello" -> json.decodeFromJsonElement(WebUiServerMessage.Hello.serializer(), element)
            "pages" -> json.decodeFromJsonElement(WebUiServerMessage.Pages.serializer(), element)
            "render" -> json.decodeFromJsonElement(WebUiServerMessage.Render.serializer(), element)
            "page_closed" -> json.decodeFromJsonElement(WebUiServerMessage.PageClosed.serializer(), element)
            "refusal" -> json.decodeFromJsonElement(WebUiServerMessage.Refusal.serializer(), element)
            else -> throw IllegalArgumentException("Unknown WebUI message type: $type")
        }
    }

    /**
     * Encodes one client message. The top-level `"type"` field is always emitted and null optional
     * fields are omitted.
     */
    fun encodeClientMessage(message: WebUiClientMessage): String = json.encodeToString(WebUiClientMessage.serializer(), message)
}
