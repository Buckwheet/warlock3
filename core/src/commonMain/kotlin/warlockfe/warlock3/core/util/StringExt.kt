package warlockfe.warlock3.core.util

private val WHITESPACE_RUN = Regex("[ \t]+")

fun String.splitFirstWord(): Pair<String, String?> {
    val list = trim().split(WHITESPACE_RUN, limit = 2)
    return Pair(list[0], list.getOrNull(1))
}

fun String.firstArgument(): String {
    val args = parseArguments(this)
    return args.firstOrNull() ?: this
}

expect fun ByteArray.decodeWindows1252(
    offset: Int = 0,
    length: Int = this.size - offset,
): String

expect fun String.encodeWindows1252(): ByteArray
