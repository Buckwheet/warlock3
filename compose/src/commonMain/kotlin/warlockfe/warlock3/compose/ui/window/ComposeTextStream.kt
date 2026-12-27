package warlockfe.warlock3.compose.ui.window

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import co.touchlab.kermit.Logger
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import warlockfe.warlock3.compose.model.LiteralHighlight
import warlockfe.warlock3.compose.model.RegexHighlight
import warlockfe.warlock3.compose.model.ViewHighlight
import warlockfe.warlock3.compose.model.ViewIgnore
import warlockfe.warlock3.compose.model.wordTokensOf
import warlockfe.warlock3.compose.util.AnnotatedStringHighlightResult
import warlockfe.warlock3.compose.util.HighlightIndex
import warlockfe.warlock3.compose.util.getEntireLineStyles
import warlockfe.warlock3.compose.util.highlight
import warlockfe.warlock3.compose.util.markLinks
import warlockfe.warlock3.compose.util.toAnnotatedString
import warlockfe.warlock3.compose.util.toSpanStyle
import warlockfe.warlock3.compose.util.toTimeString
import warlockfe.warlock3.core.client.WarlockAction
import warlockfe.warlock3.core.text.FontConfig
import warlockfe.warlock3.core.text.StyleLayer
import warlockfe.warlock3.core.text.StyledString
import warlockfe.warlock3.core.text.StyledStringSubstring
import warlockfe.warlock3.core.text.StyledStringVariable
import warlockfe.warlock3.core.text.flattenStyles
import warlockfe.warlock3.core.util.SoundPlayer
import warlockfe.warlock3.core.window.TextStream
import warlockfe.warlock3.core.window.getComponents
import warlockfe.warlock3.wrayth.util.CompiledAlteration
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import kotlin.time.TimeSource

