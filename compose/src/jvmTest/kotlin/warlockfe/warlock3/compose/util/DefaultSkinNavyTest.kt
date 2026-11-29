package warlockfe.warlock3.compose.util

import kotlinx.serialization.json.Json
import warlockfe.warlock3.compose.model.SkinObject
import warlockfe.warlock3.core.text.WarlockColor
import kotlin.io.path.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class DefaultSkinNavyTest {
    private val json =
        Json {
            ignoreUnknownKeys = true
        }

    private fun shippedSkin(): Map<String, SkinObject> =
        json.decodeFromString<Map<String, SkinObject>>(Path("skin/skin.json").toFile().readText())

    @Test
    fun `the shipped default skin has a navy dark background and a white light background`() {
        val dark = shippedSkin().toPresets(isDark = true)
        val light = shippedSkin().toPresets(isDark = false)

        assertEquals(WarlockColor("#191932"), dark["default"]?.backgroundColor)
        assertEquals(WarlockColor("#FFFFFF"), light["default"]?.backgroundColor)
        assertNotEquals(WarlockColor("#1E1F22"), dark["default"]?.backgroundColor)
    }

    @Test
    fun `the fallback style matches the dark default`() {
        assertEquals(WarlockColor("#191932"), SAFE_DEFAULT_STYLE.backgroundColor)
        assertNotEquals(WarlockColor("#1E1F22"), SAFE_DEFAULT_STYLE.backgroundColor)
    }
}
