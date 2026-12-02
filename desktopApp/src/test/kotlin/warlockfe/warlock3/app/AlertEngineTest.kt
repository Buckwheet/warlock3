package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal class FakeDetector(
    override val code: String,
    private val script: (Int) -> Verdict?,
) : Detector {
    var calls = 0
        private set
    private var n = 0

    override fun judge(input: DetectorInput): Verdict? {
        calls++
        return script(n++)
    }
}

private fun badVerdict(
    suggestion: String = "fix it",
    severity: AlertSeverity = AlertSeverity.WARN,
) = Verdict(true, severity, buildJsonObject { put("bad", true) }, suggestion)

private fun goodVerdict(suggestion: String = "all good") =
    Verdict(false, AlertSeverity.INFO, buildJsonObject { put("bad", false) }, suggestion)

private fun input(seq: Long) = testDetectorInput(seq, seq * 1000)

class AlertEngineTest {
    @Test
    fun `a bad run raises once and clears once when it recovers`() {
        val d = FakeDetector("A") { if (it == 0) badVerdict() else goodVerdict() }
        val engine = AlertEngine(listOf(d))
        val events = mutableListOf<TelemetryAlert>()
        events += engine.onSample(input(1)) // bad -> RAISED
        events += engine.onSample(input(2)) // bad -> nothing
        events += engine.onSample(input(3)) // good, streak 1 -> nothing
        events += engine.onSample(input(4)) // good, streak 2 -> CLEARED
        assertEquals(listOf(AlertState.RAISED, AlertState.CLEARED), events.map { it.state })
        assertEquals(1, events.count { it.state == AlertState.RAISED })
        assertEquals(0, engine.activeAlerts().size)
    }

    @Test
    fun `a null verdict neither raises nor clears`() {
        val d = FakeDetector("A") { if (it == 0) badVerdict() else null }
        val engine = AlertEngine(listOf(d))
        engine.onSample(input(1))
        val events = (2..6).map { engine.onSample(input(it.toLong())) }.flatten()
        assertTrue(events.none { it.state == AlertState.CLEARED })
        assertEquals(1, engine.activeAlerts().size)
    }

    @Test
    fun `a steady bad run keeps its alert and emits nothing on later ticks`() {
        val d = FakeDetector("A") { badVerdict() }
        val engine = AlertEngine(listOf(d))
        assertEquals(1, engine.onSample(input(1)).size)
        assertTrue(engine.onSample(input(2)).isEmpty())
        assertTrue(engine.onSample(input(3)).isEmpty())
        assertEquals(1, engine.activeAlerts().size)
    }

    @Test
    fun `a throwing detector is silent and the others still run`() {
        val a = FakeDetector("A") { throw RuntimeException("boom") }
        val b = FakeDetector("B") { badVerdict() }
        val engine = AlertEngine(listOf(a, b))
        val events = engine.onSample(input(1))
        assertEquals(listOf("B"), events.map { it.code })
        assertEquals(1, a.calls)
        assertEquals(listOf("B"), engine.activeAlerts().map { it.code })
    }

    @Test
    fun `two detectors with the same code do not clear each other`() {
        val a = FakeDetector("X") { if (it == 0) badVerdict("A bad") else goodVerdict() }
        val b = FakeDetector("X") { badVerdict("B bad") }
        val engine = AlertEngine(listOf(a, b))
        engine.onSample(input(1)) // both bad
        engine.onSample(input(2)) // A good streak 1, B bad
        engine.onSample(input(3)) // A good streak 2 -> CLEARED, B bad
        // A's CLEARED carries code X, but B must remain active
        val active = engine.activeAlerts()
        assertEquals(1, active.size)
        assertEquals("B bad", active[0].suggestion)
    }

    @Test
    fun `reset clears the gates and the active set`() {
        val d = FakeDetector("A") { badVerdict() }
        val engine = AlertEngine(listOf(d))
        engine.onSample(input(1))
        assertEquals(1, engine.activeAlerts().size)
        engine.reset()
        assertEquals(0, engine.activeAlerts().size)
        val events = engine.onSample(input(2))
        assertEquals(listOf(AlertState.RAISED), events.map { it.state })
    }

    @Test
    fun `a cleared alert keeps the raised severity and suggestion`() {
        val d = FakeDetector("A") { if (it == 0) badVerdict("keep me", AlertSeverity.CRITICAL) else goodVerdict() }
        val engine = AlertEngine(listOf(d))
        engine.onSample(input(1))
        engine.onSample(input(2))
        val cleared = engine.onSample(input(3)).first { it.state == AlertState.CLEARED }
        assertEquals(AlertSeverity.CRITICAL, cleared.severity)
        assertEquals("keep me", cleared.suggestion)
    }
}
