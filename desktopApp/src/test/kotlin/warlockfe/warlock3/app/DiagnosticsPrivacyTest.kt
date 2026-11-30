package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticsPrivacyTest {
    @Test
    fun `plain thread names are kept`() {
        assertEquals("Signal Dispatcher", safeName("Signal Dispatcher"))
        assertEquals("DefaultDispatcher-worker-1", safeName("DefaultDispatcher-worker-1"))
        assertEquals("AWT-EventQueue-0", safeName("AWT-EventQueue-0"))
    }

    @Test
    fun `a command line planted as a name is filtered`() {
        val out = safeName("java -Dtoken=PLANTED-SECRET-7731 -jar app.jar")
        assertEquals(FILTERED_TEXT, out)
        assertFalse(out.contains("PLANTED-SECRET-7731"))
    }

    @Test
    fun `a file path is filtered`() {
        assertEquals(FILTERED_TEXT, safeName("/Users/me/Logs/Bob.log"))
        assertEquals(FILTERED_TEXT, safeName("C:\\Users\\me\\x"))
    }

    @Test
    fun `a key=value pair is filtered`() {
        assertEquals(FILTERED_TEXT, safeName("pw=hunter2"))
    }

    @Test
    fun `a dash flag without an equals sign is filtered`() {
        assertEquals(FILTERED_TEXT, safeName("app -verbose"))
    }

    @Test
    fun `length 64 is kept and length 65 is filtered`() {
        assertEquals("a".repeat(64), safeName("a".repeat(64)))
        assertEquals(FILTERED_TEXT, safeName("a".repeat(65)))
    }

    @Test
    fun `an empty name and a null name are filtered`() {
        assertEquals(FILTERED_TEXT, safeName(""))
        assertEquals(FILTERED_TEXT, safeName(null))
    }

    @Test
    fun `withSafeStrings replaces a planted string value and keeps its key`() {
        val tree = JsonObject(mapOf("name" to JsonPrimitive("java -Dtoken=PLANTED-SECRET-7731 -jar app.jar")))
        val out = tree.withSafeStrings().jsonObject
        assertTrue(out.containsKey("name"))
        assertEquals(FILTERED_TEXT, out["name"]!!.jsonPrimitive.content)
        assertFalse(out.toString().contains("PLANTED-SECRET-7731"))
    }

    @Test
    fun `withSafeStrings keeps numbers, booleans and null unchanged`() {
        val tree =
            JsonObject(
                mapOf(
                    "n" to JsonPrimitive(42),
                    "b" to JsonPrimitive(true),
                    "z" to JsonNull,
                    "list" to JsonArray(listOf(JsonPrimitive("plain"), JsonPrimitive("pw=hunter2"))),
                ),
            )
        val out = tree.withSafeStrings().jsonObject
        assertEquals(42, out["n"]!!.jsonPrimitive.int)
        assertEquals(true, out["b"]!!.jsonPrimitive.boolean)
        assertEquals(JsonNull, out["z"])
        assertFalse(out["z"].toString().contains("[filtered]"))
        val list = out["list"]!!.let { (it as JsonArray) }
        assertEquals("plain", list[0].jsonPrimitive.content)
        assertEquals(FILTERED_TEXT, list[1].jsonPrimitive.content)
    }
}
