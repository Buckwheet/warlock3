package warlockfe.warlock3.compose.ui.game

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import warlockfe.warlock3.compose.ui.window.ComposePanelState
import warlockfe.warlock3.core.client.PanelObject
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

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
            val inner = MutableStateFlow(1)
            val started = CompletableDeferred<Unit>()
            val flow = inner.onStart { started.complete(Unit) }
            val job = launch { GroupMirrorProfiling.watchPanel(flow) { "Bob" } }
            try {
                started.await()
                inner.value = 2
                withTimeout(1000) { while (calls.size < 1) yield() }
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
            val inner = MutableStateFlow(1)
            val started = CompletableDeferred<Unit>()
            val flow = inner.onStart { started.complete(Unit) }
            val job = launch { GroupMirrorProfiling.watchPanel(flow) { "Bob" } }
            try {
                started.await()
                yield()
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
            val inner = MutableStateFlow(1)
            val started = CompletableDeferred<Unit>()
            val flow = inner.onStart { started.complete(Unit) }
            val job = launch { GroupMirrorProfiling.watchPanel(flow) { "Bob" } }
            try {
                started.await()
                inner.value = 2
                withTimeout(1000) { while (calls.size < 1) yield() }
                inner.value = 3
                withTimeout(1000) { while (calls.size < 2) yield() }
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
            val inner = MutableStateFlow(1)
            val started = CompletableDeferred<Unit>()
            val flow = inner.onStart { started.complete(Unit) }
            val job = launch { GroupMirrorProfiling.watchPanel(flow) { null } }
            try {
                started.await()
                inner.value = 2
                withTimeout(1000) { while (calls.size < 1) yield() }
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
            val inner = MutableStateFlow(1)
            val started = CompletableDeferred<Unit>()
            val flow = inner.onStart { started.complete(Unit) }
            val job = launch { GroupMirrorProfiling.watchPanel(flow) { "Bob" } }
            try {
                started.await()
                inner.value = 2
                yield()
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
            val started = CompletableDeferred<Unit>()
            val flow = panel.objects.onStart { started.complete(Unit) }
            val job = launch { GroupMirrorProfiling.watchPanel(flow) { "Bob" } }
            try {
                started.await()
                panel.setObject(label("m1", "none"))
                panel.updateState()
                withTimeout(1000) { while (calls.size < 1) yield() }
                assertEquals(listOf("Bob"), calls)
            } finally {
                job.cancel()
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