class ComposeTextStream(
    override val id: String,
    private var maxLines: Int,
    @Volatile private var markLinks: Boolean,
    private var showImages: Boolean,
    @Volatile private var showTimestamps: Boolean,
    private var suppressPrompts: Boolean,
    private val highlights: StateFlow<HighlightIndex>,
    private val names: StateFlow<List<ViewHighlight>>,
    private val ignores: StateFlow<List<ViewIgnore>>,
    private val alterations: StateFlow<List<CompiledAlteration>>,
    private val presets: StateFlow<Map<String, StyleLayer>>,
    // The effective monospace font for this window (per-window override or the character default);
    // baked into monospace spans at render time, so a change re-renders the buffer like presets do.
    private val monoFont: StateFlow<FontConfig?>,
    private val soundPlayer: SoundPlayer,
    private val workQueue: StreamWorkQueue,
    private val scope: CoroutineScope,
) : TextStream,
    StreamWorkQueue.Flushable {
    // ArrayDeque so trimming the oldest line (removeAt(0)) once the buffer fills is O(1) rather than
    // the O(n) front shift of an ArrayList.
    //
    // Pre-sized through [initialBufferCapacity] rather than from the setting directly: the capacity
    // argument is allocated up front, so the raw value would let an oversized setting allocate that
    // array immediately, and a negative one throws outright.
    private val cacheLines = ArrayDeque<CachedLine?>(initialBufferCapacity(maxLines))
    private val finishedLines = ArrayDeque<StreamLine>(initialBufferCapacity(maxLines))

    // Retained buffer size including lines hidden by display filters, readable from any thread.
    @Volatile private var retainedCount = 0

    val retainedLineCount: Int get() = retainedCount

    // Seeded with an (empty) OffsetList rather than emptyList() so every value this flow ever holds
    // shares OffsetList's referential equality. emptyList() compares by content, which would make the
    // first published OffsetList equal to it (both empty) and let StateFlow swallow that emission.
    val lines = MutableStateFlow<List<StreamLine>>(OffsetList(persistentListOf(), 0))

    // Nothing collects `lines` unless a window is showing this stream, so the buffer (and the raw
    // XML line it would hold) can be skipped when nobody is watching.
    override val hasSubscribers: Boolean get() = lines.subscriptionCount.value > 0

    // The displayed lines are an append-only persistent list plus a logical start index. Once the
    // buffer fills, evicting the oldest displayed line (which happens on every newline) is then an
    // O(1) start bump rather than an O(n) front removal, while appends stay O(log n). The backing is
    // compacted once the dropped prefix grows large, amortizing that to O(1) per line.
    private var displayBacking: PersistentList<StreamLine> = persistentListOf()
    private var displayStart: Int = 0

    // Immutable snapshot replaced on each update: line rendering now runs on the UI thread (on a
    // cache miss), so it must not walk a map the work queue is mutating.
    @Volatile private var components: Map<String, StyledString> = emptyMap()

    // Lazily rendered line content, keyed by a per-line-version token so a replaced line (partial
    // update or component refresh) cannot reuse a stale entry. Guarded by [renderLock] because
    // [LineRenderCache] mutates its access-ordered map on reads while the work queue clears it.
    // Only brief map operations run under the lock; rendering happens outside it.
    private val renderCache = LineRenderCache<Any, StreamLineContent>()
    private val renderLock = RenderLock()

    // Bumped whenever [renderCache] is invalidated, so a render that started before a styling change
    // does not insert its now-stale result back into the cache. Guarded by [renderLock].
    private var renderGeneration = 0L

    private var nextSerialNumber = 0L
    private var removedLines = 0L

    // Set when the displayed lines changed but the new snapshot has not been emitted yet; the work
    // queue coalesces this into a single publish per drain batch (see publishLines/flush).
    private var pendingPublish = false

    // Appends are batched before the queue: consecutive updates join the open batch, whose one queued
    // op drains them. [submitMutex] orders enqueueing against intervening ops; [batchLock] guards list edits.
    private val submitMutex = Mutex()
    private val batchLock = RenderLock()
    private var openBatch: PendingBatch? = null

    @Volatile private var applyStyling: Boolean = true

    // The HighlightIndex that [hasSoundHighlights] was computed from, so an append that reaches the
    // work queue before the highlights collector's rerender still checks the current index instead
    // of a stale flag. Written only during construction and on the work queue afterwards.
    private var soundHighlightsIndex: HighlightIndex = highlights.value

    // True when at least one highlight in [soundHighlightsIndex] has a sound configured, so
    // doAppendLine can skip the highlight scan entirely on the common case where no sounds are set
    // up. Recomputed on the work queue whenever the index changes, so writes and reads are
    // serialized on the queue and the flag always describes the snapshot it was derived from.
    internal var hasSoundHighlights: Boolean = soundHighlightsIndex.highlights.any { it.sound != null }
        private set

    // Observational test seam: invoked when playSound scans the highlight list.
    @Volatile internal var onSoundScan: (() -> Unit)? = null

    /** Number of lazily rendered line contents currently cached. */
    internal val renderCacheSize: Int
        get() = renderLock.withLock { renderCache.size }

    private fun invalidateRenderCache() {
        renderLock.withLock {
            renderGeneration++
            renderCache.clear()
        }
    }

    // Must be called on the work queue (or during construction).
    private fun refreshSoundHighlights(index: HighlightIndex) {
        if (soundHighlightsIndex === index) return
        soundHighlightsIndex = index
        hasSoundHighlights = index.highlights.any { it.sound != null }
    }

    // When true, only lines that match a name in the names list are shown
    private var nameFilter: Boolean = false

    private var partialLine: StyledString? = null

    // Serial numbers of the buffered lines that reference each component, oldest first. A deque
    // rather than a set: appends go on the back and eviction drops from the front, so keeping it in
    // step with the buffer costs O(1) per line instead of rebuilding a whole set per occurrence.
    private val componentLocations = mutableMapOf<String, ArrayDeque<Long>>()

    var actionHandler: ((WarlockAction) -> Unit)? = null

    init {
        // Re-filter displayed lines whenever the names list changes
        names
            .onEach {
                if (nameFilter) {
                    submitStreamOp("namefilter") {
                        linesUpdated()
                    }
                }
            }.launchIn(scope)

        // Re-filter displayed lines whenever the ignore list changes. Only a re-filter, not a
        // re-render: ignores decide whether a line shows, never how it renders, so they stay out of
        // the merge() below. Lines stay in the buffer, so editing an ignore restores hidden lines.
        ignores
            .onEach {
                submitStreamOp("ignorefilter") {
                    linesUpdated()
                }
            }.launchIn(scope)

        // Re-render the buffer whenever a styling input (presets/fonts, highlights, or alterations)
        // changes. The cached lines bake all three into their AnnotatedStrings at append time, so
        // without this they keep the old styling until each line is otherwise rebuilt. These change
        // rarely (the user edits settings), so a full re-render of the buffer is acceptable. We also
        // re-render on each flow's replayed current value: at construction the buffer is empty so that
        // is a no-op, and rendering it (rather than dropping it) means a change that lands before this
        // collector subscribes is still applied instead of being swallowed as the replayed value.
        merge(
            presets.map { },
            monoFont.map { },
            highlights.map { },
            alterations.map { },
        ).onEach {
            submitStreamOp("rerender") {
                refreshSoundHighlights(highlights.value)
                rerenderAllLines()
            }
        }.launchIn(scope)
    }

    override suspend fun appendPartial(
        text: StyledString,
        isPrompt: Boolean,
    ) {
        enqueueUpdate(PendingUpdate.Partial(text, isPrompt))
    }

    override suspend fun appendPartialAndEol(text: StyledString) {
        enqueueUpdate(PendingUpdate.PartialAndEol(text))
    }

    // Adds to the open batch, or starts one and enqueues its single op before returning so later ops
    // and barriers see it first; while that op waits, compatible updates join it instead of enqueueing.
    private suspend fun enqueueUpdate(update: PendingUpdate) {
        submitMutex.withLock {
            val existing =
                batchLock.withLock {
                    val batch = openBatch
                    if (batch != null && batch.updates.size < MAX_UPDATES_PER_BATCH) {
                        batch.updates.addLast(update)
                        batch
                    } else {
                        // A full batch is closed; its already-queued op keeps what it collected.
                        if (batch != null) openBatch = null
                        null
                    }
                }
            if (existing != null) return
            val batch = PendingBatch()
            batch.updates.addLast(update)
            batchLock.withLock { openBatch = batch }
            try {
                workQueue.submit("append") {
                    runPendingBatch(batch)
                }
            } catch (e: Throwable) {
                batchLock.withLock { if (openBatch === batch) openBatch = null }
                throw e
            }
        }
    }

    // Enqueues a stream op in order with append batches by closing the open batch first.
    private suspend fun submitStreamOp(
        label: String,
        op: suspend () -> Unit,
    ) {
        submitMutex.withLock {
            batchLock.withLock { openBatch = null }
            workQueue.submit(label, op)
        }
    }

    // Runs one batch on the consumer, taking updates as they arrive until it is empty, then detaches it.
    private fun runPendingBatch(batch: PendingBatch) {
        while (true) {
            val update =
                batchLock.withLock {
                    if (batch.updates.isEmpty()) {
                        // Leave a newer open batch alone; only clear the one this op owns.
                        if (openBatch === batch) openBatch = null
                        null
                    } else {
                        batch.updates.removeFirst()
                    }
                } ?: return
            when (update) {
                is PendingUpdate.Partial -> {
                    doAppendPartial(update.text, update.isPrompt)
                }

                is PendingUpdate.PartialAndEol -> {
                    doAppendPartial(update.text, isPrompt = false)
                    partialLine = null
                }

                is PendingUpdate.Line -> {
                    // It's possible a component is added that is set prior
                    // I don't think this happens in DR, so it's probably OK that we don't handle that case.
                    partialLine = null
                    doAppendLine(update.text, update.ignoreWhenBlank, update.showWhenClosed, isPrompt = false)
                }
            }
        }
    }

    // Closes the open batch before an external queue op, so later updates start a batch behind it.
    internal suspend fun closePendingBatch() {
        submitMutex.withLock {
            batchLock.withLock { openBatch = null }
        }
    }

    private fun doAppendPartial(
        text: StyledString,
        isPrompt: Boolean,
    ) {
        if (partialLine == null) {
            partialLine = text
            doAppendLine(text = text, ignoreWhenBlank = false, showWhenClosed = null, isPrompt = isPrompt)
        } else {
            val serialNumber = finishedLines.last().serialNumber
            partialLine = partialLine!! + text
            addComponentLocations(text, serialNumber)
            val cachedLine =
                styledStringToCachedLine(
                    text = partialLine!!,
                    ignoreWhenBlank = false,
                    showWhenClosed = null,
                    isPrompt = isPrompt,
                )
            cacheLines[cacheLines.lastIndex] = cachedLine
            val newLine = cachedLineToStreamLine(cachedLine, serialNumber)
            finishedLines[finishedLines.lastIndex] = newLine
            applyViewChange(replaceLineInView(serialNumber, newLine))
        }
    }

    override suspend fun clear() {
        submitStreamOp("clear") {
            finishedLines.clear()
            retainedCount = 0
            partialLine = null
            componentLocations.clear()
            components = emptyMap()
            invalidateRenderCache()
            // Serial numbers deliberately keep counting. They are how the view tells a line that is
            // gone from a different line: a restart would put a fresh line below rows still
            // composed from the old buffer, which is what the selection clear and the height cache
            // both test against.
            removedLines = nextSerialNumber
            cacheLines.clear()
            linesUpdated()
        }
    }

    override suspend fun appendLine(
        text: StyledString,
        ignoreWhenBlank: Boolean,
        showWhenClosed: String?,
    ) {
        enqueueUpdate(PendingUpdate.Line(text, ignoreWhenBlank, showWhenClosed))
    }

    // Must be called from main thread
    private fun doAppendLine(
        text: StyledString,
        ignoreWhenBlank: Boolean,
        showWhenClosed: String?,
        isPrompt: Boolean,
    ) {
        val serialNumber = nextSerialNumber++
        addComponentLocations(text, serialNumber)
        val cachedLine = styledStringToCachedLine(text, ignoreWhenBlank, showWhenClosed, isPrompt)
        cacheLines.add(cachedLine)
        val line = cachedLineToStreamLine(cachedLine, serialNumber)
        finishedLines.add(line)
        removeLines()
        val highlightIndex = highlights.value
        refreshSoundHighlights(highlightIndex)
        if (hasSoundHighlights) {
            playSound(line.plainText, highlightIndex)
        }
        appendLineToView(line)
    }

    private fun addComponentLocations(
        text: StyledString,
        serialNumber: Long,
    ) {
        if (text.substrings.none { it is StyledStringVariable }) return
        text.getComponents().forEach { name ->
            val locations = componentLocations.getOrPut(name) { ArrayDeque() }
            // A partial line re-registers its serial every time it grows, and serials only ever
            // increase, so checking the tail is enough to keep this one entry per line.
            if (locations.lastOrNull() != serialNumber) {
                locations.addLast(serialNumber)
            }
        }
    }

    private fun styledStringToCachedLine(
        text: StyledString,
        ignoreWhenBlank: Boolean,
        showWhenClosed: String?,
        isPrompt: Boolean,
    ): CachedLine =
        CachedLine(
            text = text,
            timestamp = Clock.System.now(),
            ignoreWhenBlank = ignoreWhenBlank,
            showWhenClosed = showWhenClosed,
            isPrompt = isPrompt,
        )

    // Trim the buffer down to the cap. Callers append first, then trim, so this evicts the oldest
    // lines until at most [effectiveMaxLines] remain.
    //
    // Nothing here defers to a selection anchored in the lines being dropped: the buffer has to stay
    // bounded, so the selection is what gives way. The view drops it when the front of the buffer
    // moves - see the selection effect in WindowViewScaffold for why it has to.
    private fun removeLines() {
        val cap = effectiveMaxLines(maxLines)
        var evicted = false
        while (finishedLines.size > cap) {
            finishedLines.removeAt(0)
            cacheLines.removeAt(0)
            removedLines++
            evicted = true
        }
        retainedCount = finishedLines.size
        if (evicted) {
            pruneComponentLocations()
        }
    }

    /**
     * Drops component locations pointing at lines the buffer no longer holds.
     *
     * These used to be left in place deliberately ("they don't exist in the main window, and no
     * other windows get long enough"), but on any stream that does carry components the index grew
     * for the life of the connection - one entry per occurrence, never reclaimed.
     *
     * Runs only after an eviction actually happened, and walks one deque per component name. That
     * is O(names), not O(1), but the server sends a small fixed set of component ids, so it is a
     * few map steps. The alternative - re-deriving the evicted line's components and dropping only
     * those - trades those steps for a getComponents() per evicted line, and makes correctness rest
     * on the front entry belonging to that line, which a partial line (registered per increment,
     * cached as the accumulation) makes harder to see. The stream benchmark could not tell the two
     * apart: run-to-run spread on identical code was wider than any difference between them.
     */
    private fun pruneComponentLocations() {
        if (componentLocations.isEmpty()) return
        // No buffered lines means no location can point at one; otherwise drop everything below the
        // oldest line still held. Serials are appended in order, so the stale entries are a prefix.
        val oldestSerial = finishedLines.firstOrNull()?.serialNumber
        val entries = componentLocations.iterator()
        while (entries.hasNext()) {
            val locations = entries.next().value
            if (oldestSerial == null) {
                locations.clear()
            } else {
                while (locations.isNotEmpty() && locations.first() < oldestSerial) {
                    locations.removeFirst()
                }
            }
            if (locations.isEmpty()) {
                entries.remove()
            }
        }
    }

    override suspend fun appendResource(url: String) {
        submitStreamOp("resource") {
            // Images must be on their own line
            partialLine = null
            if (!showImages) return@submitStreamOp
            cacheLines.add(null)
            val line =
                StreamImageLine(
                    url = url,
                    serialNumber = nextSerialNumber++,
                )
            finishedLines.add(line)
            removeLines()
            appendLineToView(line)
        }
    }

    override suspend fun updateComponent(
        name: String,
        value: StyledString,
    ) {
        submitStreamOp("component") {
            updateComponentSync(name, value)
        }
    }

    // The body of a component update, runnable directly on the work-queue consumer. WindowRegistry
    // batches one server component update into a single queue op that calls this on every stream,
    // instead of each stream enqueuing its own op (which multiplied queue traffic by the open-window
    // count for every component change). Must only be called from the work queue.
    fun updateComponentSync(
        name: String,
        value: StyledString,
    ) {
        components = components + (name to value)
        // A component can appear on many lines; re-render them all, then publish once instead
        // of emitting a fresh snapshot per affected line.
        var change = ViewChange.NONE
        componentLocations[name]?.forEach { serialNumber ->
            val lineNumber = (serialNumber - removedLines).toInt()
            // If the component has scrolled back past the buffer, ignore it
            if (lineNumber >= 0) {
                change = change.coalesce(updateLine(lineNumber))
            }
        }
        applyViewChange(change)
    }

    // Re-render every buffered line from its cached source against the current presets, highlights,
    // and alterations, then rebuild the displayed list. Called when one of those styling inputs
    // changes so already displayed lines pick up the new fonts/styles/replacements. Image lines have
    // no cached source (null) and are kept as-is. cacheLines and finishedLines are index-parallel, so
    // a serial-preserving in-place rebuild is enough.
    private fun rerenderAllLines() {
        invalidateRenderCache()
        for (i in finishedLines.indices) {
            val cachedLine = cacheLines[i] ?: continue
            val serialNumber = finishedLines[i].serialNumber
            finishedLines[i] = cachedLineToStreamLine(cachedLine, serialNumber)
        }
        linesUpdated()
    }

    // Re-render a single buffered line in place and stage (without publishing) the resulting change.
    private fun updateLine(lineNumber: Int): ViewChange {
        val cachedLine = cacheLines[lineNumber] ?: return ViewChange.NONE
        val serialNumber = finishedLines[lineNumber].serialNumber
        val newLine = cachedLineToStreamLine(cachedLine, serialNumber)
        finishedLines[lineNumber] = newLine
        return replaceLineInView(serialNumber, newLine)
    }

    // Append a single line to the displayed list instead of rebuilding and re-filtering all of it.
    private fun appendLineToView(line: StreamLine) {
        var changed = false
        // removeLines() evicted the oldest lines from the buffer; being the smallest serial numbers
        // they sit at the front of the serial-ordered view (when shown). Advancing the logical start
        // drops them in O(1) each instead of an O(n) front removal.
        val oldestSerial = finishedLines.firstOrNull()?.serialNumber
        if (oldestSerial != null) {
            while (displayStart < displayBacking.size &&
                displayBacking[displayStart].serialNumber < oldestSerial
            ) {
                displayStart++
                changed = true
            }
        }
        if (linePassesFilter(line)) {
            displayBacking = displayBacking.adding(line)
            changed = true
        }
        if (changed) {
            compactBacking()
            publishLines()
        }
    }

    // Replace a single already-displayed line, returning the view change to apply (the caller
    // publishes, so a batch of replacements can emit one snapshot). Updates almost always target the
    // most recent line, so check the tail before binary searching the live window; PersistentList.set
    // shares structure, avoiding a full copy. A line's prompt flag is fixed, but its name-filter match
    // can change, so handle it appearing/disappearing.
    private fun replaceLineInView(
        serialNumber: Long,
        newLine: StreamLine,
    ): ViewChange {
        val lastSerial = displayBacking.lastOrNull()?.serialNumber
        val backingIndex =
            when {
                lastSerial == serialNumber -> {
                    displayBacking.lastIndex
                }

                // A serial newer than the last displayed line cannot be in the live window (e.g. a
                // suppressed/filtered partial line being streamed), so skip the binary search.
                lastSerial == null || serialNumber > lastSerial -> {
                    -1
                }

                else -> {
                    displayBacking.binarySearch(displayStart, displayBacking.size) {
                        it.serialNumber.compareTo(serialNumber)
                    }
                }
            }
        val shouldShow = linePassesFilter(newLine)
        return when {
            backingIndex >= displayStart && shouldShow -> {
                displayBacking = displayBacking.replacingAt(backingIndex, newLine)
                ViewChange.PUBLISH
            }

            backingIndex >= displayStart -> {
                // Was visible, now filtered out.
                displayBacking = displayBacking.removingAt(backingIndex)
                compactBacking()
                ViewChange.PUBLISH
            }

            shouldShow -> {
                // Was filtered out, now visible: rebuild so it lands in serial order.
                ViewChange.REBUILD
            }

            // Filtered out before and after - nothing to update.
            else -> {
                ViewChange.NONE
            }
        }
    }

    private fun applyViewChange(change: ViewChange) {
        when (change) {
            ViewChange.PUBLISH -> {
                publishLines()
            }

            ViewChange.REBUILD -> {
                linesUpdated()
            }

            ViewChange.NONE -> {}
        }
    }

    // The net effect of staging one or more line replacements. REBUILD subsumes PUBLISH subsumes
    // NONE, so a batch escalates to the strongest change any one line produced (a rebuild reads the
    // already-updated finishedLines, so it covers the set/remove mutations too).
    private enum class ViewChange {
        NONE,
        PUBLISH,
        REBUILD,
        ;

        fun coalesce(other: ViewChange): ViewChange = if (other.ordinal > ordinal) other else this
    }

    // Drop the evicted prefix once it is as large as the live portion. The rebuild is O(n) but runs
    // about once per n evictions, so it amortizes to O(1) per newline while keeping the backing from
    // growing without bound.
    private fun compactBacking() {
        if (displayStart > 0 && displayStart >= displayBacking.size - displayStart) {
            displayBacking = displayBacking.subList(displayStart, displayBacking.size).toPersistentList()
            displayStart = 0
        }
    }

    private fun publishLines() {
        // Coalesce: mark the displayed lines dirty and let the work queue publish once the current
        // drain batch finishes, instead of emitting a fresh snapshot (and waking the UI) per op.
        pendingPublish = true
        workQueue.scheduleFlush(this)
    }

    // Emit the latest displayed lines. Run by the work queue after a drain batch, on the consumer.
    override fun flush() {
        if (!pendingPublish) return
        pendingPublish = false
        lines.value = OffsetList(displayBacking, displayStart)
    }

    // An O(1), immutable view over [backing] starting at [start], so the displayed window can be
    // published without copying while the backing still carries an evicted prefix.
    //
    // Equality is referential, not a List's usual content equality: publishLines() emits a fresh
    // instance only when the displayed lines actually changed, so identity inequality already means
    // "changed". That lets StateFlow's de-dup and Compose's snapshot state skip an O(n) content
    // comparison on every update - which otherwise dominates same-window updates such as a streaming
    // partial line or a component refresh.
    private class OffsetList(
        private val backing: List<StreamLine>,
        private val start: Int,
    ) : AbstractList<StreamLine>() {
        override val size: Int get() = backing.size - start

        override fun get(index: Int): StreamLine = backing[start + index]

        override fun equals(other: Any?): Boolean = this === other

        // Kept O(1) and consistent with the identity equals above (equal instances are the same
        // instance, so they trivially share a hash) rather than AbstractList's O(n) content hash. This
        // list is never used as a hash key; the override only exists to avoid that content hash.
        override fun hashCode(): Int = size
    }

    private fun cachedLineToStreamLine(
        cachedLine: CachedLine,
        serialNumber: Long,
    ): StreamTextLine {
        // A token per rebuilt line version: replacing a line (partial update, component refresh,
        // or a full re-render) gets a fresh key so it never observes the outgoing line's cached
        // content. The publication generation binds this line's cache eligibility to the cache
        // lifetime it was published into: after an invalidation, a reader still holding an older
        // line must neither read nor refill the cache.
        val renderKey = Any()
        val publishedGeneration = renderLock.withLock { renderGeneration }
        return StreamTextLine(
            contentProvider = { renderLineContent(renderKey, cachedLine, serialNumber, publishedGeneration) },
            plainTextProvider = { plainTextOf(cachedLine) },
            serialNumber = serialNumber,
            showWhenClosed = cachedLine.showWhenClosed,
            isPrompt = cachedLine.isPrompt,
        )
    }

    private fun renderLineContent(
        renderKey: Any,
        cachedLine: CachedLine,
        serialNumber: Long,
        publishedGeneration: Long,
    ): StreamLineContent {
        val cached =
            renderLock.withLock {
                if (renderGeneration == publishedGeneration) renderCache.get(renderKey) else null
            }
        if (cached != null) return cached
        // Render outside the lock: a miss can run regex matching and slow-line diagnostics, and
        // holding a spin lock through it would stall a concurrent clear.
        val rendered = renderCachedLine(cachedLine, serialNumber)
        renderLock.withLock {
            // Only cache while the cache is still the one this line was published into: a styling
            // change that invalidated it mid-render must not receive this stale result.
            if (renderGeneration == publishedGeneration) {
                renderCache.put(renderKey, rendered)
            }
        }
        return rendered
    }

    private fun renderCachedLine(
        cachedLine: CachedLine,
        serialNumber: Long,
    ): StreamLineContent =
        cachedLine.text.renderStreamLineContent(
            streamName = id,
            showTimestamp = showTimestamps,
            ignoreWhenBlank = cachedLine.ignoreWhenBlank,
            serialNumber = serialNumber,
            timestamp = cachedLine.timestamp,
            highlightIndex = highlights.value,
            alterations = alterations.value,
            presets = presets.value,
            monoFont = monoFont.value,
            components = components,
            actionHandler = { action ->
                actionHandler?.invoke(action)
            },
            markLinks = markLinks,
            applyStyling = applyStyling,
        )

    private fun plainTextOf(cachedLine: CachedLine): String =
        // Source text only: the generated timestamp is display-only, so whole-line filters and
        // anchored sound highlights match the line's actual content whether or not it is shown.
        cachedLine.text.resolvePlainText(components)

    private fun playSound(
        line: String,
        highlightIndex: HighlightIndex,
    ) {
        onSoundScan?.invoke()
        highlightIndex.highlights.forEach { highlight ->
            val sound = highlight.sound
            if (sound != null && highlight.containsMatchIn(line)) {
                scope.launch {
                    soundPlayer.playSound(sound)
                }
            }
        }
    }

    suspend fun setMaxLines(maxLines: Int) {
        submitStreamOp("maxlines") {
            this@ComposeTextStream.maxLines = maxLines
            removeLines()
            linesUpdated()
        }
    }

    /** The references the component index holds, for the test that it is pruned with the buffer. */
    internal val componentReferenceCount: Int
        get() = componentLocations.values.sumOf { it.size }

    fun setMarkLinks(markLinks: Boolean) {
        if (this.markLinks == markLinks) return
        this.markLinks = markLinks
        scheduleRerender()
    }

    fun setShowImages(showImages: Boolean) {
        this.showImages = showImages
    }

    fun setSuppressPrompts(suppressPrompts: Boolean) {
        if (this.suppressPrompts == suppressPrompts) return
        this.suppressPrompts = suppressPrompts
        scheduleRelayout()
    }

    // Re-run the filter and rebuild the displayed list on the work queue. Callable from any thread.
    private fun scheduleRelayout() {
        scope.launch {
            submitStreamOp("relayout") {
                linesUpdated()
            }
        }
    }

    private fun linesUpdated() {
        displayBacking = finishedLines.filter { linePassesFilter(it) }.toPersistentList()
        displayStart = 0
        publishLines()
    }

    private fun linePassesFilter(line: StreamLine): Boolean =
        (!nameFilter || lineMatchesName(line)) &&
            (!suppressPrompts || (line as? StreamTextLine)?.isPrompt != true) &&
            !lineIsIgnored(line)

    private fun lineMatchesName(line: StreamLine): Boolean {
        val text = (line as? StreamTextLine)?.plainText ?: return false
        if (text.isEmpty()) return false
        return names.value.any { it.containsMatchIn(text) }
    }

    // Display-only: an ignored line stays in the buffer and still reaches scripts, logs, and highlight
    // sounds (pairing an ignore with a sound-carrying highlight is a deliberate way to turn a line into
    // a pure audio cue) — it is only kept out of the view.
    private fun lineIsIgnored(line: StreamLine): Boolean {
        val active = ignores.value
        if (active.isEmpty()) return false
        val text = (line as? StreamTextLine)?.plainText ?: return false
        return active.any { it.matches(text) }
    }

    override fun showTimestamps(value: Boolean) {
        if (showTimestamps == value) return
        showTimestamps = value
        scheduleRerender()
    }

    override fun setApplyStyling(value: Boolean) {
        if (applyStyling == value) return
        applyStyling = value
        scheduleRerender()
    }

    // Re-run the buffer through the current render settings on the work queue. Used by the render
    // settings (timestamps, link marking, styling) that are baked into rendered lines, exactly like
    // presets/highlights/alterations. Callable from any thread.
    private fun scheduleRerender() {
        scope.launch {
            submitStreamOp("rerender") {
                rerenderAllLines()
            }
        }
    }

    override fun setNameFilter(value: Boolean) {
        if (nameFilter == value) return
        nameFilter = value
        scheduleRelayout()
    }
}

