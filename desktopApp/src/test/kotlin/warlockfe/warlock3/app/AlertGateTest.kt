package warlockfe.warlock3.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AlertGateTest {
    @Test
    fun `a bad sample raises once`() {
        val gate = AlertGate()
        assertEquals(Transition.RAISED, gate.update(true))
        assertTrue(gate.raised)
    }

    @Test
    fun `a run of bad samples raises once only`() {
        val gate = AlertGate()
        val transitions = (1..10).mapNotNull { gate.update(true) }
        assertEquals(listOf(Transition.RAISED), transitions)
        assertTrue(gate.raised)
    }

    @Test
    fun `good samples clear once, after the configured streak`() {
        val gate = AlertGate()
        assertEquals(Transition.RAISED, gate.update(true))
        val transitions = (1..AlertThresholds.CLEAR_AFTER_SAMPLES).map { gate.update(false) }
        // absence: no CLEARED before the configured streak
        assertTrue(transitions.dropLast(1).all { it == null })
        // presence: last good sample returns CLEARED
        assertEquals(Transition.CLEARED, transitions.last())
        assertFalse(gate.raised)
    }

    @Test
    fun `one good sample between bad samples does not clear`() {
        val gate = AlertGate()
        gate.update(true)
        assertNull(gate.update(false))
        assertNull(gate.update(true))
        assertTrue(gate.raised)
    }

    @Test
    fun `a bad sample restarts the good streak`() {
        val gate = AlertGate()
        gate.update(true)
        val almost = AlertThresholds.CLEAR_AFTER_SAMPLES - 1
        repeat(almost) { assertNull(gate.update(false)) }
        gate.update(true)
        // absence: without the reset these almost-enough good samples would add to the earlier ones and clear
        repeat(almost) { assertNull(gate.update(false)) }
        assertTrue(gate.raised)
        assertEquals(Transition.CLEARED, gate.update(false))
    }

    @Test
    fun `good samples while not raised do nothing`() {
        val gate = AlertGate()
        val transitions = (1..5).map { gate.update(false) }
        assertTrue(transitions.all { it == null })
    }

    @Test
    fun `a second clear needs a new raise`() {
        val gate = AlertGate()
        gate.update(true)
        repeat(AlertThresholds.CLEAR_AFTER_SAMPLES) { gate.update(false) }
        assertNull(gate.update(false))
        assertEquals(Transition.RAISED, gate.update(true))
    }
}
