package warlockfe.warlock3.app

/** The only list of detectors. Each detector slice adds one line here. */
internal fun defaultDetectors(): List<Detector> =
    listOf(
        leakSuspectDetector(),
        offHeapGrowthDetector(),
        handlesGrowingDetector(),
        ThreadsGrowingDetector(),
        HeapNearMaxDetector(),
        CpuSustainedDetector(),
        GcThrashDetector(),
        ParseSlowDetector(),
        StallBurstDetector(),
        UiFrozenDetector(),
        TelemetryDegradedDetector(),
    )