private sealed interface PendingUpdate {
    class Partial(
        val text: StyledString,
        val isPrompt: Boolean,
    ) : PendingUpdate

    class PartialAndEol(
        val text: StyledString,
    ) : PendingUpdate

    class Line(
        val text: StyledString,
        val ignoreWhenBlank: Boolean,
        val showWhenClosed: String?,
    ) : PendingUpdate
}

// Only touched under ComposeTextStream.batchLock.
private class PendingBatch {
    val updates = ArrayDeque<PendingUpdate>()
}

// Joining skips the per-update channel send and its backpressure, so a full batch closes and the next
// update submits a fresh op, letting a full queue suspend the producer again.
private const val MAX_UPDATES_PER_BATCH = 64

@OptIn(ExperimentalTime::class)
data class CachedLine(
    val text: StyledString,
    val timestamp: Instant,
    val ignoreWhenBlank: Boolean,
    val showWhenClosed: String?,
    val isPrompt: Boolean,
) {
    fun toStreamLine(
        streamName: String,
        showTimestamp: Boolean,
        serialNumber: Long,
        highlightIndex: HighlightIndex,
        alterations: List<CompiledAlteration>,
        presets: Map<String, StyleLayer>,
        monoFont: FontConfig?,
        components: Map<String, StyledString>,
        actionHandler: (WarlockAction) -> Unit,
        markLinks: Boolean,
        applyStyling: Boolean,
    ): StreamTextLine =
        text.toStreamLine(
            streamName = streamName,
            showTimestamp = showTimestamp,
            ignoreWhenBlank = ignoreWhenBlank,
            serialNumber = serialNumber,
            isPrompt = isPrompt,
            timestamp = timestamp,
            highlightIndex = highlightIndex,
            alterations = alterations,
            presets = presets,
            monoFont = monoFont,
            components = components,
            actionHandler = actionHandler,
            markLinks = markLinks,
            showWhenClosed = showWhenClosed,
            applyStyling = applyStyling,
        )
}

