package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import javax.management.NotificationEmitter
import javax.management.NotificationListener
import javax.management.openmbean.CompositeData

internal const val POST_GC_HISTORY = 10
private const val MB_BYTES = 1024.0 * 1024.0

internal class PostGcLiveSet(
    registry: MetricRegistry,
) {
    private val recent = ArrayDeque<Double>()
    private val pauses = registry.histogram("gc.pauseMs")

    @Synchronized
    fun onCollection(
        heapUsedAfterBytes: Long,
        pauseMs: Double,
    ) {
        recent.addLast(heapUsedAfterBytes / MB_BYTES)
        while (recent.size > POST_GC_HISTORY) recent.removeFirst()
        pauses.record(pauseMs)
    }

    @Synchronized fun latestMb(): Double? = recent.lastOrNull()

    @Synchronized fun historyMb(): JsonArray = JsonArray(recent.map { JsonPrimitive(it) })
}

/** Returns false when no GC source can deliver notifications (the capability is then false and the gauges are null). */
internal fun attachGcNotifications(live: PostGcLiveSet): Boolean {
    val heapPoolNames =
        ManagementFactory
            .getMemoryPoolMXBeans()
            .filter { it.type == MemoryType.HEAP }
            .map { it.name }
            .toSet()
    var attached = false
    for (bean in ManagementFactory.getGarbageCollectorMXBeans()) {
        val emitter = bean as? NotificationEmitter ?: continue
        val listener =
            NotificationListener { notification, _ ->
                if (notification.type !=
                    com.sun.management.GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION
                ) {
                    return@NotificationListener
                }
                val data = notification.userData as? CompositeData ?: return@NotificationListener
                val info =
                    com.sun.management.GarbageCollectionNotificationInfo
                        .from(data) ?: return@NotificationListener
                val gc = info.gcInfo ?: return@NotificationListener
                val used =
                    gc.memoryUsageAfterGc
                        .filterKeys { it in heapPoolNames }
                        .values
                        .sumOf { it.used }
                live.onCollection(used, gc.duration.toDouble())
            }
        emitter.addNotificationListener(listener, null, null)
        attached = true
    }
    return attached
}

internal fun registerPostGcLiveSet(
    registry: MetricRegistry,
    attach: (PostGcLiveSet) -> Boolean = ::attachGcNotifications,
): PostGcLiveSet {
    val live = PostGcLiveSet(registry)
    registry.declareCapability("postGcLiveSet", attach(live))
    registry.gauge("heap.postGcLiveMb") { live.latestMb() }
    registry.jsonGauge("heap.postGcLiveHistoryMb") { live.historyMb() }
    return live
}
