@file:OptIn(ExperimentalSerializationApi::class)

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
    const val MAX_MESSAGE_CHARS = 1_048_576
    const val MAX_JSON_DEPTH = 64
    const val MAX_JSON_ELEMENTS = 10_000

    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }
    private val integer = Regex("-?(0|[1-9][0-9]*)")
    private val literal = Regex("""true|false|null|${integer.pattern}(\.[0-9]+)?([eE][+-]?[0-9]+)?""")

    /** kotlinx's tree parser accepts bare tokens and raw control characters; validate the raw tokens strictly first. */
    private fun validateTokens(raw: String) {
        var i = 0
        var depth = 0
        var tokens = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '"') {
                tokens++
                require(tokens <= MAX_JSON_ELEMENTS) { "JSON element limit exceeded" }
                i++
                while (i < raw.length && raw[i] != '"') {
                    val c = raw[i++]
                    require(c >= ' ') { "Invalid JSON string character" }
                    if (c == '\\') {
                        require(i < raw.length) { "Invalid JSON escape" }
                        val escape = raw[i++]
                        require(escape >= ' ') { "Invalid JSON escape" }
                        when (escape) {
                            '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> {
                                Unit
                            }

                            'u' -> {
                                repeat(4) {
                                    require(i < raw.length && raw[i] in "0123456789abcdefABCDEF") { "Invalid JSON escape" }
                                    i++
                                }
                            }

                            else -> {
                                throw IllegalArgumentException("Invalid JSON escape")
                            }
                        }
                    }
                }
                require(i++ < raw.length) { "Unterminated JSON string" }
            } else if (ch == '{' || ch == '[') {
                tokens++
                require(tokens <= MAX_JSON_ELEMENTS) { "JSON element limit exceeded" }
                require(++depth <= MAX_JSON_DEPTH) { "JSON nesting depth limit exceeded" }
                i++
            } else if (ch == '}' || ch == ']') {
                if (depth > 0) depth--
                i++
            } else if (ch in " \t\r\n:,") {
                i++
            } else {
                tokens++
                require(tokens <= MAX_JSON_ELEMENTS) { "JSON element limit exceeded" }
                val match = literal.matchAt(raw, i) ?: throw IllegalArgumentException("Invalid JSON token at $i")
                i = match.range.last + 1
                require(i == raw.length || raw[i] in " \t\r\n{}[]:,") { "Invalid JSON token boundary" }
            }
        }
    }

    private fun JsonObject.withJsonInt(key: String): JsonObject {
        val v = this[key] as? JsonPrimitive
        require(v != null && !v.isString && integer.matches(v.content) && v.content.toIntOrNull() != null) { "Bad $key" }
        return this
    }

    fun decodeServerMessage(raw: String): WebUiServerMessage {
        require(raw.length <= MAX_MESSAGE_CHARS) { "WebUI message exceeds $MAX_MESSAGE_CHARS characters" }
        validateTokens(raw)
        val obj = json.parseToJsonElement(raw) as? JsonObject ?: throw IllegalArgumentException("Not a JSON object")
        val type = (obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        require(type != null) { "WebUI message is missing a string \"type\" field" }
        return when (type) {
            "hello" -> json.decodeFromJsonElement(WebUiServerMessage.Hello.serializer(), obj.withJsonInt("contract_version"))
            "pages" -> json.decodeFromJsonElement(WebUiServerMessage.Pages.serializer(), obj)
            "render" -> json.decodeFromJsonElement(WebUiServerMessage.Render.serializer(), obj.withJsonInt("generation"))
            "page_closed" -> json.decodeFromJsonElement(WebUiServerMessage.PageClosed.serializer(), obj)
            "refusal" -> json.decodeFromJsonElement(WebUiServerMessage.Refusal.serializer(), obj)
            else -> throw IllegalArgumentException("Unknown WebUI message type: $type")
        }
    }

    fun encodeClientMessage(message: WebUiClientMessage): String = json.encodeToString(WebUiClientMessage.serializer(), message)
}