/**
 * The buffer's ceiling, whatever the scrollback setting says: a setting of zero or less otherwise
 * means an unbounded buffer, and every line is retained twice over (the rendered line plus the
 * source it was rendered from) for every window of every connection.
 *
 * Far past any use anyone has for scrollback, so a setting near it is a mistake rather than a
 * preference, and lines past it are dropped without saying anything.
 */
private const val HARD_MAX_LINES = 1_000_000

/**
 * How much room to give the line buffers to start with.
 *
 * Only an optimization: a deque grows amortized, so starting smaller than the buffer will hold
 * costs a few array copies. Starting *larger* is not free, though - the capacity is allocated
 * immediately - so this stays modest and covers the default scrollback without regrowing.
 */
internal fun initialBufferCapacity(maxLines: Int): Int = effectiveMaxLines(maxLines).coerceAtMost(MAX_INITIAL_BUFFER_CAPACITY)

private const val MAX_INITIAL_BUFFER_CAPACITY = 4096

internal fun effectiveMaxLines(maxLines: Int): Int = if (maxLines > 0) minOf(maxLines, HARD_MAX_LINES) else HARD_MAX_LINES

private val streamLineLogger = Logger.withTag("toStreamLine")

// Lines whose total render time exceeds this threshold get logged with a per-stage breakdown.
// The frame budget at 60fps is ~16ms for all lines combined, so a single line over 1ms is already
// consuming a significant fraction of a frame. Set to Duration.ZERO to log every line.
private val SLOW_LINE_THRESHOLD = 500.microseconds

