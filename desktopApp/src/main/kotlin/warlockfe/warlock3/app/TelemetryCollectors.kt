package warlockfe.warlock3.app

/** The only list of collectors. Each P2 collector adds one `register...(registry)` line here. */
internal fun registerDefaultCollectors(registry: MetricRegistry) {
    // Empty until the process CPU collector lands. Registering costs nothing: readers run only on a sample.
}
