package warlockfe.warlock3.core.webui

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LichWebUiProtocolTest {
    private fun decode(raw: String): WebUiServerMessage = LichWebUiCodec.decodeServerMessage(raw)

    private fun rejects(raw: String): IllegalArgumentException = assertFailsWith<IllegalArgumentException> { decode(raw) }

    private fun assertRejectedWith(
        message: String,
        raw: String,
    ) {
        assertEquals(message, rejects(raw).message)
    }

    private fun assertEncoded(
        type: String,
        message: WebUiClientMessage,
        expected: String,
    ) {
        val obj = Json.parseToJsonElement(LichWebUiCodec.encodeClientMessage(message)).jsonObject
        assertEquals(type, obj["type"]?.jsonPrimitive?.content)
        assertEquals(Json.parseToJsonElement(expected).jsonObject, obj)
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
        val closed = """{"type":"page_closed","page":"p","reason":"navigated","extra":1}"""
        assertEquals(WebUiServerMessage.PageClosed("p", "navigated"), decode(closed))
        val refusal = """{"type":"refusal","reason":"stale","message":"m","page":"p","cid":"c","event":"e","request":"r","extra":1}"""
        assertEquals(WebUiServerMessage.Refusal("stale", "m", "p", "c", "e", "r"), decode(refusal))
        val minRefusal = """{"type":"refusal","reason":"unknown_page","message":"nope","extra":1}"""
        assertEquals(WebUiServerMessage.Refusal("unknown_page", "nope"), decode(minRefusal))
        val longText = "a".repeat(4000)
        val longRender = decode("""{"type":"render","page":"p","generation":1,"tree":{"type":"t","props":{"text":"$longText"}}}""")
        assertEquals(JsonPrimitive(longText), (longRender as WebUiServerMessage.Render).tree.props["text"])
    }

    @Test
    fun encodesClientMessages() {
        assertEncoded("attach", WebUiClientMessage.Attach("p", 4), """{"type":"attach","page":"p","version":4}""")
        assertEncoded("attach", WebUiClientMessage.Attach("p", 4, "tok"), """{"type":"attach","page":"p","version":4,"resume":"tok"}""")
        assertEncoded("detach", WebUiClientMessage.Detach("p", 9), """{"type":"detach","page":"p","generation":9}""")
        val click = """{"type":"event","page":"p","cid":"c","event":"click","generation":2}"""
        assertEncoded("event", WebUiClientMessage.Event("p", "c", "click", 2), click)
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
        for (bad in listOf(""""3"""", "3e-999", "3.5", "3.0", "3e2", "2147483648", "-2147483649")) {
            rejects("""{"type":"hello","contract_version":$bad,"viewer":"w"}""")
            rejects("""{"type":"render","page":"p","generation":$bad,"tree":{"type":"b"}}""")
        }
        val quoted = decode("""{"type":"render","page":"p","generation":1,"tree":{"type":"b","props":{"label":"bare"}}}""")
        assertEquals(JsonPrimitive("bare"), (quoted as WebUiServerMessage.Render).tree.props["label"])
        val escaped = decode("""{"type":"render","page":"p","generation":1,"tree":{"type":"b","props":{"label":"a\nb"}}}""")
        assertEquals(JsonPrimitive("a\nb"), (escaped as WebUiServerMessage.Render).tree.props["label"])
    }

    @Test
    fun rejectsOversizedMessages() {
        val prefix = """{"type":"render","page":"p","generation":1,"tree":{"type":"b","props":{"t":""""
        val suffix = """"}}}"""
        val paddingLength = LichWebUiCodec.MAX_MESSAGE_CHARS - prefix.length - suffix.length
        val padding = "a".repeat(paddingLength)
        val exact = prefix + padding + suffix
        assertEquals(LichWebUiCodec.MAX_MESSAGE_CHARS, exact.length)
        val decoded = decode(exact) as WebUiServerMessage.Render
        assertEquals(JsonPrimitive(padding), decoded.tree.props["t"])
        val oversized = prefix + "a".repeat(paddingLength + 1) + suffix
        assertEquals(LichWebUiCodec.MAX_MESSAGE_CHARS + 1, oversized.length)
        assertRejectedWith("WebUI message exceeds ${LichWebUiCodec.MAX_MESSAGE_CHARS} characters", oversized)
    }

    @Test
    fun rejectsDeeplyNestedMessages() {
        val depth = 80
        val tree =
            buildString {
                append("""{"type":"render","page":"p","generation":1,"tree":""")
                repeat(depth) { append("""{"type":"b","children":[""") }
                append("""{"type":"leaf"}""")
                repeat(depth) { append("]}") }
                append("}")
            }
        assertRejectedWith("JSON nesting depth limit exceeded", tree)
        val shallow = """{"type":"render","page":"p","generation":1,"tree":{"type":"b","children":[{"type":"leaf"}]}}"""
        assertEquals(
            "leaf",
            (
                (decode(shallow) as WebUiServerMessage.Render)
                    .tree.children
                    .single()
                    .type
            ),
        )
    }

    @Test
    fun rejectsTooManyElements() {
        val descriptors =
            List(LichWebUiCodec.MAX_JSON_ELEMENTS / 3 + 1) { """{"address":"/a"}""" }.joinToString(",")
        assertRejectedWith(
            "JSON element limit exceeded",
            """{"type":"pages","pages":[$descriptors]}""",
        )
        val emptyContainers = List(LichWebUiCodec.MAX_JSON_ELEMENTS + 1) { "{}" }.joinToString(",")
        assertRejectedWith(
            "JSON element limit exceeded",
            """{"type":"render","page":"p","generation":1,"tree":{"type":"b","props":{"a":[$emptyContainers]}}}""",
        )
    }

    @Test
    fun rejectsInvalidEscapesAndAcceptsValidUnicode() {
        for (bad in listOf("""\q""", """\u123G""", """\u12""")) {
            assertRejectedWith(
                "Invalid JSON escape",
                """{"type":"render","page":"p","generation":1,"tree":{"type":"b","props":{"label":"$bad"}}}""",
            )
        }
        val trailingBackslash = "{\"type\":\"render\",\"page\":\"p\",\"generation\":1,\"tree\":{\"type\":\"b\",\"props\":{\"label\":\"\\"
        assertRejectedWith("Invalid JSON escape", trailingBackslash)
        val decoded = decode("""{"type":"render","page":"p","generation":1,"tree":{"type":"b","props":{"label":"\u0041"}}}""")
        assertEquals(JsonPrimitive("A"), (decoded as WebUiServerMessage.Render).tree.props["label"])
    }
}
