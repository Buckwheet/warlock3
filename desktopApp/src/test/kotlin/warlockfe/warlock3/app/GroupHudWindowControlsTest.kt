package warlockfe.warlock3.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GroupHudWindowControlsTest {
    @Test
    fun `toggleAlwaysOnTop flips alwaysOnTop true and back to false`() {
        val controls = GroupHudWindowControls(onMinimizeAction = {}, onCloseAction = {})
        assertFalse(controls.alwaysOnTop)

        controls.toggleAlwaysOnTop()
        assertTrue(controls.alwaysOnTop)

        controls.toggleAlwaysOnTop()
        assertFalse(controls.alwaysOnTop)
    }

    @Test
    fun `initialAlwaysOnTop seeds the state`() {
        val controls =
            GroupHudWindowControls(
                initialAlwaysOnTop = true,
                onMinimizeAction = {},
                onCloseAction = {},
            )
        assertTrue(controls.alwaysOnTop)

        controls.toggleAlwaysOnTop()
        assertFalse(controls.alwaysOnTop)
    }

    @Test
    fun `minimize invokes onMinimizeAction`() {
        var minimizeCalls = 0
        var closeCalls = 0
        val controls =
            GroupHudWindowControls(
                onMinimizeAction = { minimizeCalls++ },
                onCloseAction = { closeCalls++ },
            )

        controls.minimize()

        assertEquals(1, minimizeCalls)
        assertEquals(0, closeCalls)
    }

    @Test
    fun `close invokes onCloseAction`() {
        var minimizeCalls = 0
        var closeCalls = 0
        val controls =
            GroupHudWindowControls(
                onMinimizeAction = { minimizeCalls++ },
                onCloseAction = { closeCalls++ },
            )

        controls.close()

        assertEquals(0, minimizeCalls)
        assertEquals(1, closeCalls)
    }
}
