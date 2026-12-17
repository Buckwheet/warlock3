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
        assertEquals(
            WebUiServerMessage.Hello(3, "w", listOf(WebUiPageDescriptor("/a"))),
            decode(hello),
        )
        val pages = """{"type":"pages","pages":[{"address":"/settings","title":"S","id":"s1"},{"address":"/b"}],"extra":"ignored"}"""
        assertEquals(
            WebUiServerMessage.Pages(listOf(WebUiPageDescriptor("/settings", "S", "s1"), WebUiPageDescriptor("/b"))),
            decode(pages),
        )
        assertEquals(WebUiServerMessage.Pages(), decode("""{"type":"pages","extra":1}"""))
        val render =
            """{"type":"render","page":"p","generation":7,"tree":{"type":"b","props":{"t":1},"children":[{"type":"t"}],"z":1}""" +
                ""","bindings":{"c":["v"]},"submissions":{"f":["n"]},"resume":"r"}"""
        val tree = WebUiNode("", "b", mapOf("t" to JsonPrimitive(1)), listOf(WebUiNode("", "t")))
        assertEquals(
            WebUiServerMessage.Render("p", 7, tree, mapOf("c" to listOf("v")), mapOf("f" to listOf("n")), "r"),
            decode(render),
        )
        val minimal = """{"type":"render","page":"p","generation":1,"tree":{"type":"text","unknown":true},"extra":"ignored"}"""
        assertEquals(WebUiServerMessage.Render("p", 1, WebUiNode(type = "text")), decode(minimal))
        assertEquals(
            WebUiServerMessage.PageClosed("p", "navigated"),
            decode("""{"type":"page_closed","page":"p","reason":"navigated","extra":"ignored"}"""),
        )
        val refusal = """{"type":"refusal","reason":"stale","message":"m","page":"p","cid":"c","event":"e","request":"r","extra":1}"""
        assertEquals(
            WebUiServerMessage.Refusal("stale", "m", "p", "c", "e", "r"),
            decode(refusal),
        )
        assertEquals(
            WebUiServerMessage.Refusal("unknown_page", "no page"),
            decode("""{"type":"refusal","reason":"unknown_page","message":"no page","extra":"ignored"}"""),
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
        assertEncoded(
            "event",
            WebUiClientMessage.Event(
                "p",
                "c",
                "submit",
                3,
                payload = JsonObject(mapOf("t" to JsonPrimitive("hi"))),
                submission = mapOf("n" to JsonPrimitive("Ada")),
                request = "req",
            ),
            """{"type":"event","page":"p","cid":"c","event":"submit","generation":3,"payload":{"t":"hi"},"submission":{"n":"Ada"},"request":"req"}""",
        )
    }

    @Test
    fun rejectsInvalidServerMessages() {
        assertFailsWith<IllegalArgumentException> { decode("""{"viewer":"w","contract_version":1}""") }
        assertFailsWith<IllegalArgumentException> { decode("""{"type":"shutdown"}""") }
        assertFailsWith<IllegalArgumentException> { decode("""{"type":7}""") }
        assertFailsWith<IllegalArgumentException> { decode("[]") }
        assertFailsWith<IllegalArgumentException> {
            decode("""{"type":"render","page":"p","generation":1,"tree":{"type":"button","props":{"label":bare}}}""")
        }
        val quoted =
            decode(
                """{"type":"render","page":"p","generation":1,"tree":{"type":"button","props":{"label":"bare"}}}""",
            ) as WebUiServerMessage.Render
        assertEquals(JsonPrimitive("bare"), quoted.tree.props["label"])
    }
}