fun StyledString.toStreamLine(
    streamName: String,
    showTimestamp: Boolean,
    ignoreWhenBlank: Boolean,
    serialNumber: Long,
    showWhenClosed: String?,
    isPrompt: Boolean,
    timestamp: Instant,
    highlightIndex: HighlightIndex,
    alterations: List<CompiledAlteration>,
    presets: Map<String, StyleLayer>,
    monoFont: FontConfig?,
    components: Map<String, StyledString>,
    actionHandler: (WarlockAction) -> Unit,
    markLinks: Boolean,
    applyStyling: Boolean,
): StreamTextLine =
    toStreamLineWithObserver(
        streamName = streamName,
        showTimestamp = showTimestamp,
        ignoreWhenBlank = ignoreWhenBlank,
        serialNumber = serialNumber,
        showWhenClosed = showWhenClosed,
        isPrompt = isPrompt,
        timestamp = timestamp,
        highlightIndex = highlightIndex,
        alterations = alterations,
        presets = presets,
        monoFont = monoFont,
        components = components,
        actionHandler = actionHandler,
        markLinks = markLinks,
        applyStyling = applyStyling,
    )

// Observational test seam: onHighlighted receives the highlighted text the normal pipeline produced,
// before any entire-line style is applied. It never replaces or bypasses that result.
internal fun StyledString.toStreamLineWithObserver(
    streamName: String,
    showTimestamp: Boolean,
    ignoreWhenBlank: Boolean,
    serialNumber: Long,
    showWhenClosed: String?,
    isPrompt: Boolean,
    timestamp: Instant,
    highlightIndex: HighlightIndex,
    alterations: List<CompiledAlteration>,
    presets: Map<String, StyleLayer>,
    monoFont: FontConfig?,
    components: Map<String, StyledString>,
    actionHandler: (WarlockAction) -> Unit,
    markLinks: Boolean,
    applyStyling: Boolean,
    onHighlighted: ((AnnotatedString) -> Unit)? = null,
): StreamTextLine {
    val content =
        renderStreamLineContent(
            streamName = streamName,
            showTimestamp = showTimestamp,
            ignoreWhenBlank = ignoreWhenBlank,
            serialNumber = serialNumber,
            timestamp = timestamp,
            highlightIndex = highlightIndex,
            alterations = alterations,
            presets = presets,
            monoFont = monoFont,
            components = components,
            actionHandler = actionHandler,
            markLinks = markLinks,
            applyStyling = applyStyling,
            onHighlighted = onHighlighted,
        )
    return StreamTextLine(
        text = content.text,
        entireLineStyle = content.entireLineStyle,
        serialNumber = serialNumber,
        showWhenClosed = showWhenClosed,
        isPrompt = isPrompt,
    )
}

