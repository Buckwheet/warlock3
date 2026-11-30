package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal const val FILTERED_TEXT = "[filtered]"
private const val MAX_NAME_LENGTH = 64
private val NAME_CHARS = Regex("[A-Za-z0-9 ._#@()\\[\\]-]{1,$MAX_NAME_LENGTH}")
private val FLAG_TOKEN = Regex("(^|\\s)-")

/** Letters, digits, spaces and a few punctuation marks. No paths, no '=', no ':', no flags such as " -x". */
internal fun safeName(raw: String?): String =
    if (raw != null && NAME_CHARS.matches(raw) && !FLAG_TOKEN.containsMatchIn(raw)) raw else FILTERED_TEXT

/** Copies the tree. Every string value becomes [safeName]; keys, numbers, booleans and null are kept. */
internal fun JsonElement.withSafeStrings(): JsonElement =
    when (this) {
        is JsonObject -> JsonObject(mapValues { it.value.withSafeStrings() })
        is JsonArray -> JsonArray(map { it.withSafeStrings() })
        is JsonPrimitive -> if (isString) JsonPrimitive(safeName(content)) else this
        else -> this
    }
