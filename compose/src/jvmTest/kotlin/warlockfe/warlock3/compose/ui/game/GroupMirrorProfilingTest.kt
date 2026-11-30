package warlockfe.warlock3.compose.ui.game

import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import warlockfe.warlock3.compose.ui.window.ComposePanelState
import warlockfe.warlock3.core.client.PanelObject
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GroupMirrorProfilingTest {
    @AfterTest
    fun resetHooks() {
        GroupMirrorProfiling.onRecomposed = null
        GroupMirrorProfiling.onPanelUpdate = null
    }

    @Test
    fun aChangeToTheFlowReportsOneUpdateWithTheSiblingsName() =
        runBlocking {
            val calls = mutableListOf<String>()
            GroupMirrorProfiling.onPanelUpdate = { calls.add(it) }
            val flow = MutableStateFlow(1)
            val job = launch { GroupMirrorProfiling.watchPanel(flow) { "Bob" } }
            try {
                awaitCollectorStarted()
                flow.value = 2
                withTimeout(1000) { while (calls.size < 1) kotlinx.coroutines.yield() }
                assertEquals(listOf("Bob"), calls)
            } finally {
                job.cancel()
            }
        }

    @Test
    fun theValuePresentWhenCollectionStartsIsNotAnUpdate() =
        runBlocking {
            val calls = mutableListOf<String>()
            GroupMirrorProfiling.onPanelUpdate = { calls.add(it) }
            val flow = MutableStateFlow(1)
            val job = launch { GroupMirrorProfiling.watchPanel(flow) { "Bob" } }
            try {
                awaitCollectorStarted()
                kotlinx.coroutines.yield()
                assertEquals(emptyList(), calls)
            } finally {
                job.cancel()
            }
        }

    @Test
    fun twoChangesReportTwoUpdates() =
        runBlocking {
            val calls = mutableListOf<String>()
            GroupMirrorProfiling.onPanelUpdate = { calls.add(it) }
            val flow = MutableStateFlow(1)
            val job = launch { GroupMirrorProfiling.watchPanel(flow) { "Bob" } }
            try {
                awaitCollectorStarted()
                flow.value = 2
                withTimeout(1000) { while (calls.size < 1) kotlinx.coroutines.yield() }
                flow.value = 3
                withTimeout(1000) { while (calls.size < 2) kotlinx.coroutines.yield() }
                assertEquals(listOf("Bob", "Bob"), calls)
            } finally {
                job.cancel()
            }
        }

    @Test
    fun anUnknownNameIsReportedAsAnEmptyString() =
        runBlocking {
            val calls = mutableListOf<String>()
            GroupMirrorProfiling.onPanelUpdate = { calls.add(it) }
            val flow = MutableStateFlow(1)
            val job = launch { GroupMirrorProfiling.watchPanel(flow) { null } }
            try {
                awaitCollectorStarted()
                flow.value = 2
                withTimeout(1000) { while (calls.size < 1) kotlinx.coroutines.yield() }
                assertEquals(listOf(""), calls)
            } finally {
                job.cancel()
            }
        }

    @Test
    fun aNullFlowReturnsAtOnceAndReportsNothing() =
        runBlocking {
            val calls = mutableListOf<String>()
            GroupMirrorProfiling.onPanelUpdate = { calls.add(it) }
            GroupMirrorProfiling.watchPanel(null) { "x" }
            assertEquals(emptyList(), calls)
        }

    @Test
    fun theHooksAreOptional() =
        runBlocking {
            GroupMirrorProfiling.onRecomposed = null
            GroupMirrorProfiling.onPanelUpdate = null
            val flow = MutableStateFlow(1)
            val job = launch { GroupMirrorProfiling.watchPanel(flow) { "Bob" } }
            try {
                awaitCollectorStarted()
                flow.value = 2
                kotlinx.coroutines.yield()
                GroupMirrorProfiling.recomposed()
            } finally {
                job.cancel()
            }
        }

    @Test
    fun recomposedCallsTheHookOncePerCall() =
        runBlocking {
            var count = 0
            GroupMirrorProfiling.onRecomposed = { count++ }
            GroupMirrorProfiling.recomposed()
            GroupMirrorProfiling.recomposed()
            GroupMirrorProfiling.recomposed()
            assertEquals(3, count)
        }

    @Test
    fun aRealPanelsObjectsFlowReportsAChange() =
        runBlocking {
            val calls = mutableListOf<String>()
            GroupMirrorProfiling.onPanelUpdate = { calls.add(it) }
            val panel = ComposePanelState("p")
            val job = launch { GroupMirrorProfiling.watchPanel(panel.objects) { "Bob" } }
            try {
                awaitCollectorStarted()
                panel.setObject(label("m1", "none"))
                panel.updateState()
                withTimeout(1000) { while (calls.size < 1) kotlinx.coroutines.yield() }
                assertEquals(listOf("Bob"), calls)
            } finally {
                job.cancel()
            }
        }

    private suspend fun awaitCollectorStarted() {
        // Give the collector a chance to subscribe before we mutate the flow.
        var spins = 0
        while (spins < 100) {
            kotlinx.coroutines.yield()
            spins++
        }
    }

    private fun label(
        id: String,
        value: String,
    ): PanelObject =
        PanelObject.Label(
            id = id,
            value = value,
            justify = warlockfe.warlock3.core.client.PanelJustify.Left,
            left = null,
            top = null,
            width = null,
            height = null,
            align = null,
            topAnchor = null,
            leftAnchor = null,
            tooltip = null,
        )
}
