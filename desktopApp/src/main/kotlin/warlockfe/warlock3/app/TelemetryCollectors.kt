package warlockfe.warlock3.app

/** The only list of collectors. Each P2 collector adds one `register...(registry)` line here. */
internal fun registerDefaultCollectors(registry: MetricRegistry) {
    registerProcessCpu(registry)
    registerTopThreadCpu(registry)
    registerPostGcLiveSet(registry)
    registerOffHeap(registry)
    registerBufferPools(registry)
    registerThreadGroups(registry)
    registerOpenHandles(registry)
    registerGcRate(registry)
}