// Runs the full per-line transform and returns the rendered content (annotated text + entire-line
// style) without binding it to a stream line, so the stream can compute it lazily on a cache miss.
internal fun StyledString.renderStreamLineContent(
    streamName: String,
    showTimestamp: Boolean,
    ignoreWhenBlank: Boolean,
    serialNumber: Long,
    timestamp: Instant,
    highlightIndex: HighlightIndex,
    alterations: List<CompiledAlteration>,
    presets: Map<String, StyleLayer>,
    monoFont: FontConfig?,
    components: Map<String, StyledString>,
    actionHandler: (WarlockAction) -> Unit,
    markLinks: Boolean,
    applyStyling: Boolean,
    onHighlighted: ((AnnotatedString) -> Unit)? = null,
    now: () -> Duration = monotonicNow,
): StreamLineContent {
    val source = this

    // Runs the full per-line transform once and returns the content plus a per-stage timing breakdown.
    fun render(observer: ((AnnotatedString) -> Unit)?): RenderedLine {
        val t0 = now()
        val text =
            if (showTimestamp) {
                source + StyledString(" [${timestamp.toTimeString()}]")
            } else {
                source
            }
        val annotated =
            text.toAnnotatedString(
                variables = components,
                styleMap = presets,
                actionHandler = actionHandler,
                monoFont = monoFont,
            )
        val tAnnotated = now()
        val textWithComponents =
            if (applyStyling) {
                annotated
                    .alter(alterations, streamName)
                    ?.takeIf { !ignoreWhenBlank || it.isNotBlank() }
            } else {
                annotated.takeIf { !ignoreWhenBlank || it.text.isNotBlank() }
            }
        val tAltered = now()
        val textWithLinks =
            textWithComponents?.let { content ->
                if (applyStyling && markLinks) {
                    buildAnnotatedString {
                        append(content)
                        markLinks(content, presets)
                    }
                } else {
                    content
                }
            }
        val tLinked = now()
        val highlightedResult =
            textWithLinks?.let { content ->
                if (applyStyling && content.text.isNotEmpty()) {
                    content.highlight(highlightIndex, monoFont)
                } else {
                    AnnotatedStringHighlightResult(content, emptyList())
                }
            }
        if (observer != null) highlightedResult?.text?.let(observer)
        val tHighlighted = now()
        val highlightedLineStyles = highlightedResult?.entireLineStyles ?: emptyList()
        val componentLineStyles = getEntireLineStyles(variables = components, styleMap = presets)
        val hasEntireLineStyles = highlightedLineStyles.isNotEmpty() || componentLineStyles.isNotEmpty()
        val lineStyle = if (hasEntireLineStyles) flattenStyles(highlightedLineStyles + componentLineStyles) else null
        val content =
            StreamLineContent(
                text =
                    highlightedResult?.let { result ->
                        lineStyle?.toSpanStyle(monoFont)?.let { style ->
                            buildAnnotatedString {
                                pushStyle(style)
                                append(result.text)
                            }
                        } ?: result.text
                    },
                entireLineStyle = lineStyle,
            )
        val tEnd = now()
        return RenderedLine(
            content = content,
            total = tEnd - t0,
            annotate = tAnnotated - t0,
            alter = tAltered - tAnnotated,
            link = tLinked - tAltered,
            highlight = tHighlighted - tLinked,
            build = tEnd - tHighlighted,
        )
    }

    val rendered = render(onHighlighted)
    if (rendered.total >= SLOW_LINE_THRESHOLD) {
        // Report the live pass's duration even if the diagnostic retry comes back fast.
        StreamDiagnostics.recordParseSpike(
            rendered.total.inWholeMicroseconds / 1000.0,
            highlightIndex.highlights.size,
            alterations.size,
        )
        // The first pass can be inflated by a one-off GC/JIT pause that has nothing to do with this
        // line's real cost, so re-run it and only warn if it is reproducibly slow. The retry breakdown
        // reflects steady-state cost; the first-pass total is reported for reference.
        val retry = render(null)
        if (retry.total >= SLOW_LINE_THRESHOLD) {
            logSlowLine(
                streamName = streamName,
                serialNumber = serialNumber,
                source = source,
                first = rendered,
                steady = retry,
                alterations = alterations,
                highlightIndex = highlightIndex,
            )
        }
    }
    return rendered.content
}

