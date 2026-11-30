package warlockfe.warlock3.app

internal enum class Transition { RAISED, CLEARED }

/** Entry needs one bad sample. Exit needs clearAfter good samples in a row. Only transitions are returned. */
internal class AlertGate(
    private val clearAfter: Int = AlertThresholds.CLEAR_AFTER_SAMPLES,
) {
    var raised = false
        private set
    private var goodStreak = 0

    fun update(bad: Boolean): Transition? {
        if (bad) {
            goodStreak = 0
            if (raised) return null
            raised = true
            return Transition.RAISED
        }
        if (!raised) return null
        goodStreak++
        if (goodStreak < clearAfter) return null
        raised = false
        goodStreak = 0
        return Transition.CLEARED
    }
}
