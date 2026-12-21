package warlockfe.warlock3.core.sge

data class SimuGameCredentials(
    val host: String,
    val port: Int,
    val key: String,
    val salLines: List<String> = emptyList(),
) {
    override fun toString(): String =
        "SimuGameCredentials(host=$host, port=$port, key=<redacted>, " +
            "salLines=<${salLines.size} entries>)"

    companion object {
        private const val MAX_SAL_LINES = 64

        private val salKeyPattern = Regex("[A-Z][A-Z0-9_]{0,31}")
        private val gamePattern = Regex("[A-Z0-9]{2,16}")
        private val gameCodePattern = Regex("[A-Z0-9]{2,8}")
        private val portPattern = Regex("[0-9]+")

        fun fromSgeProperties(properties: Map<String, String>): SimuGameCredentials? {
            if (properties.size > MAX_SAL_LINES) return null

            if (properties.any { (name, value) ->
                    !salKeyPattern.matches(name) ||
                        value.any { it == '\r' || it == '\n' || it == '\u0000' }
                }
            ) {
                return null
            }

            val host = properties["GAMEHOST"] ?: return null
            val portValue = properties["GAMEPORT"] ?: return null
            val key = properties["KEY"] ?: return null
            val game = properties["GAME"] ?: return null
            val gameCode = properties["GAMECODE"] ?: return null

            if (host.isBlank() || key.isBlank()) return null
            if (!gamePattern.matches(game)) return null
            if (!gameCodePattern.matches(gameCode)) return null
            if (!portPattern.matches(portValue)) return null

            val port = portValue.toIntOrNull() ?: return null
            if (port !in 1..65535) return null

            return SimuGameCredentials(
                host = host,
                port = port,
                key = key,
                salLines = properties.map { (name, value) -> "$name=$value" },
            )
        }
    }
}