// Shared clock for per-line timing: one origin mark and closure for the whole process instead of a
// new mark and lambda on every line render.
private val monotonicNow: () -> Duration =
    TimeSource.Monotonic.markNow().let { origin ->
        { origin.elapsedNow() }
    }

// Warn about a reproducibly slow line with a per-stage timing breakdown and the inputs that drive the
// cost. [first] is the (possibly inflated) first pass; [steady] is the re-run whose per-stage numbers
// reflect steady-state cost.
private fun logSlowLine(
    streamName: String,
    serialNumber: Long,
    source: StyledString,
    first: RenderedLine,
    steady: RenderedLine,
    alterations: List<CompiledAlteration>,
    highlightIndex: HighlightIndex,
) {
    val regexHighlights = highlightIndex.highlights.filterIsInstance<RegexHighlight>()
    val literalHighlights = highlightIndex.highlights.filterIsInstance<LiteralHighlight>()
    val wholeWordLiterals = literalHighlights.count { !it.matchPartialWord }
    val partialWordLiterals = literalHighlights.count { it.matchPartialWord }
    // How many of the highlights the index actually checked this line (the rest were excluded by
    // probe token). Separates real highlight-matching cost from the total, which on word-rich lines
    // pulls more candidates than a short line does.
    val candidates = highlightIndex.candidateCount(wordTokensOf(first.content.text?.text ?: ""))
    streamLineLogger.w {
        val before = source.toText().take(200).replace("\n", "\\n")
        val after =
            first.content.text
                ?.text
                ?.take(200)
                ?.replace("\n", "\\n") ?: "<filtered>"
        "Slow line in '$streamName' total=${steady.total.inWholeMicroseconds}µs " +
            "(first=${first.total.inWholeMicroseconds}µs) " +
            "serial=$serialNumber " +
            "annotate=${steady.annotate.inWholeMicroseconds}µs " +
            "alter=${steady.alter.inWholeMicroseconds}µs " +
            "link=${steady.link.inWholeMicroseconds}µs " +
            "highlight=${steady.highlight.inWholeMicroseconds}µs " +
            "build=${steady.build.inWholeMicroseconds}µs " +
            "alterations=${alterations.size} highlights=${highlightIndex.highlights.size} " +
            "(regex=${regexHighlights.size} " +
            "literalWhole=$wholeWordLiterals literalPartial=$partialWordLiterals) " +
            "candidates=$candidates " +
            "before=\"$before\" after=\"$after\""
    }
}

