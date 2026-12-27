import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import warlockfe.warlock3.compose.model.LiteralHighlight
import warlockfe.warlock3.compose.model.LiteralIgnore
import warlockfe.warlock3.compose.model.RegexHighlight
import warlockfe.warlock3.compose.model.ViewHighlight
import warlockfe.warlock3.compose.model.ViewIgnore
import warlockfe.warlock3.compose.ui.window.ComposeTextStream
import warlockfe.warlock3.compose.ui.window.LineRenderCache
import warlockfe.warlock3.compose.ui.window.StreamDiagnostics
import warlockfe.warlock3.compose.ui.window.StreamImageLine
import warlockfe.warlock3.compose.ui.window.StreamLine
import warlockfe.warlock3.compose.ui.window.StreamTextLine
import warlockfe.warlock3.compose.ui.window.StreamWorkQueue
import warlockfe.warlock3.compose.ui.window.effectiveMaxLines
import warlockfe.warlock3.compose.ui.window.initialBufferCapacity
import warlockfe.warlock3.compose.ui.window.renderStreamLineContent
import warlockfe.warlock3.compose.ui.window.toStreamLineWithObserver
import warlockfe.warlock3.compose.util.HighlightIndex
import warlockfe.warlock3.compose.util.getEntireLineStyles
import warlockfe.warlock3.compose.util.highlight
import warlockfe.warlock3.compose.util.highlightWithObserver
import warlockfe.warlock3.compose.util.toAnnotatedString
import warlockfe.warlock3.core.prefs.models.AlterationEntity
import warlockfe.warlock3.core.prefs.models.IgnoreMatchMode
import warlockfe.warlock3.core.text.FontConfig
import warlockfe.warlock3.core.text.StyleDefinition
import warlockfe.warlock3.core.text.StyleLayer
import warlockfe.warlock3.core.text.StyledString
import warlockfe.warlock3.core.text.StyledStringLeaf
import warlockfe.warlock3.core.text.StyledStringSubstring
import warlockfe.warlock3.core.text.StyledStringVariable
import warlockfe.warlock3.core.text.WarlockStyle
import warlockfe.warlock3.core.text.toLayer
import warlockfe.warlock3.core.util.SoundPlayer
import warlockfe.warlock3.wrayth.util.CompiledAlteration
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Tests for [ComposeTextStream]'s displayed-line buffer: ordering, eviction at capacity, the
 * prompt/name filters, partial-line accumulation, component updates, and image lines.
 *
 * The stream does its work on a [StreamWorkQueue] (a FIFO channel drained by a single worker on
 * Dispatchers.Default). For the methods that submit directly, [Fixture.drain] queues a barrier op
 * after them and awaits it, so when it returns the prior ops have run. The two non-suspending
 * setters dispatch their rebuild through scope.launch, so those tests wait on the [lines] flow
 * reaching the expected state instead.
 */
class ComposeTextStreamTest {
    private object SilentSoundPlayer : SoundPlayer {
        override suspend fun playSound(filename: String): String? = null
    }

    private class Fixture(
        maxLines: Int = 1000,
        suppressPrompts: Boolean = false,
        showImages: Boolean = true,
        names: List<ViewHighlight> = emptyList(),
        val presets: MutableStateFlow<Map<String, StyleLayer>> = MutableStateFlow(emptyMap()),
        val highlights: MutableStateFlow<HighlightIndex> = MutableStateFlow(HighlightIndex(emptyList())),
        // MutableStateFlow (not a plain list) so tests can change the ignore list mid-test and observe
        // the retroactive re-filter.
        val ignores: MutableStateFlow<List<ViewIgnore>> = MutableStateFlow(emptyList()),
        val alterations: MutableStateFlow<List<CompiledAlteration>> = MutableStateFlow(emptyList()),
        soundPlayer: SoundPlayer = SilentSoundPlayer,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
    ) {
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val workQueue = StreamWorkQueue(scope)

        val namesFlow = MutableStateFlow(names)
        val monoFontFlow = MutableStateFlow<FontConfig?>(null)
        val presetsFlow = presets
        val highlightsFlow = highlights
        val alterationsFlow = alterations

        val stream =
            ComposeTextStream(
                id = "main",
                maxLines = maxLines,
                markLinks = false,
                showImages = showImages,
                showTimestamps = false,
                suppressPrompts = suppressPrompts,
                highlights = highlightsFlow,
                names = namesFlow,
                ignores = ignores,
                alterations = alterationsFlow,
                presets = presetsFlow,
                monoFont = monoFontFlow,
                soundPlayer = soundPlayer,
                workQueue = workQueue,
                scope = scope,
            )

        // The merge() collector re-renders the buffer whenever a styling flow replays its current
        // value at subscription, so wait for every styling collector to subscribe (and drain those
        // replays) before a test measures cache state.
        suspend fun awaitStylingCollectors(expectedSubscribers: Int = 1) {
            listOf(presetsFlow, monoFontFlow, highlightsFlow, alterationsFlow, ignores).forEach { flow ->
                flow.subscriptionCount.first { it >= expectedSubscribers }
            }
        }

        // FIFO barrier: awaits a marker queued after the prior direct submits, and (since publishing
        // is coalesced per drain batch) only returns once their output has been published, so reading
        // stream.lines.value afterward sees the result.
        suspend fun drain() {
            workQueue.awaitFlushed()
        }

        suspend fun awaitLines(predicate: (List<StreamLine>) -> Boolean): List<StreamLine> =
            withTimeout(5.seconds) { stream.lines.first(predicate) }

        // Holds the consumer in a blocker op so a burst's updates queue behind it; returns the gate.
        suspend fun blockConsumer(): CompletableDeferred<Unit> {
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            workQueue.submit("blocker") {
                started.complete(Unit)
                gate.await()
            }
            started.await()
            return gate
        }

        fun close() = scope.cancel()
    }

    private fun text(value: String): StyledString = StyledString(value)

    // A line that is some fixed text followed by a component reference, e.g. "hp: " + {hp}.
    private fun lineWithComponent(
        prefix: String,
        component: String,
    ): StyledString =
        StyledString(
            persistentListOf(
                StyledStringSubstring(prefix, persistentListOf()),
                StyledStringVariable(component, persistentListOf()),
            ),
        )

    // Text tagged with a named style, so a change to that style in the presets is observable.
    private fun styledWithStyle(
        value: String,
        styleName: String,
    ): StyledString = StyledString(persistentListOf(StyledStringSubstring(value, persistentListOf(WarlockStyle(styleName)))))

    // A whole-word literal highlight that styles the entire line, so applying it is observable via
    // entireLineStyle.
    private fun entireLineHighlight(literal: String): LiteralHighlight =
        LiteralHighlight(
            literal = literal,
            matchPartialWord = false,
            ignoreCase = true,
            style = StyleDefinition(entireLine = true, bold = true).toLayer(),
            sound = null,
        )

    private fun StyledString.renderLine(
        presets: Map<String, StyleLayer> = emptyMap(),
        components: Map<String, StyledString> = emptyMap(),
        highlightIndex: HighlightIndex = HighlightIndex(emptyList()),
        applyStyling: Boolean = false,
        onHighlighted: ((AnnotatedString) -> Unit)? = null,
    ): StreamTextLine =
        toStreamLineWithObserver(
            streamName = "main",
            showTimestamp = false,
            ignoreWhenBlank = false,
            serialNumber = 1,
            showWhenClosed = null,
            isPrompt = false,
            timestamp = Instant.fromEpochSeconds(0),
            highlightIndex = highlightIndex,
            alterations = emptyList(),
            presets = presets,
            monoFont = null,
            components = components,
            actionHandler = {},
            markLinks = false,
            applyStyling = applyStyling,
            onHighlighted = onHighlighted,
        )

