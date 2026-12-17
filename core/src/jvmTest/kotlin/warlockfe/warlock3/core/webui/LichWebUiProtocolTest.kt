package warlockfe.warlock3.core.webui

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LichWebUiProtocolTest {
    private fun encodeObject(message: WebUiClientMessage): JsonObject =
        Json.parseToJsonElement(LichWebUiCodec.encodeClientMessage(message)).jsonObject

    @Test
    fun decodesHello() {
        val raw =
            """
            {
              "type": "hello",
              "contract_version": 3,
              "viewer": "warlock",
              "pages": [
                {"address": "/main", "title": "Main", "id": "main-1"},
                {"address": "/bare"}
              ],
              "future_field": {"ignored": true}
            }
            """.trimIndent()

        val message = LichWebUiCodec.decodeServerMessage(raw)

        assertEquals(
            WebUiServerMessage.Hello(
                contractVersion = 3,
                viewer = "warlock",
                pages =
                    listOf(
                        WebUiPageDescriptor(address = "/main", title = "Main", id = "main-1"),
                        WebUiPageDescriptor(address = "/bare", title = "", id = ""),
                    ),
            ),
            message,
        )
    }

    @Test
    fun decodesHelloWithoutPages() {
        val message =
            LichWebUiCodec.decodeServerMessage(
                """{"type":"hello","contract_version":1,"viewer":"viewer-1","unknown":"ignored"}""",
            )

        assertEquals(
            WebUiServerMessage.Hello(contractVersion = 1, viewer = "viewer-1", pages = emptyList()),
            message,
        )
    }

    @Test
    fun decodesPages() {
        val raw =
            """
            {
              "type": "pages",
              "pages": [{"address": "/settings", "title": "Settings", "id": "settings-1"}],
              "extra": "ignored"
            }
            """.trimIndent()

        val message = LichWebUiCodec.decodeServerMessage(raw)

        assertEquals(
            WebUiServerMessage.Pages(
                pages = listOf(WebUiPageDescriptor(address = "/settings", title = "Settings", id = "settings-1")),
            ),
            message,
        )
    }

    @Test
    fun decodesPagesWithMissingListAsEmpty() {
        val message = LichWebUiCodec.decodeServerMessage("""{"type":"pages","extra":1}""")

        assertEquals(WebUiServerMessage.Pages(pages = emptyList()), message)
    }

    @Test
    fun decodesRenderWithNestedTreeAndBindings() {
        val raw =
            """
            {
              "type": "render",
              "page": "main",
              "generation": 7,
              "tree": {
                "cid": "root",
                "type": "container",
                "props": {"title": "Orders", "count": 2},
                "children": [
                  {"cid": "child-1", "type": "button", "props": {"label": "Submit", "disabled": false}},
                  {"type": "text"}
                ],
                "unknown_node_key": "ignored"
              },
              "bindings": {"button:child-1": ["enabled", "visible"]},
              "submissions": {"form:1": ["name", "email"]},
              "resume": "token-123",
              "unknown_render_key": 42
            }
            """.trimIndent()

        val message = LichWebUiCodec.decodeServerMessage(raw) as WebUiServerMessage.Render

        assertEquals("main", message.page)
        assertEquals(7, message.generation)
        assertEquals("root", message.tree.cid)
        assertEquals("container", message.tree.type)
        assertEquals(
            mapOf("title" to JsonPrimitive("Orders"), "count" to JsonPrimitive(2)),
            message.tree.props,
        )
        assertEquals(2, message.tree.children.size)
        val button = message.tree.children[0]
        assertEquals("child-1", button.cid)
        assertEquals("button", button.type)
        assertEquals(
            mapOf("label" to JsonPrimitive("Submit"), "disabled" to JsonPrimitive(false)),
            button.props,
        )
        assertTrue(button.children.isEmpty())
        val text = message.tree.children[1]
        assertEquals("", text.cid)
        assertEquals("text", text.type)
        assertEquals(emptyMap(), text.props)
        assertTrue(text.children.isEmpty())
        assertEquals(mapOf("button:child-1" to listOf("enabled", "visible")), message.bindings)
        assertEquals(mapOf("form:1" to listOf("name", "email")), message.submissions)
        assertEquals("token-123", message.resume)
    }

    @Test
    fun decodesMinimalRenderWithDefaults() {
        val raw =
            """
            {
              "type": "render",
              "page": "main",
              "generation": 1,
              "tree": {"type": "text", "unknown": true},
              "extra": "ignored"
            }
            """.trimIndent()

        val message = LichWebUiCodec.decodeServerMessage(raw)

        assertEquals(
            WebUiServerMessage.Render(
                page = "main",
                generation = 1,
                tree = WebUiNode(cid = "", type = "text", props = emptyMap(), children = emptyList()),
                bindings = emptyMap(),
                submissions = emptyMap(),
                resume = null,
            ),
            message,
        )
    }

    @Test
    fun decodesPageClosed() {
        val raw =
            """
            {
              "type": "page_closed",
              "page": "main",
              "reason": "navigated",
              "extra": "ignored"
            }
            """.trimIndent()

        val message = LichWebUiCodec.decodeServerMessage(raw)

        assertEquals(WebUiServerMessage.PageClosed(page = "main", reason = "navigated"), message)
    }

    @Test
    fun decodesRefusalWithAllFields() {
        val raw =
            """
            {
              "type": "refusal",
              "reason": "stale_generation",
              "message": "generation 4 is no longer current",
              "page": "main",
              "cid": "child-1",
              "event": "click",
              "request": "req-9",
              "extra": "ignored"
            }
            """.trimIndent()

        val message = LichWebUiCodec.decodeServerMessage(raw)

        assertEquals(
            WebUiServerMessage.Refusal(
                reason = "stale_generation",
                message = "generation 4 is no longer current",
                page = "main",
                cid = "child-1",
                event = "click",
                request = "req-9",
            ),
            message,
        )
    }

    @Test
    fun decodesRefusalWithOnlyRequiredFields() {
        val raw =
            """
            {
              "type": "refusal",
              "reason": "unknown_page",
              "message": "no such page",
              "extra": "ignored"
            }
            """.trimIndent()

        val message = LichWebUiCodec.decodeServerMessage(raw) as WebUiServerMessage.Refusal

        assertEquals("unknown_page", message.reason)
        assertEquals("no such page", message.message)
        assertNull(message.page)
        assertNull(message.cid)
        assertNull(message.event)
        assertNull(message.request)
    }

    @Test
    fun encodesAttachWithTypeAndOmitsNullResume() {
        val obj = encodeObject(WebUiClientMessage.Attach(page = "main", version = 4))

        assertEquals("attach", obj["type"]?.jsonPrimitive?.content)
        assertEquals("main", obj["page"]?.jsonPrimitive?.content)
        assertEquals(4, obj["version"]?.jsonPrimitive?.int)
        assertEquals(setOf("type", "page", "version"), obj.keys)
    }

    @Test
    fun encodesAttachWithResume() {
        val obj = encodeObject(WebUiClientMessage.Attach(page = "main", version = 4, resume = "token-1"))

        assertEquals("attach", obj["type"]?.jsonPrimitive?.content)
        assertEquals("main", obj["page"]?.jsonPrimitive?.content)
        assertEquals(4, obj["version"]?.jsonPrimitive?.int)
        assertEquals("token-1", obj["resume"]?.jsonPrimitive?.content)
        assertEquals(setOf("type", "page", "version", "resume"), obj.keys)
    }

    @Test
    fun encodesDetach() {
        val obj = encodeObject(WebUiClientMessage.Detach(page = "main", generation = 9))

        assertEquals("detach", obj["type"]?.jsonPrimitive?.content)
        assertEquals("main", obj["page"]?.jsonPrimitive?.content)
        assertEquals(9, obj["generation"]?.jsonPrimitive?.int)
        assertEquals(setOf("type", "page", "generation"), obj.keys)
    }

    @Test
    fun encodesEventWithOnlyRequiredFields() {
        val obj =
            encodeObject(
                WebUiClientMessage.Event(
                    page = "main",
                    cid = "child-1",
                    event = "click",
                    generation = 2,
                ),
            )

        assertEquals("event", obj["type"]?.jsonPrimitive?.content)
        assertEquals("main", obj["page"]?.jsonPrimitive?.content)
        assertEquals("child-1", obj["cid"]?.jsonPrimitive?.content)
        assertEquals("click", obj["event"]?.jsonPrimitive?.content)
        assertEquals(2, obj["generation"]?.jsonPrimitive?.int)
        assertEquals(setOf("type", "page", "cid", "event", "generation"), obj.keys)
    }

    @Test
    fun encodesEventWithOptionalFields() {
        val obj =
            encodeObject(
                WebUiClientMessage.Event(
                    page = "main",
                    cid = "child-1",
                    event = "submit",
                    generation = 3,
                    payload = buildJsonObject { put("text", JsonPrimitive("hi")) },
                    submission = mapOf("name" to JsonPrimitive("Ada")),
                    request = "req-9",
                ),
            )

        assertEquals("event", obj["type"]?.jsonPrimitive?.content)
        assertEquals(3, obj["generation"]?.jsonPrimitive?.int)
        assertEquals(JsonObject(mapOf("text" to JsonPrimitive("hi"))), obj["payload"])
        assertEquals(JsonObject(mapOf("name" to JsonPrimitive("Ada"))), obj["submission"])
        assertEquals("req-9", obj["request"]?.jsonPrimitive?.content)
        assertEquals(
            setOf("type", "page", "cid", "event", "generation", "payload", "submission", "request"),
            obj.keys,
        )
    }

    @Test
    fun rejectsServerMessageWithMissingType() {
        assertFailsWith<IllegalArgumentException> {
            LichWebUiCodec.decodeServerMessage("""{"viewer":"warlock","contract_version":1}""")
        }
    }

    @Test
    fun rejectsServerMessageWithUnknownType() {
        assertFailsWith<IllegalArgumentException> {
            LichWebUiCodec.decodeServerMessage("""{"type":"shutdown"}""")
        }
    }

    @Test
    fun rejectsServerMessageWithNonStringTypeOrNonObject() {
        assertFailsWith<IllegalArgumentException> {
            LichWebUiCodec.decodeServerMessage("""{"type":7}""")
        }
        assertFailsWith<IllegalArgumentException> {
            LichWebUiCodec.decodeServerMessage("""[]""")
        }
    }
}
