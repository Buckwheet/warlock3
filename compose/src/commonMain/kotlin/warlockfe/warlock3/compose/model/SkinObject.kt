package warlockfe.warlock3.compose.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlin.io.encoding.Base64

@Serializable
data class SkinObject(
    val top: Int? = null,
    val left: Int? = null,
    val width: Int? = null,
    val height: Int? = null,
    val color: SkinColor? = null,
    val bar: SkinColor? = null,
    val background: SkinColor? = null,
    val image: SkinImage? = null,
    // Compass: key of the sibling child whose image is the sprite sheet this direction slices from.
    val sprite: String? = null,
    // Text-style fields, used by the "presets" section (color = text color, background = background).
    val bold: Boolean? = null,
    val italic: Boolean? = null,
    val underline: Boolean? = null,
    val entireLine: Boolean? = null,
    // When true, text using this preset is rendered in the character's monospace font. (The older
    // per-preset fontFamily/fontSize/fontWeight fields are still accepted for skin compatibility but
    // are no longer applied; fonts are now chosen globally in the appearance settings.)
    val monospace: Boolean? = null,
    val fontFamily: String? = null,
    val fontSize: Float? = null,
    val fontWeight: Int? = null,
    val children: Map<String, SkinObject> = emptyMap(),
)

@Serializable
data class SkinImage(
    val type: String? = null,
    // Base64-encoded image bytes. Inlined directly in a .json skin, or resolved from [file] when
    // the skin is loaded from a .zip.
    val data: String? = null,
    // Name of a file inside the skin .zip to load the image bytes from. Ignored when [data] is set.
    val file: String? = null,
    // Name of a bundled Compose drawable resource (a `Res.allDrawableResources` key) to use as the
    // image, for skin entries that reference a built-in asset instead of carrying their own bytes.
    val name: String? = null,
) {
    // Decoded [data] bytes, computed once so repeated renders and image loaders see one instance,
    // plus whether decoding was attempted so malformed data is not decoded again on every call.
    @Transient
    private var cachedBytes: ByteArray? = null

    @Transient
    private var resolved: Boolean = false

    /** The decoded image bytes, or null when there are none. Repeated calls return the same array. */
    fun decodedBytes(): ByteArray? {
        cachedBytes?.let { return it }
        if (resolved) return null
        cachedBytes = data?.let { tryDecode(it) }
        resolved = true
        return cachedBytes
    }

    internal fun withResolvedBytes(bytes: ByteArray): SkinImage = copy(data = Base64.encode(bytes)).also { it.cachedBytes = bytes }
}

private fun tryDecode(value: String): ByteArray? =
    try {
        Base64.decode(value)
    } catch (_: IllegalArgumentException) {
        null
    }

/** Decodes every image in this object and its children up front. */
internal fun SkinObject.predecode(): SkinObject {
    image?.decodedBytes()
    children.values.forEach { it.predecode() }
    return this
}