    private fun String.leaf(styleName: String) = StyledStringSubstring(this, persistentListOf(WarlockStyle(styleName)))

    @OptIn(ExperimentalUuidApi::class)
    private fun replaceAlteration(
        pattern: String,
        result: String,
    ): CompiledAlteration =
        CompiledAlteration(
            AlterationEntity(
                id = Uuid.random(),
                characterId = "",
                pattern = pattern,
                sourceStream = null,
                destinationStream = null,
                result = result,
                ignoreCase = false,
                keepOriginal = false,
            ),
        )

    private fun List<StreamLine>.texts(): List<String?> = map { (it as StreamTextLine).text?.text }

    private fun List<StreamLine>.serials(): List<Long> = map { it.serialNumber }

    // The stream re-renders on changes to its styling inputs (presets/highlights/alterations) via
    // merge(flow.drop(1), ...), which skips each flow's replayed current value. If a test publishes a
    // change before the stream's collector has subscribed, that change *is* the replayed value and gets
    // dropped, so no re-render ever happens and awaitLines hangs to its timeout. The stream's collector
    // runs on Dispatchers.Default, whose scheduling can lag under CI load, so wait for the subscription
    // before mutating the flow to make the change deterministic.
    private suspend fun MutableStateFlow<*>.awaitSubscriber() {
        subscriptionCount.first { it > 0 }
    }