// A rendered line's content plus the per-stage timing of the transform that produced it.
private class RenderedLine(
    val content: StreamLineContent,
    val total: Duration,
    val annotate: Duration,
    val alter: Duration,
    val link: Duration,
    val highlight: Duration,
    val build: Duration,
)

// Plain text for filtering and sound matching: component variables substituted, styles ignored.
private fun StyledString.resolvePlainText(components: Map<String, StyledString>): String {
    val builder = StringBuilder()

    fun append(source: StyledString) {
        source.substrings.forEach { leaf ->
            when (leaf) {
                is StyledStringSubstring -> builder.append(leaf.text)
                is StyledStringVariable -> components[leaf.name]?.let(::append)
            }
        }
    }
    append(this)
    return builder.toString()
}

private fun AnnotatedString.alter(
    alterations: List<CompiledAlteration>,
    streamName: String,
): AnnotatedString? {
    // Ignore blank lines
    if (alterations.isEmpty() || text.isEmpty()) {
        return this
    }
    var result = this
    alterations.forEach { alteration ->
        if (alteration.appliesToStream(streamName)) {
            try {
                result =
                    result.replaceWithRegex(
                        pattern = alteration.regex,
                        replacement = alteration.replacement ?: "",
                    )
            } catch (_: Exception) {
                // Ignore it
            }
        }
    }
    // Skip the line if it was blanked
    return result.takeIf { it.text.isNotEmpty() }
}

fun AnnotatedString.replaceWithRegex(
    pattern: Regex,
    replacement: String,
): AnnotatedString =
    buildAnnotatedString {
        val source = this@replaceWithRegex
        val length = source.length
        var pos = 0
        var match = pattern.find(source.text)
        while (match != null) {
            val start = match.range.first
            val end = match.range.last + 1
            if (start > pos) {
                append(source.subSequence(pos, start))
            }
            append(buildReplacement(replacement, match))
            pos =
                if (end > pos) {
                    end
                } else {
                    // Zero-width or non-advancing match: skip one char to guarantee progress
                    if (pos < length) append(source.subSequence(pos, pos + 1))
                    pos + 1
                }
            if (pos > length) break
            match = pattern.find(source.text, pos)
        }
        if (pos < length) {
            append(source.subSequence(pos, length))
        }
    }

private fun buildReplacement(
    replacement: String,
    match: MatchResult,
): String {
    val sb = StringBuilder(replacement.length)
    var i = 0
    while (i < replacement.length) {
        when (val c = replacement[i]) {
            '\\' if i + 1 < replacement.length -> {
                sb.append(replacement[i + 1])
                i += 2
            }

            '$' if i + 1 < replacement.length -> {
                val next = replacement[i + 1]
                if (next.isDigit()) {
                    val n = next.digitToInt()
                    if (n < match.groups.size) {
                        match.groups[n]?.value?.let(sb::append)
                    }
                    i += 2
                } else if (next == '{') {
                    val close = replacement.indexOf('}', i + 2)
                    if (close >= 0) {
                        val name = replacement.substring(i + 2, close)
                        try {
                            (match.groups as? MatchNamedGroupCollection)?.get(name)?.value?.let(sb::append)
                        } catch (_: Exception) {
                            // Unknown group name — drop it, matching Java's behavior of throwing but be lenient here
                        }
                        i = close + 1
                    } else {
                        sb.append(c)
                        i++
                    }
                } else {
                    sb.append(c)
                    i++
                }
            }

            else -> {
                sb.append(c)
                i++
            }
        }
    }
    return sb.toString()
}
