import androidx.compose.ui.text.font.FontFamily
import warlockfe.warlock3.compose.util.createFontFamily
import kotlin.test.Test
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Styling builds a FontFamily for every visible span, so the JVM implementation caches custom
 * families: a fresh instance each time misses Compose's text-layout cache, which keys on the
 * family, and re-resolves the typeface on every rebuild.
 */
class FontFamilyCacheTest {
    @Test
    fun repeatedLookupsOfACustomFamilyReturnTheSameInstance() {
        val first = createFontFamily("TestCustomFamily")
        val second = createFontFamily("TestCustomFamily")
        assertSame(first, second)
    }

    @Test
    fun distinctCustomFamiliesStayDistinct() {
        assertTrue(createFontFamily("TestCustomFamily") !== createFontFamily("TestOtherCustomFamily"))
    }

    @Test
    fun builtInNamesReturnTheStandardFamilies() {
        assertSame(FontFamily.Default, createFontFamily("Default"))
        assertSame(FontFamily.Serif, createFontFamily("Serif"))
        assertSame(FontFamily.SansSerif, createFontFamily("SansSerif"))
        assertSame(FontFamily.Monospace, createFontFamily("Monospace"))
        assertSame(FontFamily.Cursive, createFontFamily("Cursive"))
    }
}