    private inline fun withFixture(
        maxLines: Int = 1000,
        suppressPrompts: Boolean = false,
        showImages: Boolean = true,
        names: List<ViewHighlight> = emptyList(),
        presets: MutableStateFlow<Map<String, StyleLayer>> = MutableStateFlow(emptyMap()),
        highlights: MutableStateFlow<HighlightIndex> = MutableStateFlow(HighlightIndex(emptyList())),
        ignores: MutableStateFlow<List<ViewIgnore>> = MutableStateFlow(emptyList()),
        alterations: MutableStateFlow<List<CompiledAlteration>> = MutableStateFlow(emptyList()),
        soundPlayer: SoundPlayer = SilentSoundPlayer,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
        block: (Fixture) -> Unit,
    ) {
        val fixture =
            Fixture(maxLines, suppressPrompts, showImages, names, presets, highlights, ignores, alterations, soundPlayer, dispatcher)
        try {
            block(fixture)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun appendsLinesInSerialOrder() =
        runBlocking {
            withFixture { f ->
                f.stream.appendLine(text("a"), ignoreWhenBlank = false, showWhenClosed = null)
                f.stream.appendLine(text("b"), ignoreWhenBlank = false, showWhenClosed = null)
                f.stream.appendLine(text("c"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()

                assertEquals(
                    listOf("a", "b", "c"),
                    f.stream.lines.value
                        .texts(),
                )
                assertEquals(
                    listOf(0L, 1L, 2L),
                    f.stream.lines.value
                        .serials(),
                )
            }
        }

    @Test
    fun evictsOldestLinesAtCapacity() =
        runBlocking {
            withFixture(maxLines = 3) { f ->
                repeat(5) { i ->
                    f.stream.appendLine(text("line$i"), ignoreWhenBlank = false, showWhenClosed = null)
                }
                f.drain()

                val lines = f.stream.lines.value
                assertEquals(3, lines.size)
                assertEquals(listOf("line2", "line3", "line4"), lines.texts())
                assertEquals(listOf(2L, 3L, 4L), lines.serials())
            }
        }

    // Exercises the displayBacking / displayStart / compactBacking machinery across many evictions.
    @Test
    fun evictionStaysCorrectOverManyLines() =
        runBlocking {
            withFixture(maxLines = 10) { f ->
                repeat(100) { i ->
                    f.stream.appendLine(text("l$i"), ignoreWhenBlank = false, showWhenClosed = null)
                }
                f.drain()

                val lines = f.stream.lines.value
                assertEquals(10, lines.size)
                assertEquals((90 until 100).map { "l$it" }, lines.texts())
                assertEquals((90L until 100L).toList(), lines.serials())
            }
        }

    @Test
    fun clearEmptiesTheBuffer() =
        runBlocking {
            withFixture { f ->
                f.stream.appendLine(text("a"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()
                assertEquals(1, f.stream.lines.value.size)

                f.stream.clear()
                f.drain()
                assertTrue(
                    f.stream.lines.value
                        .isEmpty(),
                )
            }
        }

    @Test
    fun setMaxLinesTrimsExistingBuffer() =
        runBlocking {
            withFixture(maxLines = 100) { f ->
                repeat(10) { i ->
                    f.stream.appendLine(text("l$i"), ignoreWhenBlank = false, showWhenClosed = null)
                }
                f.drain()
                assertEquals(10, f.stream.lines.value.size)

                f.stream.setMaxLines(3)
                f.drain()

                // Shrinking the cap trims to exactly maxLines, keeping the most recent lines.
                assertEquals(
                    listOf("l7", "l8", "l9"),
                    f.stream.lines.value
                        .texts(),
                )

                // A following append stays at the cap rather than overshooting to maxLines + 1.
                f.stream.appendLine(text("l10"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()
                assertEquals(
                    listOf("l8", "l9", "l10"),
                    f.stream.lines.value
                        .texts(),
                )
            }
        }

    @Test
    fun suppressPromptsFromConstructorHidesPromptLines() =
        runBlocking {
            withFixture(suppressPrompts = true) { f ->
                f.stream.appendLine(text("normal"), ignoreWhenBlank = false, showWhenClosed = null)
                f.stream.appendPartial(text(">"), isPrompt = true)
                f.drain()

                assertEquals(
                    listOf("normal"),
                    f.stream.lines.value
                        .texts(),
                )
            }
        }

    @Test
    fun togglingSuppressPromptsHidesThenShowsPrompt() =
        runBlocking {
            withFixture(suppressPrompts = false) { f ->
                f.stream.appendLine(text("normal"), ignoreWhenBlank = false, showWhenClosed = null)
                f.stream.appendPartial(text(">"), isPrompt = true)
                f.drain()
                assertEquals(
                    listOf("normal", ">"),
                    f.stream.lines.value
                        .texts(),
                )

                f.stream.setSuppressPrompts(true)
                assertEquals(listOf("normal"), f.awaitLines { it.size == 1 }.texts())

                f.stream.setSuppressPrompts(false)
                assertEquals(listOf("normal", ">"), f.awaitLines { it.size == 2 }.texts())
            }
        }

    @Test
    fun nameFilterShowsOnlyMatchingLines() =
        runBlocking {
            val orc = LiteralHighlight(literal = "orc", matchPartialWord = false, ignoreCase = true, style = null, sound = null)
            withFixture(names = listOf(orc)) { f ->
                f.stream.appendLine(text("an orc appears"), ignoreWhenBlank = false, showWhenClosed = null)
                f.stream.appendLine(text("nothing here"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()
                assertEquals(2, f.stream.lines.value.size)

                f.stream.setNameFilter(true)
                assertEquals(listOf("an orc appears"), f.awaitLines { it.size == 1 }.texts())

                f.stream.setNameFilter(false)
                assertEquals(2, f.awaitLines { it.size == 2 }.size)
            }
        }

    @Test
    fun ignoredLinesAreHiddenAtAppendTime() =
        runBlocking {
            val ignores =
                MutableStateFlow<List<ViewIgnore>>(
                    listOf(LiteralIgnore(literal = "orc", mode = IgnoreMatchMode.CONTAINS, ignoreCase = true)),
                )
            withFixture(ignores = ignores) { f ->
                f.stream.appendLine(text("an orc appears"), ignoreWhenBlank = false, showWhenClosed = null)
                f.stream.appendLine(text("nothing here"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()

                // The matching line is hidden from the view but keeps its place in the buffer: the
                // shown neighbor still carries its original serial.
                assertEquals(
                    listOf("nothing here"),
                    f.stream.lines.value
                        .texts(),
                )
                assertEquals(
                    listOf(1L),
                    f.stream.lines.value
                        .serials(),
                )
                assertEquals(2, f.stream.retainedLineCount)
            }
        }

    @Test
    fun changingIgnoresHidesAndRestoresRetroactively() =
        runBlocking {
            withFixture { f ->
                f.stream.appendLine(text("an orc appears"), ignoreWhenBlank = false, showWhenClosed = null)
                f.stream.appendLine(text("nothing here"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()
                assertEquals(2, f.stream.lines.value.size)

                f.ignores.value = listOf(LiteralIgnore(literal = "orc", mode = IgnoreMatchMode.CONTAINS, ignoreCase = true))
                assertEquals(listOf("nothing here"), f.awaitLines { it.size == 1 }.texts())

                // Removing the ignore restores the hidden line, in serial order.
                f.ignores.value = emptyList()
                assertEquals(listOf("an orc appears", "nothing here"), f.awaitLines { it.size == 2 }.texts())
            }
        }

    @Test
    fun componentUpdateReevaluatesIgnores() =
        runBlocking {
            val ignores =
                MutableStateFlow<List<ViewIgnore>>(
                    listOf(LiteralIgnore(literal = "hidden", mode = IgnoreMatchMode.CONTAINS, ignoreCase = false)),
                )
            withFixture(ignores = ignores) { f ->
                f.stream.appendLine(lineWithComponent("status: ", "flag"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()
                assertEquals(
                    listOf("status: "),
                    f.stream.lines.value
                        .texts(),
                )

                // A component update that makes the rendered text match hides the line...
                f.stream.updateComponent("flag", text("hidden"))
                assertEquals(0, f.awaitLines { it.isEmpty() }.size)

                // ...and one that stops it matching brings the line back.
                f.stream.updateComponent("flag", text("ok"))
                assertEquals(listOf("status: ok"), f.awaitLines { it.size == 1 }.texts())
            }
        }

    @Test
    fun ignoredLineStillPlaysHighlightSound() =
        runBlocking {
            // Ignores are display-only: a line hidden by an ignore still triggers highlight sounds, so
            // an ignore plus a sound-carrying highlight works as a pure audio alert.
            val played = java.util.concurrent.CopyOnWriteArrayList<String>()
            val recorder =
                object : SoundPlayer {
                    override suspend fun playSound(filename: String): String? {
                        played.add(filename)
                        return null
                    }
                }
            val beeper = LiteralHighlight(literal = "orc", matchPartialWord = true, ignoreCase = true, style = null, sound = "beep.wav")
            val ignores =
                MutableStateFlow<List<ViewIgnore>>(
                    listOf(LiteralIgnore(literal = "orc", mode = IgnoreMatchMode.CONTAINS, ignoreCase = true)),
                )
            withFixture(
                highlights = MutableStateFlow(HighlightIndex(listOf(beeper))),
                ignores = ignores,
                soundPlayer = recorder,
            ) { f ->
                f.stream.appendLine(text("an orc appears"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()

                assertEquals(0, f.stream.lines.value.size)
                // The sound is played through scope.launch, so wait for it rather than assert directly.
                withTimeout(5.seconds) {
                    while (played.isEmpty()) delay(10)
                }
                assertEquals(listOf("beep.wav"), played.toList())
            }
        }

    private class RecordingSoundPlayer : SoundPlayer {
        val played = java.util.concurrent.CopyOnWriteArrayList<String>()
        private val first = kotlinx.coroutines.CompletableDeferred<String>()

        override suspend fun playSound(filename: String): String? {
            played.add(filename)
            first.complete(filename)
            return null
        }

        suspend fun awaitFirst(): String = withTimeout(5.seconds) { first.await() }
    }

    @Test
    fun noSoundHighlightsSkipsPlayback() =
        runBlocking {
            val recorder = RecordingSoundPlayer()
            val scheduler = TestCoroutineScheduler()
            // Matches "orc" with no sound; without the guard, playSound would still scan the list.
            val silent = LiteralHighlight(literal = "orc", matchPartialWord = true, ignoreCase = true, style = null, sound = null)
            val scans =
                java.util.concurrent.atomic
                    .AtomicInteger(0)
            withFixture(
                highlights = MutableStateFlow(HighlightIndex(listOf(silent))),
                soundPlayer = recorder,
                dispatcher = StandardTestDispatcher(scheduler),
            ) { f ->
                f.stream.onSoundScan = { scans.incrementAndGet() }
                scheduler.runCurrent()
                f.drain()
                assertFalse(f.stream.hasSoundHighlights)
                f.stream.appendLine(text("an orc appears"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()
                // Run pending playback tasks launched on scope before asserting none occurred.
                scheduler.runCurrent()
                assertEquals(0, scans.get())
                assertTrue(recorder.played.isEmpty())
            }
        }

    @Test
    fun appendPlaysSoundHighlightAddedBeforeCollectorRuns() =
        runBlocking {
            val recorder = RecordingSoundPlayer()
            val highlights = MutableStateFlow(HighlightIndex(emptyList()))
            val scheduler = TestCoroutineScheduler()
            withFixture(
                highlights = highlights,
                soundPlayer = recorder,
                dispatcher = StandardTestDispatcher(scheduler),
            ) { f ->
                // Let the collectors subscribe, then drain the rerenders they replay.
                scheduler.runCurrent()
                f.drain()
                assertFalse(f.stream.hasSoundHighlights)

                val beeper = LiteralHighlight(literal = "orc", matchPartialWord = true, ignoreCase = true, style = null, sound = "beep.wav")
                // The collector refreshes the flag on its own, before any append.
                highlights.value = HighlightIndex(listOf(beeper))
                scheduler.runCurrent()
                f.drain()
                assertTrue(f.stream.hasSoundHighlights)

                // Turn sounds off, then add one back with the collector paused: the append reaches the
                // work queue before the collector runs and must still see the new sound index.
                highlights.value = HighlightIndex(emptyList())
                scheduler.runCurrent()
                f.drain()
                assertFalse(f.stream.hasSoundHighlights)
                highlights.value = HighlightIndex(listOf(beeper))
                f.stream.appendLine(text("an orc appears"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()
                scheduler.runCurrent()
                assertEquals(listOf("beep.wav"), recorder.played.toList())
            }
        }

    @Test
    fun soundHighlightsEnablePlayback() =
        runBlocking {
            val recorder = RecordingSoundPlayer()
            val beeper = LiteralHighlight(literal = "orc", matchPartialWord = true, ignoreCase = true, style = null, sound = "beep.wav")
            withFixture(
                highlights = MutableStateFlow(HighlightIndex(listOf(beeper))),
                soundPlayer = recorder,
            ) { f ->
                assertTrue(f.stream.hasSoundHighlights)

                f.stream.appendLine(text("an orc appears"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()

                assertEquals("beep.wav", recorder.awaitFirst())
                assertEquals(listOf("beep.wav"), recorder.played.toList())
            }
        }

    @Test
    fun partialLineAccumulatesOnASingleSerial() =
        runBlocking {
            withFixture { f ->
                f.stream.appendPartial(text("hel"), isPrompt = false)
                f.stream.appendPartial(text("lo"), isPrompt = false)
                f.drain()
                assertEquals(
                    listOf("hello"),
                    f.stream.lines.value
                        .texts(),
                )
                assertEquals(
                    listOf(0L),
                    f.stream.lines.value
                        .serials(),
                )

                f.stream.appendPartialAndEol(text("!"))
                f.drain()
                assertEquals(
                    listOf("hello!"),
                    f.stream.lines.value
                        .texts(),
                )

                f.stream.appendLine(text("next"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()
                assertEquals(
                    listOf("hello!", "next"),
                    f.stream.lines.value
                        .texts(),
                )
                assertEquals(
                    listOf(0L, 1L),
                    f.stream.lines.value
                        .serials(),
                )
            }
        }

    // A single component value change must re-render every line that references it.
    @Test
    fun updateComponentRefreshesAllOccurrences() =
        runBlocking {
            withFixture { f ->
                repeat(3) { i ->
                    f.stream.appendLine(lineWithComponent("row$i ", "hp"), ignoreWhenBlank = false, showWhenClosed = null)
                }
                f.drain()
                assertEquals(
                    listOf("row0 ", "row1 ", "row2 "),
                    f.stream.lines.value
                        .texts(),
                )

                f.stream.updateComponent("hp", text("100"))
                f.drain()
                assertEquals(
                    listOf("row0 100", "row1 100", "row2 100"),
                    f.stream.lines.value
                        .texts(),
                )
            }
        }

    // Changing the presets must re-render lines that are already in the buffer, so a font/style change
    // is reflected without waiting for each line to be otherwise rebuilt. A style swap leaves the text
    // content unchanged, so this asserts on entireLineStyle (also derived from the presets at render
    // time) as a proxy for the baked-in styling that was previously stale.
    @Test
    fun presetChangeRerendersExistingLines() =
        runBlocking {
            val presets = MutableStateFlow(emptyMap<String, StyleLayer>())
            withFixture(presets = presets) { f ->
                f.awaitStylingCollectors()
                f.drain()
                f.stream.appendLine(styledWithStyle("a room", "roomName"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()
                assertEquals(
                    null,
                    (
                        f.stream.lines.value
                            .single() as StreamTextLine
                    ).entireLineStyle,
                )

                presets.awaitSubscriber()
                presets.value = mapOf("roomName" to StyleLayer(entireLine = true, weight = 700))
                val line =
                    f
                        .awaitLines { lines ->
                            (lines.singleOrNull() as? StreamTextLine)?.entireLineStyle != null
                        }.single() as StreamTextLine
                assertTrue(line.entireLineStyle!!.entireLine)
                assertEquals("a room", line.text?.text)
            }
        }

    // Changing the highlights must re-render lines already in the buffer (same staleness as presets).
    // An entire-line highlight is observable via entireLineStyle.
    @Test
    fun highlightChangeRerendersExistingLines() =
        runBlocking {
            val highlights = MutableStateFlow(HighlightIndex(emptyList()))
            withFixture(highlights = highlights) { f ->
                f.stream.appendLine(text("an orc appears"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()
                assertEquals(
                    null,
                    (
                        f.stream.lines.value
                            .single() as StreamTextLine
                    ).entireLineStyle,
                )

                highlights.awaitSubscriber()
                highlights.value = HighlightIndex(listOf(entireLineHighlight("orc")))
                val line =
                    f
                        .awaitLines { lines ->
                            (lines.singleOrNull() as? StreamTextLine)?.entireLineStyle != null
                        }.single() as StreamTextLine
                assertTrue(line.entireLineStyle!!.entireLine)
                assertEquals("an orc appears", line.text?.text)
            }
        }

    // Changing the alterations must re-render lines already in the buffer (same staleness as presets).
    // A replacement alteration is observable via the line's text.
    @Test
    fun alterationChangeRerendersExistingLines() =
        runBlocking {
            val alterations = MutableStateFlow(emptyList<CompiledAlteration>())
            withFixture(alterations = alterations) { f ->
                f.stream.appendLine(text("hello world"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()
                assertEquals(
                    listOf("hello world"),
                    f.stream.lines.value
                        .texts(),
                )

                alterations.awaitSubscriber()
                alterations.value = listOf(replaceAlteration(pattern = "world", result = "kotlin"))
                assertEquals(
                    listOf("hello kotlin"),
                    f.awaitLines { it.texts() == listOf("hello kotlin") }.texts(),
                )
            }
        }

    @Test
    fun imageLinesRespectMaxLines() =
        runBlocking {
            withFixture(maxLines = 3) { f ->
                repeat(5) { i ->
                    f.stream.appendResource("img$i.png")
                }
                f.drain()

                val lines = f.stream.lines.value
                assertEquals(3, lines.size)
                assertEquals(listOf("img2.png", "img3.png", "img4.png"), lines.map { (it as StreamImageLine).url })
            }
        }

    @Test
    fun imageLinesIgnoredWhenImagesDisabled() =
        runBlocking {
            withFixture(showImages = false) { f ->
                f.stream.appendResource("img.png")
                f.drain()
                assertTrue(
                    f.stream.lines.value
                        .isEmpty(),
                )
            }
        }

    // Streaming updates to a suppressed prompt must not surface it or throw (the line is never in the
    // displayed list, so replaceLineInView keeps hitting the filtered-out path).
    @Test
    fun streamingSuppressedPromptNeverAppears() =
        runBlocking {
            withFixture(suppressPrompts = true) { f ->
                f.stream.appendLine(text("normal"), ignoreWhenBlank = false, showWhenClosed = null)
                f.stream.appendPartial(text(">"), isPrompt = true)
                f.stream.appendPartial(text(" ready"), isPrompt = true)
                f.stream.appendPartial(text(">"), isPrompt = true)
                f.drain()

                assertEquals(
                    listOf("normal"),
                    f.stream.lines.value
                        .texts(),
                )
            }
        }

    // Monospace-flagged text (from `<output class="mono"/>`) renders in the monospace font family.
    // With a null character mono font it falls back to the generic FontFamily.Monospace.
    @Test
    fun monospaceFlaggedTextRendersMonospaceFont() =
        runBlocking {
            withFixture { f ->
                f.stream.appendLine(
                    StyledString("| a | b |").applyMonospace(),
                    ignoreWhenBlank = false,
                    showWhenClosed = null,
                )
                f.stream.appendLine(text("proportional"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()

                val lines = f.stream.lines.value
                val mono = lines[0] as StreamTextLine
                val plain = lines[1] as StreamTextLine
                assertEquals("| a | b |", mono.text?.text)
                assertTrue(
                    mono.text!!.spanStyles.any { it.item.fontFamily == FontFamily.Monospace },
                    "monospace line should carry a monospace span",
                )
                assertTrue(
                    plain.text!!.spanStyles.none { it.item.fontFamily == FontFamily.Monospace },
                    "plain line should not be monospace",
                )
            }
        }

    // Past capacity the buffer stops growing.
    @Test
    fun bufferStopsGrowingAtCapacity() =
        runBlocking {
            withFixture(maxLines = 4) { f ->
                repeat(44) { i ->
                    f.stream.appendLine(text("line$i"), ignoreWhenBlank = false, showWhenClosed = null)
                }
                f.drain()

                assertEquals(
                    listOf("line40", "line41", "line42", "line43"),
                    f.stream.lines.value
                        .texts(),
                )
            }
        }

    // A scrollback of zero or less used to mean an unbounded buffer. It is capped now, so the
    // buffer always has an end regardless of the setting.
    @Test
    fun effectiveMaxLinesIsAlwaysBounded() {
        assertEquals(2_000, effectiveMaxLines(2_000))
        assertEquals(1, effectiveMaxLines(1))
        assertEquals(1_000_000, effectiveMaxLines(1_000_000))
        // Past the cap, and the old "unbounded" values, all land on the cap.
        assertEquals(1_000_000, effectiveMaxLines(1_000_001))
        assertEquals(1_000_000, effectiveMaxLines(Int.MAX_VALUE))
        assertEquals(1_000_000, effectiveMaxLines(0))
        assertEquals(1_000_000, effectiveMaxLines(-1))
        assertEquals(1_000_000, effectiveMaxLines(Int.MIN_VALUE))
    }

    // A stream told it is unbounded still evicts, rather than growing with every line.
    @Test
    fun unboundedSettingStillTrimsTheBuffer() =
        runBlocking {
            withFixture(maxLines = 0) { f ->
                repeat(20) { i ->
                    f.stream.appendLine(text("line$i"), ignoreWhenBlank = false, showWhenClosed = null)
                }
                f.drain()

                assertEquals(20, f.stream.lines.value.size, "below the cap nothing is dropped")
            }
        }

    // The component index used to outlive the lines that registered it, growing for the life of the
    // connection on any stream carrying components. It is now pruned with the buffer.
    @Test
    fun componentIndexIsPrunedWithTheBuffer() =
        runBlocking {
            withFixture(maxLines = 4) { f ->
                repeat(40) { i ->
                    f.stream.appendLine(lineWithComponent("row$i ", "hp"), ignoreWhenBlank = false, showWhenClosed = null)
                }
                f.drain()

                assertEquals(4, f.stream.lines.value.size)
                assertEquals(
                    4,
                    f.stream.componentReferenceCount,
                    "component locations should be pruned along with the lines that registered them",
                )
            }
        }

    @Test
    fun initialBufferCapacityNeverAsksForAnOversizedOrNegativeArray() {
        assertEquals(2_000, initialBufferCapacity(2_000))
        assertEquals(4_096, initialBufferCapacity(4_096))
        // A deque allocates its initial capacity immediately, so a large buffer starts smaller and
        // grows rather than reserving the whole thing up front.
        assertEquals(4_096, initialBufferCapacity(1_000_000))
        assertEquals(4_096, initialBufferCapacity(Int.MAX_VALUE))
        // ArrayDeque(negative) throws, so these must never reach it.
        assertEquals(4_096, initialBufferCapacity(0))
        assertEquals(4_096, initialBufferCapacity(-1))
        assertEquals(4_096, initialBufferCapacity(Int.MIN_VALUE))
    }

    // A setting the deque constructor would reject (negative) or choke on (oversized) has to build a
    // working stream, not throw or allocate the whole buffer up front.
    @Test
    fun streamsBuildAndTrimForHostileSettings() =
        runBlocking {
            for (setting in listOf(-1, 0, Int.MAX_VALUE)) {
                withFixture(maxLines = setting) { f ->
                    repeat(5) { i ->
                        f.stream.appendLine(text("line$i"), ignoreWhenBlank = false, showWhenClosed = null)
                    }
                    f.drain()

                    assertEquals(5, f.stream.lines.value.size, "setting $setting should still buffer normally")
                }
            }
        }

    // A line can reference several components, so the index legitimately runs above the line count;
    // what matters is that it stays proportional to the buffer rather than to the session.
    @Test
    fun componentIndexCountsEveryReferenceOnALine() =
        runBlocking {
            withFixture(maxLines = 4) { f ->
                repeat(30) { i ->
                    f.stream.appendLine(
                        StyledString(
                            persistentListOf(
                                StyledStringSubstring("row$i ", persistentListOf()),
                                StyledStringVariable("hp", persistentListOf()),
                                StyledStringSubstring(" ", persistentListOf()),
                                StyledStringVariable("mana", persistentListOf()),
                            ),
                        ),
                        ignoreWhenBlank = false,
                        showWhenClosed = null,
                    )
                }
                f.drain()

                assertEquals(4, f.stream.lines.value.size)
                assertEquals(8, f.stream.componentReferenceCount, "two components on each of four buffered lines")
            }
        }

    // Pruning must not disturb the mapping from a component to the lines still buffered: an update
    // after eviction has to reach every remaining occurrence.
    @Test
    fun componentUpdatesReachRemainingLinesAfterEviction() =
        runBlocking {
            withFixture(maxLines = 3) { f ->
                repeat(10) { i ->
                    f.stream.appendLine(lineWithComponent("row$i ", "hp"), ignoreWhenBlank = false, showWhenClosed = null)
                }
                f.drain()
                f.stream.updateComponent("hp", text("42"))
                f.drain()

                assertEquals(
                    listOf("row7 42", "row8 42", "row9 42"),
                    f.stream.lines.value
                        .texts(),
                )
            }
        }

    // Wrayth skips buffering its debug stream while nothing displays it, and decides that on this.
    @Test
    fun hasSubscribersFollowsWhetherTheLinesAreCollected() =
        runBlocking {
            withFixture { f ->
                assertFalse(f.stream.hasSubscribers)
                val collector = launch(Dispatchers.Default) { f.stream.lines.collect {} }
                try {
                    f.stream.lines.awaitSubscriber()
                    assertTrue(f.stream.hasSubscribers)
                } finally {
                    collector.cancelAndJoin()
                }
                withTimeout(5.seconds) {
                    f.stream.lines.subscriptionCount
                        .first { it == 0 }
                }
                assertFalse(f.stream.hasSubscribers)
            }
        }

    // A preset map that records style lookups, so a test can observe whether a line was rendered.
    private class CountingStyleMap(
        private val delegate: Map<String, StyleLayer>,
    ) : Map<String, StyleLayer> by delegate {
        var lookups: Int = 0
            private set

        override fun get(key: String): StyleLayer? {
            lookups++
            return delegate[key]
        }

        override fun containsKey(key: String): Boolean {
            lookups++
            return delegate.containsKey(key)
        }
    }

    // Appending must not eagerly render or retain an AnnotatedString per buffered line. The preset
    // map records style lookups, so an implementation that renders each line eagerly (even if it
    // retains the result outside the cache) cannot pass this test.
    @Test
    fun appendingManyLinesDoesNotRenderOrCacheContent() =
        runBlocking {
            val scheduler = TestCoroutineScheduler()
            val presets = MutableStateFlow<Map<String, StyleLayer>>(CountingStyleMap(emptyMap()))
            withFixture(presets = presets, dispatcher = StandardTestDispatcher(scheduler)) { f ->
                val styleMap = presets.value as CountingStyleMap
                scheduler.runCurrent()
                f.drain()
                repeat(300) { i ->
                    f.stream.appendLine(styledWithStyle("line$i", "body"), ignoreWhenBlank = false, showWhenClosed = null)
                }
                f.drain()

                assertEquals(300, f.stream.lines.value.size)
                assertEquals(0, f.stream.renderCacheSize)
                assertEquals(0, styleMap.lookups, "appending must not render lines")

                val first =
                    f.stream.lines.value
                        .first() as StreamTextLine
                assertEquals("line0", first.text?.text)
                assertTrue(styleMap.lookups > 0, "the first .text read should render the line")
                assertEquals(1, f.stream.renderCacheSize)
            }
        }

    // Reading rendered text is cached, but the cache stays bounded by LineRenderCache's capacity.
    @Test
    fun renderingManyLinesKeepsTheRenderCacheBounded() =
        runBlocking {
            val scheduler = TestCoroutineScheduler()
            withFixture(dispatcher = StandardTestDispatcher(scheduler)) { f ->
                scheduler.runCurrent()
                f.drain()
                repeat(200) { i ->
                    f.stream.appendLine(text("line$i"), ignoreWhenBlank = false, showWhenClosed = null)
                }
                f.drain()

                val lines = f.stream.lines.value
                lines.forEachIndexed { i, line ->
                    assertEquals("line$i", (line as StreamTextLine).text?.text)
                }
                val size = f.stream.renderCacheSize
                assertTrue(size > 0, "rendering lines should populate the cache")
                assertTrue(
                    size <= LineRenderCache.DEFAULT_MAX_ENTRIES,
                    "render cache size $size must not exceed ${LineRenderCache.DEFAULT_MAX_ENTRIES}",
                )
            }
        }

    // A preset change invalidates cached renders so the next read of an existing line picks up the
    // new styling, rather than serving the previously cached (unstyled) result.
    @Test
    fun presetChangeInvalidatesRenderCacheAndRerendersExistingLine() =
        runBlocking {
            val scheduler = TestCoroutineScheduler()
            val presets = MutableStateFlow(emptyMap<String, StyleLayer>())
            withFixture(presets = presets, dispatcher = StandardTestDispatcher(scheduler)) { f ->
                // Run the collectors' initial emissions and drain their replays before populating
                // the cache, so no delayed startup invalidation can clear it mid-test.
                scheduler.runCurrent()
                f.drain()
                f.stream.appendLine(styledWithStyle("a room", "roomName"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()
                val first =
                    f.stream.lines.value
                        .single() as StreamTextLine
                assertNull(first.entireLineStyle)
                assertEquals(1, f.stream.renderCacheSize)

                presets.value = mapOf("roomName" to StyleLayer(entireLine = true, weight = 700))
                scheduler.runCurrent()
                f.drain()
                val updated =
                    f.stream.lines.value
                        .single() as StreamTextLine
                assertTrue(updated !== first)
                assertEquals(0, f.stream.renderCacheSize, "a styling change should invalidate cached renders")
                assertTrue(updated.entireLineStyle?.entireLine == true)
                assertEquals("a room", updated.text?.text)
                assertTrue(
                    updated.text!!.spanStyles.any { it.item.fontWeight?.weight == 700 },
                    "the re-rendered line should carry the updated preset weight",
                )
            }
        }

    // A highlight change likewise invalidates cached renders and re-renders existing lines.
    @Test
    fun highlightChangeInvalidatesRenderCacheAndRerendersExistingLine() =
        runBlocking {
            val scheduler = TestCoroutineScheduler()
            val highlights = MutableStateFlow(HighlightIndex(emptyList()))
            withFixture(highlights = highlights, dispatcher = StandardTestDispatcher(scheduler)) { f ->
                scheduler.runCurrent()
                f.drain()
                f.stream.appendLine(text("an orc appears"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()
                val first =
                    f.stream.lines.value
                        .single() as StreamTextLine
                assertNull(first.entireLineStyle)
                assertEquals(1, f.stream.renderCacheSize)

                highlights.value = HighlightIndex(listOf(entireLineHighlight("orc")))
                scheduler.runCurrent()
                f.drain()
                val updated =
                    f.stream.lines.value
                        .single() as StreamTextLine
                assertTrue(updated !== first)
                assertEquals(0, f.stream.renderCacheSize, "a highlight change should invalidate cached renders")
                assertTrue(updated.entireLineStyle?.entireLine == true)
                assertEquals("an orc appears", updated.text?.text)
            }
        }

    // A line retained from before clear() must not refill the render cache after invalidation: its
    // publication generation predates the clear, so reading it renders without caching.
    @Test
    fun readingARetainedLineAfterClearLeavesRenderCacheEmpty() =
        runBlocking {
            val scheduler = TestCoroutineScheduler()
            withFixture(dispatcher = StandardTestDispatcher(scheduler)) { f ->
                scheduler.runCurrent()
                f.drain()
                f.stream.appendLine(text("doomed"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()
                val retained =
                    f.stream.lines.value
                        .single() as StreamTextLine
                assertEquals("doomed", retained.text?.text)
                assertEquals(1, f.stream.renderCacheSize)

                f.stream.clear()
                f.drain()
                assertTrue(
                    f.stream.lines.value
                        .isEmpty(),
                )
                assertEquals(0, f.stream.renderCacheSize)

                assertEquals("doomed", retained.text?.text)
                assertEquals(0, f.stream.renderCacheSize, "a line published before clear() must not refill the cache")
            }
        }

    // Toggling timestamps changes the rendered line, so cached renders are invalidated and the
    // buffered lines republished.
    @Test
    fun showTimestampsChangeInvalidatesCacheAndRerendersExistingLine() =
        runBlocking {
            val scheduler = TestCoroutineScheduler()
            withFixture(dispatcher = StandardTestDispatcher(scheduler)) { f ->
                scheduler.runCurrent()
                f.drain()
                f.stream.appendLine(text("hello"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()
                val first =
                    f.stream.lines.value
                        .single() as StreamTextLine
                assertEquals("hello", first.text?.text)
                assertEquals(1, f.stream.renderCacheSize)

                f.stream.showTimestamps(true)
                scheduler.runCurrent()
                f.drain()
                val updated =
                    f.stream.lines.value
                        .single() as StreamTextLine
                assertTrue(updated !== first)
                assertEquals(0, f.stream.renderCacheSize, "a timestamp toggle should invalidate cached renders")
                assertTrue(updated.text?.text?.startsWith("hello [") == true)
            }
        }

    // Toggling link marking changes the rendered line, so cached renders are invalidated and the
    // buffered lines republished.
    @Test
    fun markLinksChangeInvalidatesCacheAndRerendersExistingLine() =
        runBlocking {
            val scheduler = TestCoroutineScheduler()
            withFixture(dispatcher = StandardTestDispatcher(scheduler)) { f ->
                scheduler.runCurrent()
                f.drain()
                f.stream.appendLine(text("visit http://example.com now"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()
                val first =
                    f.stream.lines.value
                        .single() as StreamTextLine
                assertTrue(first.text!!.getLinkAnnotations(0, first.text!!.length).isEmpty())
                assertEquals(1, f.stream.renderCacheSize)

                f.stream.setMarkLinks(true)
                scheduler.runCurrent()
                f.drain()
                val updated =
                    f.stream.lines.value
                        .single() as StreamTextLine
                assertTrue(updated !== first)
                assertEquals(0, f.stream.renderCacheSize, "a link marking toggle should invalidate cached renders")
                assertTrue(updated.text!!.getLinkAnnotations(0, updated.text!!.length).isNotEmpty())
            }
        }

    // Toggling styling changes the rendered line, so cached renders are invalidated and the buffered
    // lines republished.
    @Test
    fun applyStylingChangeInvalidatesCacheAndRerendersExistingLine() =
        runBlocking {
            val scheduler = TestCoroutineScheduler()
            val alterations = MutableStateFlow(listOf(replaceAlteration(pattern = "world", result = "kotlin")))
            withFixture(alterations = alterations, dispatcher = StandardTestDispatcher(scheduler)) { f ->
                scheduler.runCurrent()
                f.drain()
                f.stream.appendLine(text("hello world"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()
                val first =
                    f.stream.lines.value
                        .single() as StreamTextLine
                assertEquals("hello kotlin", first.text?.text)
                assertEquals(1, f.stream.renderCacheSize)

                f.stream.setApplyStyling(false)
                scheduler.runCurrent()
                f.drain()
                val updated =
                    f.stream.lines.value
                        .single() as StreamTextLine
                assertTrue(updated !== first)
                assertEquals(0, f.stream.renderCacheSize, "a styling toggle should invalidate cached renders")
                assertEquals("hello world", updated.text?.text)
            }
        }

    // Sound highlights still match and play from the line's plain source text, without rendering an
    // AnnotatedString for the line.
    @Test
    fun soundHighlightPlaysWithoutRenderingCachedContent() =
        runBlocking {
            val recorder = RecordingSoundPlayer()
            val beeper = LiteralHighlight(literal = "orc", matchPartialWord = true, ignoreCase = true, style = null, sound = "beep.wav")
            val scheduler = TestCoroutineScheduler()
            withFixture(
                highlights = MutableStateFlow(HighlightIndex(listOf(beeper))),
                soundPlayer = recorder,
                dispatcher = StandardTestDispatcher(scheduler),
            ) { f ->
                scheduler.runCurrent()
                f.drain()
                assertTrue(f.stream.hasSoundHighlights)
                f.stream.appendLine(text("an orc appears"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()
                scheduler.runCurrent()

                assertEquals(listOf("beep.wav"), recorder.played.toList())
                assertEquals(0, f.stream.renderCacheSize)
            }
        }

    // Timestamps are display-only: a whole-line ignore and an anchored sound highlight match the
    // line's source text even when timestamps are enabled.
    @Test
    fun filtersAndSoundsMatchSourceTextWithTimestampsEnabled() =
        runBlocking {
            val recorder = RecordingSoundPlayer()
            val ignores =
                MutableStateFlow<List<ViewIgnore>>(
                    listOf(LiteralIgnore(literal = "exact line", mode = IgnoreMatchMode.LINE, ignoreCase = true)),
                )
            val anchored =
                RegexHighlight(
                    regex = Regex("^exact line$", RegexOption.IGNORE_CASE),
                    styles = emptyMap(),
                    sound = "beep.wav",
                )
            val scheduler = TestCoroutineScheduler()
            withFixture(
                highlights = MutableStateFlow(HighlightIndex(listOf(anchored))),
                ignores = ignores,
                soundPlayer = recorder,
                dispatcher = StandardTestDispatcher(scheduler),
            ) { f ->
                scheduler.runCurrent()
                f.drain()
                f.stream.showTimestamps(true)
                f.stream.appendLine(text("exact line"), ignoreWhenBlank = false, showWhenClosed = null)
                f.drain()
                scheduler.runCurrent()

                assertEquals(listOf("beep.wav"), recorder.played.toList())
                assertEquals(0, f.stream.lines.value.size)
                assertEquals(0, f.stream.renderCacheSize)
            }
        }

    @Test
    fun entireLineStylesMatchOnlyEntireLineStylesAndPassThrough() {
        val variables = mapOf("hp" to StyledString(persistentListOf("100".leaf("hp"))))
        val hp = StyleLayer(entireLine = true, underline = true)
        val room = StyleLayer(entireLine = true, weight = 700)
        val matching = StyledString(persistentListOf("a ".leaf("roomName"), StyledStringVariable("hp", persistentListOf())))
        assertSame(emptyList<StyleDefinition>(), matching.getEntireLineStyles(variables, mapOf("hp" to StyleLayer(underline = true))))
        val expected = listOf(StyleDefinition(entireLine = true, bold = true), StyleDefinition(entireLine = true, underline = true))
        assertEquals(expected, matching.getEntireLineStyles(variables, mapOf("roomName" to room, "hp" to hp)))
        val preset = mapOf("roomName" to StyleLayer(weight = 700))
        var seen: AnnotatedString? = null
        val plain = styledWithStyle("a room", "roomName").renderLine(preset, applyStyling = true, onHighlighted = { seen = it })
        assertNull(plain.entireLineStyle)
        val span = plain.text!!.spanStyles.single()
        assertEquals("a room" to (0 to "a room".length), plain.text!!.text to (span.start to span.end))
        assertEquals(700, span.item.fontWeight?.weight)
        assertSame(seen, plain.text)
        val highlights = HighlightIndex(listOf(entireLineHighlight("a").copy(style = StyleLayer(entireLine = true, italic = true))))
        val merged = matching.renderLine(mapOf("roomName" to room, "hp" to hp), variables, highlights, true)
        assertTrue(merged.entireLineStyle!!.let { it.entireLine && it.bold && it.italic && it.underline })
        assertEquals("a 100", merged.text?.text)
    }

    @Test
    fun nonMatchingHighlightsAndPlainLinesAvoidCopying() {
        val annotated = AnnotatedString("a quiet room")
        val style = StyleLayer(weight = 700)
        val miss = HighlightIndex(listOf(RegexHighlight(Regex("wolf\\d+"), mapOf(0 to style), null)))
        assertSame(annotated, annotated.highlight(miss).text)
        assertSame(annotated, annotated.highlight(HighlightIndex(emptyList())).text)
        val hit = annotated.highlight(HighlightIndex(listOf(LiteralHighlight("quiet", false, true, style, null))))
        assertEquals(listOf(2 to 7), hit.text.spanStyles.map { it.start to it.end })
        val source = StringBuilder("a quiet ").append("room").toString()
        val plain = StyledString(source).toAnnotatedString(emptyMap(), emptyMap(), {})
        assertSame(source, plain.text)
        assertTrue(plain.spanStyles.isEmpty())
    }

    @Test
    fun appendsBatchAndInterveningOperationsStayOrdered() =
        runBlocking {
            withFixture { f ->
                f.awaitStylingCollectors()
                f.drain()
                val gate = f.blockConsumer()
                val labels = mutableListOf<String>()
                f.workQueue.onSubmit = { labels.add(it) }
                f.stream.appendPartial(text("> "), isPrompt = true)
                f.stream.appendPartial(text("ready"), isPrompt = true)
                f.stream.append("b")
                f.stream.appendPartial(text("hel"), isPrompt = false)
                f.stream.appendPartial(text("lo"), isPrompt = false)
                f.stream.appendPartialAndEol(text("!"))
                val bulk = 200
                repeat(bulk) { f.stream.append("bulk$it") }
                f.stream.clear()
                f.stream.append("c")
                f.stream.appendResource("http://example.com/pic.png")
                f.stream.append("d")
                assertTrue(labels.size <= (bulk + 10) / 8, "burst enqueued ${labels.size} ops for ${bulk + 10} updates")
                assertTrue(labels.dropLast(5).all { it == "append" }, "unexpected labels: $labels")
                assertEquals(listOf("append", "clear", "append", "resource", "append"), labels.takeLast(5))
                gate.complete(Unit)
                f.drain()
                val lines = f.stream.lines.value
                assertEquals(
                    listOf("c", "http://example.com/pic.png", "d"),
                    lines.map { (it as? StreamImageLine)?.url ?: (it as StreamTextLine).text?.text },
                )
                assertEquals(listOf(203L, 204L, 205L), lines.serials())
            }
        }

    @Test
    fun throwingAppendDoesNotAbandonQueuedOrLaterUpdates() =
        runBlocking {
            withFixture { f ->
                f.awaitStylingCollectors()
                f.drain()
                val gate = f.blockConsumer()
                val failed = CompletableDeferred<Unit>()
                var calls = 0
                f.stream.beforeUpdate = {
                    if (++calls == 2) {
                        failed.complete(Unit)
                        error("boom")
                    }
                }
                f.stream.append("before")
                f.stream.append("fail")
                f.stream.append("after")
                gate.complete(Unit)
                failed.await()
                f.stream.append("later")
                f.drain()
                assertEquals(
                    listOf("before", "after", "later"),
                    f.stream.lines.value
                        .texts(),
                )
            }
        }

    private suspend fun ComposeTextStream.append(value: String) = appendLine(text(value), ignoreWhenBlank = false, showWhenClosed = null)

    @Test
    fun appendDuringDrainEntersSeparateQueueOperation() =
        runBlocking {
            withFixture { f ->
                f.awaitStylingCollectors()
                f.drain()
                val gate = f.blockConsumer()
                val labels = Collections.synchronizedList(mutableListOf<String>())
                f.workQueue.onSubmit = { labels.add(it) }
                val duringSubmitted = CompletableDeferred<Unit>()
                var calls = 0
                f.stream.beforeUpdate = {
                    if (++calls == 1) {
                        runBlocking { f.stream.append("during") }
                        duringSubmitted.complete(Unit)
                    }
                }
                f.stream.append("a1")
                f.stream.append("a2")
                assertEquals(listOf("append"), labels.toList())
                gate.complete(Unit)
                withTimeout(5.seconds) { duringSubmitted.await() }
                f.drain()
                assertEquals(listOf("append", "append", "await-flush"), labels.toList())
                assertEquals(
                    listOf("a1", "a2", "during"),
                    f.stream.lines.value
                        .texts(),
                )
            }
        }

    @Test
    fun interleavedStreamsAndInterveningOpDoNotJoinNonTailBatch() =
        runBlocking {
            withFixture { f ->
                val other =
                    ComposeTextStream(
                        "other",
                        1000,
                        false,
                        true,
                        false,
                        false,
                        f.highlightsFlow,
                        f.namesFlow,
                        f.ignores,
                        f.alterationsFlow,
                        f.presetsFlow,
                        f.monoFontFlow,
                        SilentSoundPlayer,
                        f.workQueue,
                        f.scope,
                    )
                f.awaitStylingCollectors(expectedSubscribers = 2)
                f.drain()
                val gate = f.blockConsumer()
                val labels = Collections.synchronizedList(mutableListOf<String>())
                val order = Collections.synchronizedList(mutableListOf<String>())
                f.workQueue.onSubmit = { labels.add(it) }
                f.stream.beforeUpdate = { order.add("A") }
                other.beforeUpdate = { order.add("B") }
                f.stream.append("A1")
                f.stream.append("A2")
                other.append("B1")
                f.stream.append("A3")
                f.workQueue.submit("marker") { order.add("M") }
                f.stream.append("A4")
                f.stream.clear()
                f.stream.append("A5")
                assertEquals(listOf("append", "append", "append", "marker", "append", "clear", "append"), labels.toList())
                gate.complete(Unit)
                f.drain()
                assertEquals(listOf("A", "A", "B", "A", "M", "A", "A"), order.toList())
                assertEquals(
                    listOf("A5"),
                    f.stream.lines.value
                        .texts(),
                )
                assertEquals(listOf("B1"), other.lines.value.texts())
            }
        }

    @Test
    fun batchedBurstPublishesSnapshotWhileWorkRemainsQueued() =
        runBlocking {
            withFixture { f ->
                f.awaitStylingCollectors()
                f.drain()
                val gate = f.blockConsumer()
                val midBurst = CompletableDeferred<Int>()
                val resumeBurst = CompletableDeferred<Unit>()
                var calls = 0
                f.stream.beforeUpdate = {
                    if (++calls == 257) {
                        midBurst.complete(f.stream.lines.value.size)
                        runBlocking { withTimeout(5.seconds) { resumeBurst.await() } }
                    }
                }
                repeat(350) { f.stream.append("line$it") }
                gate.complete(Unit)
                val publishedMidBurst = withTimeout(5.seconds) { midBurst.await() }
                assertTrue(publishedMidBurst in 255..256, "expected periodic flush before burst finished, got $publishedMidBurst")
                resumeBurst.complete(Unit)
                f.drain()
                assertEquals(350, f.stream.lines.value.size)
            }
        }

    @Test
    fun slowLineTransformReportsParseSpikeFromTheLivePass() {
        val spikes = mutableListOf<Triple<Double, Int, Int>>()
        StreamDiagnostics.enabled = true
        StreamDiagnostics.onStreamParseSpike = { d, h, a -> spikes += Triple(d, h, a) }
        try {
            val marks = listOf(0, 6, 12, 18, 24, 30, 0, 1, 2, 3, 4, 5).map { it.milliseconds }
            var next = 0
            StyledString("a".repeat(1000)).renderStreamLineContent(
                streamName = "main",
                showTimestamp = false,
                ignoreWhenBlank = false,
                serialNumber = 1,
                timestamp = Instant.fromEpochSeconds(0),
                highlightIndex = HighlightIndex(List(2) { RegexHighlight(Regex("a+"), emptyMap(), null) }),
                alterations = List(3) { replaceAlteration("z$it", "x") },
                presets = emptyMap(),
                monoFont = null,
                components = emptyMap(),
                actionHandler = {},
                markLinks = false,
                applyStyling = true,
                now = { marks[next++] },
            )
            assertEquals(Triple(30.0, 2, 3), spikes.single())
        } finally {
            StreamDiagnostics.enabled = false
            StreamDiagnostics.onStreamParseSpike = null
        }
    }

    @Test
    fun regexOnlyHighlightsSkipTokenScanAndPreserveRuleOrder() {
        val wideStyle = StyleLayer(italic = true)
        val narrowStyle = StyleLayer(weight = 700)
        val missStyle = StyleLayer(underline = true)
        val regexIndex =
            HighlightIndex(
                listOf(
                    RegexHighlight(Regex("greater orc"), mapOf(0 to wideStyle), null),
                    RegexHighlight(Regex("orc"), mapOf(0 to narrowStyle), null),
                    RegexHighlight(Regex("dragon\\d+"), mapOf(0 to missStyle), null),
                ),
            )
        var scans = 0
        val hit = AnnotatedString("a greater orc appears").highlightWithObserver(regexIndex) { scans++ }
        assertEquals(0, scans, "regex-only highlights must not scan line word tokens")
        assertEquals(listOf(2 to 13, 10 to 13), hit.text.spanStyles.map { it.start to it.end })
        assertTrue(
            hit.text.spanStyles[0]
                .item.fontStyle != null,
        )
        assertEquals(
            700,
            hit.text.spanStyles[1]
                .item.fontWeight
                ?.weight,
        )

        val plain = AnnotatedString("a quiet room")
        val miss = plain.highlightWithObserver(regexIndex) { scans++ }
        assertEquals(0, scans)
        assertSame(plain, miss.text)

        val mixedNoTokenIndex =
            HighlightIndex(
                listOf(
                    RegexHighlight(Regex("orc"), mapOf(0 to narrowStyle), null),
                    LiteralHighlight("cat", matchPartialWord = true, ignoreCase = true, style = wideStyle, sound = null),
                    LiteralHighlight("/", matchPartialWord = false, ignoreCase = false, style = missStyle, sound = null),
                ),
            )
        val mixedHit = AnnotatedString("foo/bar category orc").highlightWithObserver(mixedNoTokenIndex) { scans++ }
        assertEquals(0, scans)
        assertEquals(listOf(17 to 20, 8 to 11, 3 to 4), mixedHit.text.spanStyles.map { it.start to it.end })

        val tokenFilteredIndex =
            HighlightIndex(
                listOf(
                    RegexHighlight(Regex("orc"), mapOf(0 to narrowStyle), null),
                    LiteralHighlight("greater", matchPartialWord = false, ignoreCase = true, style = wideStyle, sound = null),
                ),
            )
        val filteredHit = AnnotatedString("a greater orc").highlightWithObserver(tokenFilteredIndex) { scans++ }
        assertEquals(1, scans)
        assertEquals(listOf(10 to 13, 2 to 9), filteredHit.text.spanStyles.map { it.start to it.end })
    }
}
