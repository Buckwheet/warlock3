package warlockfe.warlock3.core.webui

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LichWebUiProtocolTest {
    private fun decode(raw: String): WebUiServerMessage = LichWebUiCodec.decodeServerMessage(raw)

    private fun rejects(raw: String) {
        assertFailsWith<IllegalArgumentException> { decode(raw) }
    }

    private fun assertEncoded(
        type: String,
        message: WebUiClientMessage,
        expected: String,
    ): JsonObject =
        Json.parseToJsonElement(LichWebUiCodec.encodeClientMessage(message)).jsonObject.also {
            assertEquals(type, it["type"]?.jsonPrimitive?.content)
            assertEquals(Json.parseToJsonElement(expected).jsonObject, it)
        }

    @Test
    fun decodesServerMessages() {
        val hello = """{"type":"hello","contract_version":3,"viewer":"w","pages":[{"address":"/a"}],"x":1}"""
        assertEquals(WebUiServerMessage.Hello(3, "w", listOf(WebUiPageDescriptor("/a"))), decode(hello))
        val pages = """{"type":"pages","pages":[{"address":"/s","title":"T","id":"i"},{"address":"/b"}],"extra":"ignored"}"""
        val pageList = listOf(WebUiPageDescriptor("/s", "T", "i"), WebUiPageDescriptor("/b"))
        assertEquals(WebUiServerMessage.Pages(pageList), decode(pages))
        assertEquals(WebUiServerMessage.Pages(), decode("""{"type":"pages","extra":1}"""))
        val render =
            """{"type":"render","page":"p","generation":7,"tree":{"cid":"root","type":"b","props":{"t":1},""" +
                """"children":[{"cid":"leaf","type":"t"}],"z":1}""" +
                ""","bindings":{"c":["v"]},"submissions":{"f":["n"]},"resume":"r"}"""
        val tree = WebUiNode("root", "b", mapOf("t" to JsonPrimitive(1)), listOf(WebUiNode("leaf", "t")))
        assertEquals(WebUiServerMessage.Render("p", 7, tree, mapOf("c" to listOf("v")), mapOf("f" to listOf("n")), "r"), decode(render))
        val minimal = """{"type":"render","page":"p","generation":1,"tree":{"type":"text","unknown":true},"extra":"ignored"}"""
        assertEquals(WebUiServerMessage.Render("p", 1, WebUiNode(type = "text")), decode(minimal))
        assertEquals(WebUiServerMessage.PageClosed("p", "navigated"), decode("""{"type":"page_closed","page":"p","reason":"navigated"}"""))
        val refusal = """{"type":"refusal","reason":"stale","message":"m","page":"p","cid":"c","event":"e","request":"r"}"""
        assertEquals(WebUiServerMessage.Refusal("stale", "m", "p", "c", "e", "r"), decode(refusal))
        assertEquals(
            WebUiServerMessage.Refusal("unknown_page", "nope"),
            decode("""{"type":"refusal","reason":"unknown_page","message":"nope"}"""),
        )
    }

    @Test
    fun encodesClientMessages() {
        assertEncoded("attach", WebUiClientMessage.Attach("p", 4), """{"type":"attach","page":"p","version":4}""")
        assertEncoded("attach", WebUiClientMessage.Attach("p", 4, "tok"), """{"type":"attach","page":"p","version":4,"resume":"tok"}""")
        assertEncoded("detach", WebUiClientMessage.Detach("p", 9), """{"type":"detach","page":"p","generation":9}""")
        assertEncoded(
            "event",
            WebUiClientMessage.Event("p", "c", "click", 2),
            """{"type":"event","page":"p","cid":"c","event":"click","generation":2}""",
        )
        val event = WebUiClientMessage.Event("p", "c", "submit", 3, JsonPrimitive("hi"), mapOf("n" to JsonPrimitive("Ada")), "req")
        val encoded =
            """{"type":"event","page":"p","cid":"c","event":"submit","generation":3,"payload":"hi",""" +
                """"submission":{"n":"Ada"},"request":"req"}"""
        assertEncoded("event", event, encoded)
    }

    @Test
    fun rejectsInvalidServerMessages() {
        rejects("""{"viewer":"w","contract_version":1}""")
        rejects("""{"type":"shutdown"}""")
        rejects("""{"type":7}""")
        rejects("[]")
        rejects("""{"type":"render","page":"p","generation":1,"tree":{"type":"b","props":{"label":bare}}}""")
        rejects("""{"type":"render","page":"p","generation":1,"tree":{"type":"b","props":{"x":bare,"x":1}}}""")
        rejects("{\"type\":\"render\",\"page\":\"p\",\"generation\":1,\"tree\":{\"type\":\"b\",\"props\":{\"label\":\"a\nb\"}}}")
        rejects("""{"type":"hello","contract_version":"3","viewer":"w"}""")
        rejects("""{"type":"render","page":"p","generation":"7","tree":{"type":"b"}}""")
        val quoted = decode("""{"type":"render","page":"p","generation":1,"tree":{"type":"b","props":{"label":"bare"}}}""")
        assertEquals(JsonPrimitive("bare"), (quoted as WebUiServerMessage.Render).tree.props["label"])
        val escaped = decode("""{"type":"render","page":"p","generation":1,"tree":{"type":"b","props":{"label":"a\nb"}}}""")
        assertEquals(JsonPrimitive("a\nb"), (escaped as WebUiServerMessage.Render).tree.props["label"])
    }
}
