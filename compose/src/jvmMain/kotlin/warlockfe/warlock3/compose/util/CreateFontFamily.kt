package warlockfe.warlock3.compose.util

import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.FontFamily
import java.util.concurrent.ConcurrentHashMap

// Compose keys its text-layout cache on the FontFamily instance, so a freshly built FontFamily for
// the same name misses the cache and re-resolves the typeface on every styling pass. Cache them.
private val customFontFamilies = ConcurrentHashMap<String, FontFamily>()

@OptIn(ExperimentalTextApi::class)
actual fun createFontFamily(familyName: String): FontFamily =
    when (familyName) {
        "Default" -> FontFamily.Default
        "Serif" -> FontFamily.Serif
        "SansSerif" -> FontFamily.SansSerif
        "Monospace" -> FontFamily.Monospace
        "Cursive" -> FontFamily.Cursive
        else -> customFontFamilies.computeIfAbsent(familyName) { FontFamily(it) }
    }
