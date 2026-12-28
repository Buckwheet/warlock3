package warlockfe.warlock3.wrayth.network

import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.eygraber.uri.Uri
import kotlinx.collections.immutable.mutate
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toPersistentHashSet
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import warlockfe.warlock3.core.client.ClientCloseWindowEvent
import warlockfe.warlock3.core.client.ClientCompassEvent
import warlockfe.warlock3.core.client.ClientEvent
import warlockfe.warlock3.core.client.ClientNavEvent
import warlockfe.warlock3.core.client.ClientOpenUrlEvent
import warlockfe.warlock3.core.client.ClientOpenWindowEvent
import warlockfe.warlock3.core.client.ClientPromptEvent
import warlockfe.warlock3.core.client.ClientTextEvent
import warlockfe.warlock3.core.client.ClientWindowInfoEvent
import warlockfe.warlock3.core.client.CreatureStatus
import warlockfe.warlock3.core.client.GameCharacter
import warlockfe.warlock3.core.client.Objective
import warlockfe.warlock3.core.client.PanelObject
import warlockfe.warlock3.core.client.PulseInfo
import warlockfe.warlock3.core.client.RoomMeta
import warlockfe.warlock3.core.client.SendCommandType
import warlockfe.warlock3.core.client.StreamLineFeed
import warlockfe.warlock3.core.client.WarlockAction
import warlockfe.warlock3.core.client.WarlockClient
import warlockfe.warlock3.core.client.WarlockMenuData
import warlockfe.warlock3.core.client.WarlockMenuItem
import warlockfe.warlock3.core.client.WarlockProxy
import warlockfe.warlock3.core.client.WarlockSocket
import warlockfe.warlock3.core.compass.Direction
import warlockfe.warlock3.core.prefs.repositories.CharacterRepository
import warlockfe.warlock3.core.prefs.repositories.DEFAULT_MAX_TYPE_AHEAD
import warlockfe.warlock3.core.prefs.repositories.LoggingRepository
import warlockfe.warlock3.core.text.StyledString
import warlockfe.warlock3.core.text.StyledStringVariable
import warlockfe.warlock3.core.text.WarlockStyle
import warlockfe.warlock3.core.text.isBlank
import warlockfe.warlock3.core.util.SharedDispatchers
import warlockfe.warlock3.core.util.getIgnoringCase
import warlockfe.warlock3.core.util.replaceOrAdd
import warlockfe.warlock3.core.webui.LichWebUiUrl
import warlockfe.warlock3.core.window.ClientBackgroundImage
import warlockfe.warlock3.core.window.TextStream
import warlockfe.warlock3.core.window.WindowInfo
import warlockfe.warlock3.core.window.WindowLocation
import warlockfe.warlock3.core.window.WindowRegistry
import warlockfe.warlock3.core.window.WindowType
import warlockfe.warlock3.wrayth.protocol.WraythActionEvent
import warlockfe.warlock3.wrayth.protocol.WraythAppEvent
import warlockfe.warlock3.wrayth.protocol.WraythBackgroundEvent
import warlockfe.warlock3.wrayth.protocol.WraythCastTimeEvent
import warlockfe.warlock3.wrayth.protocol.WraythClearDynaStreamEvent
import warlockfe.warlock3.wrayth.protocol.WraythClearStreamEvent
import warlockfe.warlock3.wrayth.protocol.WraythCliEvent
import warlockfe.warlock3.wrayth.protocol.WraythCloseDialogEvent
import warlockfe.warlock3.wrayth.protocol.WraythCmdTimestampEvent
import warlockfe.warlock3.wrayth.protocol.WraythCompassEndEvent
import warlockfe.warlock3.wrayth.protocol.WraythComponentDefinitionEvent
import warlockfe.warlock3.wrayth.protocol.WraythComponentEndEvent
import warlockfe.warlock3.wrayth.protocol.WraythComponentStartEvent
import warlockfe.warlock3.wrayth.protocol.WraythCreatureStatusEvent
import warlockfe.warlock3.wrayth.protocol.WraythDataReceivedEvent
import warlockfe.warlock3.wrayth.protocol.WraythDialogDataEvent
import warlockfe.warlock3.wrayth.protocol.WraythDialogObjectEvent
import warlockfe.warlock3.wrayth.protocol.WraythDialogWindowEvent
import warlockfe.warlock3.wrayth.protocol.WraythDirectionEvent
import warlockfe.warlock3.wrayth.protocol.WraythDynaStreamEvent
import warlockfe.warlock3.wrayth.protocol.WraythEndCmdList
import warlockfe.warlock3.wrayth.protocol.WraythEolEvent
import warlockfe.warlock3.wrayth.protocol.WraythEvent
import warlockfe.warlock3.wrayth.protocol.WraythHandledEvent
import warlockfe.warlock3.wrayth.protocol.WraythIndicatorEvent
import warlockfe.warlock3.wrayth.protocol.WraythLeftEvent
import warlockfe.warlock3.wrayth.protocol.WraythMenuEndEvent
import warlockfe.warlock3.wrayth.protocol.WraythMenuItemEvent
import warlockfe.warlock3.wrayth.protocol.WraythMenuStartEvent
import warlockfe.warlock3.wrayth.protocol.WraythModeEvent
import warlockfe.warlock3.wrayth.protocol.WraythNavEvent
import warlockfe.warlock3.wrayth.protocol.WraythObjectiveChildEvent
import warlockfe.warlock3.wrayth.protocol.WraythObjectiveEvent
import warlockfe.warlock3.wrayth.protocol.WraythObjectivesEndEvent
import warlockfe.warlock3.wrayth.protocol.WraythObjectivesStartEvent
import warlockfe.warlock3.wrayth.protocol.WraythOpenUrlEvent
import warlockfe.warlock3.wrayth.protocol.WraythOutputEvent
import warlockfe.warlock3.wrayth.protocol.WraythParseErrorEvent
import warlockfe.warlock3.wrayth.protocol.WraythPopStyleEvent
import warlockfe.warlock3.wrayth.protocol.WraythPromptEvent
import warlockfe.warlock3.wrayth.protocol.WraythProtocolHandler
import warlockfe.warlock3.wrayth.protocol.WraythPulseEvent
import warlockfe.warlock3.wrayth.protocol.WraythPushCmdEvent
import warlockfe.warlock3.wrayth.protocol.WraythPushStyleEvent
import warlockfe.warlock3.wrayth.protocol.WraythResourceEvent
import warlockfe.warlock3.wrayth.protocol.WraythRightEvent
import warlockfe.warlock3.wrayth.protocol.WraythRoomMetaEvent
import warlockfe.warlock3.wrayth.protocol.WraythRoundTimeEvent
import warlockfe.warlock3.wrayth.protocol.WraythSettingsInfoEvent
import warlockfe.warlock3.wrayth.protocol.WraythSpellEvent
import warlockfe.warlock3.wrayth.protocol.WraythStartCmdList
import warlockfe.warlock3.wrayth.protocol.WraythStreamEvent
import warlockfe.warlock3.wrayth.protocol.WraythStreamWindowEvent
import warlockfe.warlock3.wrayth.protocol.WraythStyleEvent
import warlockfe.warlock3.wrayth.protocol.WraythTimeEvent
import warlockfe.warlock3.wrayth.protocol.WraythUnhandledTagEvent
import warlockfe.warlock3.wrayth.protocol.WraythUpdateVerbsEvent
import warlockfe.warlock3.wrayth.protocol.WraythWorldEvent
import warlockfe.warlock3.wrayth.util.CmdDefinition
import warlockfe.warlock3.wrayth.util.CommandListStore
import warlockfe.warlock3.wrayth.util.ObjectiveBuilder
import warlockfe.warlock3.wrayth.util.TIMERS_WINDOW
import warlockfe.warlock3.wrayth.util.WraythCmd
import warlockfe.warlock3.wrayth.util.WraythStreamWindow
import warlockfe.warlock3.wrayth.util.applyObjectives
import warlockfe.warlock3.wrayth.util.pulseTimerObjects
import warlockfe.warlock3.wrayth.util.resolve
import kotlin.concurrent.Volatile
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.max
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private val baseUri = Uri.parse("https://www.play.net/")

private sealed interface ConnectionMode {
    // Not a data class: it holds the game key.
    class Direct(
        val key: String,
    ) : ConnectionMode

    data object LichVm : ConnectionMode
}

class WraythClient(
    private val characterRepository: CharacterRepository,
    private val windowRegistry: WindowRegistry,
    private val fileLogging: LoggingRepository,
    private val ioDispatcher: CoroutineDispatcher,
    private val socket: WarlockSocket,
    private val commandListStore: CommandListStore?,
    // The lines of the streams scripts are watching; the parse loop skips the rest. Given by a
    // test, to count what is sent.
    private val streamLineFeed: StreamLineFeed = StreamLineFeed(),
    // Telemetry sinks can block, so each publisher gets its own I/O slot instead of the read loop's.
    // A test seam, to park a publisher on a chosen dispatcher.
    private val feedPublisherDispatcher: CoroutineDispatcher = SharedDispatchers.feed,
    // Test seams: drive the feed's window clock and idle timer without waiting out real time.
    private val feedTimeSource: TimeSource = TimeSource.Monotonic,
    private val feedTimerDispatcher: CoroutineDispatcher = SharedDispatchers.compute,
    // Test seams: drive the pulse timer clock and collector scheduling without wall-clock delays.
    private val timerTimeSource: TimeSource = TimeSource.Monotonic,
    private val timerDispatcher: CoroutineDispatcher? = null,
) : WarlockClient {
    private val writeContext = ioDispatcher.limitedParallelism(1)
    private val logger = Logger.withTag("WraythClient")

    private val feedLogger = Logger.withTag("WraythFeed")

    // (retired, (key, job)): the idle-window timer; retirement and registration share one atomic value.
    private val feedTimerState = MutableStateFlow<Pair<Boolean, Pair<Any, Job>?>>(false to null)

    // How many idle timers have been armed; a test hook proving a disabled feed starts none.
    @Volatile internal var feedTimerScheduleCount: Int = 0

    @Volatile internal var beforeFeedTimerInstall: (() -> Unit)? = null

    @Volatile internal var beforeFeedTimerWait: (suspend () -> Unit)? = null

    @Volatile internal var beforeFeedSampleCommit: (() -> Unit)? = null

    @Volatile internal var afterFeedSampleAttempt: (() -> Unit)? = null

    @Volatile internal var committedFeedSampleCount: Int = 0

    @Volatile internal var feedPublisherStarted: Boolean = false

    // Set by the first line read with profiling on, when the feed allocates its resources.
    @Volatile internal var feedResourcesAllocated: Boolean = false

    @Volatile internal var afterFeedTimerInstallAttempt: (() -> Unit)? = null

    @Volatile internal var afterFeedReportHandled: (() -> Unit)? = null

    @Volatile internal var afterFeedPublisherFinished: (() -> Unit)? = null

    @Volatile internal var feedStallPublisherStarted: Boolean = false

    @Volatile internal var afterFeedStallPublisherFinished: (() -> Unit)? = null

    @Volatile internal var afterDisconnectAttempt: (() -> Unit)? = null

    internal val hasPendingFeedTimer: Boolean get() =
        feedTimerState.value.second
            ?.second
            ?.isActive == true

    private fun retireFeedTimer() {
        val stale = feedTimerState.getAndUpdate { true to null }.second ?: return
        stale.second.cancel()
    }

    private val newLinePattern = Regex("\r?\n")

    private val scope = CoroutineScope(ioDispatcher)

    // Settings
    private var maxTypeAhead: Int = DEFAULT_MAX_TYPE_AHEAD

    private var proxy: WarlockProxy? = null
    private var proxyStdOutJob: Job? = null

    private var gameCode: String? = null

    // A buffer (vs the default rendezvous) so the parse loop can run ahead of a momentarily-busy
    // subscriber (notably the UI-thread GameViewModel collector during a recomposition burst) instead
    // of blocking on it per text event. No replay; SUSPEND overflow keeps every event (scripts rely on
    // seeing them all) once the buffer fills.
    private val _eventFlow = MutableSharedFlow<ClientEvent>(extraBufferCapacity = 256)
    override val eventFlow: SharedFlow<ClientEvent> = _eventFlow.asSharedFlow()

    override fun streamLines(stream: String): Flow<ClientTextEvent> = streamLineFeed.linesOf(stream)

    private val _characterId = MutableStateFlow<String?>(null)
    override val characterId: StateFlow<String?> = _characterId.asStateFlow()

    private val _roundTimeEnd = MutableStateFlow<Long?>(null)
    override val roundTimeEnd = _roundTimeEnd.asStateFlow()

    private val _castTimeEnd = MutableStateFlow<Long?>(null)
    override val castTimeEnd = _castTimeEnd.asStateFlow()

    private val _gameName = MutableStateFlow<String?>(null)
    override val gameName = _gameName.asStateFlow()

    private val _characterName = MutableStateFlow<String?>(null)
    override val characterName = _characterName.asStateFlow()

    private val _leftHand = MutableStateFlow<String?>(null)
    override val leftHand = _leftHand.asStateFlow()

    private val _rightHand = MutableStateFlow<String?>(null)
    override val rightHand = _rightHand.asStateFlow()

    private val _spellHand = MutableStateFlow<String?>(null)
    override val spellHand = _spellHand.asStateFlow()

    private val _indicators = MutableStateFlow<Set<String>>(emptySet())
    override val indicators = _indicators.asStateFlow()

    private val _roomId = MutableStateFlow<String?>(null)
    override val roomId = _roomId.asStateFlow()

    private val _roomMeta = MutableStateFlow<RoomMeta?>(null)
    override val roomMeta = _roomMeta.asStateFlow()

    private val _creatures = MutableStateFlow<Map<String, CreatureStatus>>(emptyMap())
    override val creatures = _creatures.asStateFlow()

    private data class TimedPulse(
        val info: PulseInfo,
        val received: TimeMark,
    )

    private val _lastPulse = MutableStateFlow<PulseInfo?>(null)
    override val lastPulse = _lastPulse.asStateFlow()

    private val timerPulse = MutableStateFlow<TimedPulse?>(null)

    private var timersWindowOpened = false

    @Volatile
    private var timersJob: Job? = null

    private val _objectives = MutableStateFlow<List<Objective>>(emptyList())
    override val objectives = _objectives.asStateFlow()

    // The <objectives> batch being gathered, between its start and end tags
    private var objectivesAction: String? = null
    private var objectivesBatch: MutableList<ObjectiveBuilder>? = null

    private val componentsMutex = Mutex()
    private var components = persistentMapOf<String, StyledString>()

    private val logMutex = Mutex()
    private val logBuffer = ArrayDeque<suspend () -> Unit>()
    private val logTasks = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private var logWorker: Job? = null
    private var logClosed = false
    private var logClosing = false
    private var logName: String? = null

    private val windows = mutableMapOf<String, WraythStreamWindow>()

    // Streams the game pushed to without declaring a window for them, already reported.
    private val undeclaredStreams = mutableSetOf<String>()

    private val _windowInfo = MutableStateFlow<List<WindowInfo>>(emptyList())
    override val windowInfo = _windowInfo.asStateFlow()

    private val commandQueue = Channel<String>(Channel.UNLIMITED)
    private val currentTypeAhead = MutableStateFlow(0)

    private var menuCount = 0

    // Line state variables
    private var isPrompting = false
    private val lineBuffer = LineBuffer()

    private val cliCache = mutableListOf<CmdDefinition>()

    private var cliCoords = persistentMapOf<String, CmdDefinition>()

    // The list `<updateverbs>` named, and the serial of the copy we hold, for `_menu update`.
    private var verbListName: String? = null
    private var commandListSerial: String? = null

    private val _menuData = MutableStateFlow(WarlockMenuData(0, emptyList()))
    override val menuData: StateFlow<WarlockMenuData> = _menuData.asStateFlow()
    private var currentCmd: WraythCmd? = null

    private var currentMenuId: Int = 0

    private val cachedMenuItems = mutableListOf<WarlockMenuItem>()

    // Starts off, as Wrayth's does: the protocol is not on until a <mode> tag turns it on. A server
    // sends <mode id="GAME"/> before anything else, so the raw reader below hands straight over.
    private var parseText = false

    // Read from the socket but not consumed yet: what a read in raw mode took past the <mode> tag
    // that ended it. Both branches of the read loop drain this before reading any more.
    private var pendingText = ""

    private var currentStream: TextStream? = null

    // Every streamBox a panel holds, by id, with the panel it sits in, so the dynaStream that fills
    // it later can find it. Where the dynaStream being read is going, while one is open.
    private val streamBoxes = mutableMapOf<String, StreamBoxSlot>()
    private var openDynaStream: DynaStreamTarget? = null

    private var currentStyle: WarlockStyle? = null
    private val styleStack = ArrayDeque<WarlockStyle>()

    // Whether the current `<output>` block is monospace ("mono"). Line-level; applies to echoed text too.
    private var monospace: Boolean = false

    private var dialogDataId: String? = null
    private val directions: HashSet<Direction> = hashSetOf()

    private val _disconnected = MutableStateFlow(false)
    override val disconnected = _disconnected.asStateFlow()

    private data class WebUiEndpoint(
        val generation: Long,
        val url: String?,
    )

    private val webUiEndpointState = MutableStateFlow(WebUiEndpoint(0L, null))

    // Test gate inside the commit attempt, after the generation is snapshotted and before the CAS.
    @Volatile internal var beforeProxyWebUiCommit: (() -> Unit)? = null

    @Volatile internal var afterProxyWebUiCommit: (() -> Unit)? = null

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    override val webUiUrl: StateFlow<String?> =
        object : StateFlow<String?> {
            override val replayCache: List<String?> get() = listOf(value)
            override val value: String? get() = webUiEndpointState.value.url

            override suspend fun collect(collector: FlowCollector<String?>): Nothing {
                webUiEndpointState.map { it.url }.distinctUntilChanged().collect(collector)
                error("StateFlow collection cannot complete")
            }
        }
    private val closeClaimed = MutableStateFlow(false)

    // Generation and URL live in one state: retiring increments the generation and clears the URL
    // atomically, so a collector that snapshotted an older generation cannot publish after retirement.
    private fun startWebUiGeneration(): Long =
        webUiEndpointState.updateAndGet { it.copy(generation = it.generation + 1, url = null) }.generation

    private fun commitWebUiUrl(
        generation: Long,
        url: String?,
    ) {
        try {
            while (true) {
                val current = webUiEndpointState.value
                if (current.generation != generation) return
                beforeProxyWebUiCommit?.invoke()
                if (webUiEndpointState.compareAndSet(current, current.copy(url = url))) return
            }
        } finally {
            afterProxyWebUiCommit?.invoke()
        }
    }

    // Set by our own teardown, never by a peer EOF: already-queued stalls still drain on EOF.
    @Volatile private var locallyClosed: Boolean = false

    // Registered once the feed allocates its publishers, so explicit teardown retires them without waiting for a read loop still held in dispatch.
    @Volatile private var retireFeedPublishers: (() -> Unit)? = null

    private var delta: Duration = 0.seconds

    override fun getCurrentTime() = Clock.System.now() + delta

    init {
        scope.launch {
            commandQueue.consumeEach { command ->
                if (maxTypeAhead > 0) {
                    currentTypeAhead.first { it < maxTypeAhead }
                }
                currentTypeAhead.update { it + 1 }
                sendCommandDirect(command)
            }
        }
        characterId
            .onEach {
                if (it != null) {
                    windowRegistry.setCharacterId(it)
                }
            }.launchIn(scope)
    }

    override suspend fun connect(key: String) {
        connectInternal(ConnectionMode.Direct(key))
    }

    /**
     * Starts reading a connection whose transport has already connected and authenticated, such
     * as [LichVmSocket]. The game key and frontend handshake are skipped because the transport
     * owns them, and the parser starts in Wrayth mode: the agent may already have consumed the
     * login transition that would otherwise carry `<mode>`.
     */
    suspend fun connectRemote() {
        connectInternal(ConnectionMode.LichVm)
    }

    private suspend fun connectInternal(mode: ConnectionMode) {
        parseText = mode is ConnectionMode.LichVm
        // The client's own windows are announced here rather than on construction, so the game
        // screen, which subscribes to eventFlow before it connects us, hears about them.
        listOf(
            WraythStreamWindow(
                name = "warlockscripts",
                title = "Running scripts",
                subtitle = null,
                ifClosed = null,
                styleIfClosed = null,
                timestamp = false,
                applyStyling = false,
            ),
            WraythStreamWindow(
                name = "scriptoutput",
                title = "Script output",
                subtitle = null,
                ifClosed = "main",
                styleIfClosed = "echo",
                timestamp = false,
                applyStyling = false,
            ),
            WraythStreamWindow(
                name = "debug",
                title = "Debug",
                subtitle = null,
                ifClosed = null,
                styleIfClosed = null,
                timestamp = false,
                applyStyling = false,
            ),
        ).forEach { addWindow(it) }
        announceTimersWindow()
        timersJob = scope.launch(timerDispatcher ?: EmptyCoroutineContext) { keepTimersCurrent() }
        val protocolHandler = WraythProtocolHandler()

        class FeedStats {
            var runId = -1L

            // Opened by a run's first line, or by the cutoff of the window just published.
            var window: TimeMark? = null
            var lines = 0
            var chars = 0L
            var events = 0
            var parseSum = Duration.ZERO
            var parseMax = Duration.ZERO
            var dispatchSum = Duration.ZERO
            var dispatchMax = Duration.ZERO
        }

        class FeedReport(
            val snapshot: FeedProfileSnapshot,
            val logMessage: String,
        )

        class FeedStall(
            val event: FeedStallEvent,
            val logMessage: String,
            val runId: Long,
        )

        // Allocated on the first line read with profiling on, so an unprofiled connection owns no lock, accumulator, or channel and reads no clock.
        class FeedState {
            val lock = Mutex()
            var stats = FeedStats()
            val reports = Channel<FeedReport>(capacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
            val stalls = Channel<FeedStall>(capacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)

            @Volatile var reportPublisher: Job? = null

            @Volatile var stallPublisher: Job? = null
        }

        var feedState: FeedState? = null
        var session = FeedProfiling.currentSession()

        fun ensureFeedState(): FeedState =
            feedState ?: FeedState().also { created ->
                feedState = created
                // Retires both publishers and their handoffs together, on whichever teardown path runs.
                retireFeedPublishers = {
                    listOf(created.reports, created.stalls).forEach { it.close() }
                    listOf(created.reportPublisher, created.stallPublisher).forEach { it?.cancel() }
                }
                // Teardown may have won the race to run before the feed allocated its state.
                if (locallyClosed) retireFeedPublishers?.invoke()
                feedResourcesAllocated = true
            }

        val feedStall: (String, Duration, Int, Int, Instant) -> Unit = stall@{ stage, time, chars, events, endedAt ->
            val state = feedState ?: return@stall
            if (time < FeedProfiling.stallThreshold || feedTimerState.value.first || FeedProfiling.currentSession() != session) return@stall
            // Never label a stage with the login key: it is a credential.
            val tag = characterId.value ?: characterName.value ?: "unidentified"
            val detail = "chars=$chars events=$events"
            val event = FeedStallEvent(tag, stage, time.toMillisDouble(), detail, endedAt.toString(), session.second)
            val item = FeedStall(event, "[$tag] STALL $stage $time ($detail) ending $endedAt", session.second)
            // A dedicated bounded handoff: a parked stall sink must never delay the read loop's EOF.
            if (state.stalls.trySend(item).isSuccess && state.stallPublisher?.isActive != true) {
                // Published at schedule time so a test can await the drain before teardown, even when the EOF lands before this body starts.
                feedStallPublisherStarted = true
                state.stallPublisher =
                    scope.launch(feedPublisherDispatcher.limitedParallelism(1)) {
                        for (queued in state.stalls) {
                            // Our own close stops buffered telemetry; a peer EOF lets it drain.
                            if (!isActive || locallyClosed) break
                            val before = FeedProfiling.currentSession()
                            if (!before.first || before.second != queued.runId) continue
                            runCatching { feedLogger.w { queued.logMessage } }
                            if (!isActive || locallyClosed) break
                            val after = FeedProfiling.currentSession()
                            if (!after.first || after.second != queued.runId) continue
                            runCatching { FeedProfiling.onStall?.invoke(queued.event) }
                        }
                    }
                // Registered at launch, so a job cancelled before its body runs still reports completion.
                state.stallPublisher?.invokeOnCompletion { afterFeedStallPublisherFinished?.invoke() }
                if (locallyClosed) retireFeedPublishers?.invoke()
            }
        }

        // Logging and the callback run here, off the lock, so a slow sink never delays the read loop.
        fun publishFeedReport(
            payload: FeedReport,
            isPublisherActive: () -> Boolean,
        ) {
            // Check the run before logging: a payload queued before Stop must not log after it.
            val before = FeedProfiling.currentSession()
            if (!before.first || before.second != payload.snapshot.runId) return
            // Our own teardown retires buffered reports at once; a parked sink can return after it.
            if (locallyClosed || !isPublisherActive()) return
            // A throwing writer in the publisher must not cancel the shared scope and its read loop.
            runCatching { feedLogger.i { payload.logMessage } }
            val current = FeedProfiling.currentSession()
            if (!current.first || current.second != payload.snapshot.runId) return
            if (locallyClosed || !isPublisherActive()) return
            runCatching { FeedProfiling.onReport?.invoke(payload.snapshot) }
        }

        // The lock body, so the read loop can close an expired window it is about to outlive.
        fun takeFeedReportLocked(
            state: FeedState,
            key: Pair<Long, FeedStats>? = null,
        ): FeedReport? {
            val feed = state.stats
            val current = FeedProfiling.currentSession()
            val interval = FeedProfiling.reportInterval
            val elapsed = (feed.window ?: return null).elapsedNow()
            val stale = key != null && (key.first != feed.runId || key.second !== feed)
            val ready = elapsed >= interval
            if (feedTimerState.value.first) return null
            if (!current.first || feed.lines == 0 || !ready || feed.runId != current.second || stale) return null
            // A window covers exactly one interval: its successor opens at that cutoff, so charging
            // the overshoot here as well would count it in both summaries.
            val windowElapsed = minOf(elapsed, interval)
            val tag = characterId.value ?: characterName.value ?: "unidentified"
            val payload =
                FeedReport(
                    FeedProfileSnapshot(
                        tag,
                        feed.lines,
                        feed.chars,
                        feed.events,
                        windowElapsed.inWholeMilliseconds,
                        feed.parseSum.inWholeMicroseconds.toDouble() / feed.lines,
                        feed.parseMax.toMillisDouble(),
                        feed.dispatchSum.inWholeMicroseconds.toDouble() / feed.lines,
                        feed.dispatchMax.toMillisDouble(),
                        current.second,
                    ),
                    "[WraythFeed] [$tag] ${feed.lines} lines/${feed.chars} chars/${feed.events} events in $windowElapsed | parse avg=${feed.parseSum / feed.lines} max=${feed.parseMax} | dispatch avg=${feed.dispatchSum / feed.lines} max=${feed.dispatchMax}",
                )
            state.stats = FeedStats()
            // The next window opens at this window's cutoff, so a line still dispatching cannot backdate it.
            state.stats.runId = current.second
            state.stats.window = feed.window?.plus(interval)
            if (state.reports.trySend(payload).isSuccess && state.reportPublisher?.isActive != true) {
                state.reportPublisher =
                    scope.launch(feedPublisherDispatcher.limitedParallelism(1)) {
                        coroutineContext.job.invokeOnCompletion { afterFeedPublisherFinished?.invoke() }
                        feedPublisherStarted = true
                        for (p in state.reports) {
                            // Our own close stops buffered telemetry; a peer EOF lets it drain.
                            if (!isActive || locallyClosed) break
                            publishFeedReport(p) { isActive }
                            afterFeedReportHandled?.invoke()
                        }
                    }
            }
            if (locallyClosed) retireFeedPublishers?.invoke()
            return payload
        }

        // Takes a completed window under the feed lock; [key] pins the (run, window) a timer was armed for.
        suspend fun takeFeedReport(key: Pair<Long, FeedStats>? = null): FeedReport? {
            val state = feedState ?: return null
            return state.lock.withLock { takeFeedReportLocked(state, key) }
        }

        // A single-shot timer for one window's own deadline, bound to the (run, window) that armed it.
        fun armFeedTimer(
            key: Pair<Long, FeedStats>,
            windowStart: TimeMark,
        ) {
            val job =
                scope.launch(feedTimerDispatcher, start = CoroutineStart.LAZY) {
                    beforeFeedTimerWait?.invoke()
                    while (true) {
                        val current = FeedProfiling.currentSession()
                        if (!current.first || current.second != key.first || feedTimerState.value.first) return@launch
                        // Read the live interval: a longer one moves this window's deadline, so wait for it rather than stranding the report.
                        val remaining = FeedProfiling.reportInterval - windowStart.elapsedNow()
                        if (remaining > Duration.ZERO) {
                            val changed = withTimeoutOrNull(remaining) { FeedProfiling.sessionFlow.first { it.second != key.first } }
                            if (changed != null) return@launch
                            continue
                        }
                        if (takeFeedReport(key) != null) return@launch
                        // The interval may have been extended while the report was taken; re-arm if so.
                        if (FeedProfiling.reportInterval - windowStart.elapsedNow() <= Duration.ZERO) return@launch
                    }
                }
            beforeFeedTimerInstall?.invoke()
            // Registration and retirement race on the same value: a retired client installs nothing.
            while (true) {
                val state = feedTimerState.value
                val pending = state.second
                if (state.first || (pending?.first == key && pending.second.isActive)) {
                    job.cancel()
                    afterFeedTimerInstallAttempt?.invoke()
                    return
                }
                if (feedTimerState.compareAndSet(state, false to (key to job))) {
                    // A displaced timer for an older window must not publish it after us.
                    pending?.second?.takeIf { it !== job }?.cancel()
                    feedTimerScheduleCount++
                    job.start()
                    afterFeedTimerInstallAttempt?.invoke()
                    return
                }
            }
        }

        suspend fun feedLoop() {
            while (!socket.isClosed) {
                try {
                    if (parseText) {
                        // This is the standard wrayth parser
                        val line: String?
                        if (pendingText.contains('\n')) {
                            // Whole lines the handover left behind, taken one at a time.
                            line = pendingText.substringBefore('\n').removeSuffix("\r")
                            pendingText = pendingText.substringAfter('\n')
                        } else {
                            // What is left of it is half a line, since a raw read stops on
                            // whatever bytes had arrived rather than on a newline. The socket
                            // has the rest.
                            val rest = socket.readLine()
                            line = rest?.let { pendingText + it }
                            pendingText = ""
                        }
                        if (line == null) break
                        logComplete { line }
                        debug(line)
                        session = FeedProfiling.currentSession()
                        val state = if (session.first) ensureFeedState() else null
                        val parseMark = if (session.first) feedTimeSource.markNow() else null
                        val events = protocolHandler.parseLine(line)
                        val parseDuration = parseMark?.elapsedNow() ?: Duration.ZERO
                        // Stamped when the stage ends, so a later lock or logging delay cannot shift it.
                        val parseEndedAt = if (session.first) Clock.System.now() else null
                        // Publish the parse stall before dispatch, which can block on it.
                        if (session.first) feedStall("parse", parseDuration, line.length, events.size, parseEndedAt!!)
                        val dispatchMark = if (session.first) feedTimeSource.markNow() else null
                        events.forEach { handleEvent(it) }
                        val dispatchDuration = dispatchMark?.elapsedNow() ?: Duration.ZERO
                        val dispatchEndedAt = if (session.first) Clock.System.now() else null
                        if (state != null && !feedTimerState.value.first && FeedProfiling.currentSession() == session) {
                            var reportKey: Pair<Long, FeedStats>? = null
                            var arm: Pair<Long, FeedStats>? = null
                            var committed = false
                            state.lock.withLock {
                                beforeFeedSampleCommit?.invoke()
                                if (feedTimerState.value.first) return@withLock
                                // Close a window this line outlived before recording it, so a late
                                // sample cannot join an expired window the read loop beat the timer to.
                                if (state.stats.runId == session.second && state.stats.lines > 0 &&
                                    (state.stats.window?.elapsedNow() ?: Duration.ZERO) >= FeedProfiling.reportInterval
                                ) {
                                    takeFeedReportLocked(state)
                                }
                                // A fresh run replaces the whole accumulator; its first line opens the window before parse, or at a cutoff it crossed.
                                if (state.stats.runId != session.second || state.stats.lines == 0) {
                                    val carry = state.stats.window.takeIf { state.stats.runId == session.second }
                                    val carried = carry != null && parseMark != null && carry.elapsedNow() < parseMark.elapsedNow()
                                    state.stats = FeedStats()
                                    state.stats.runId = session.second
                                    state.stats.window = if (carried) carry else parseMark
                                }
                                val feed = state.stats
                                val windowStart = feed.window ?: return@withLock
                                feed.lines++
                                committed = true
                                committedFeedSampleCount++
                                feed.chars += line.length
                                feed.events += events.size
                                feed.parseSum += parseDuration
                                if (parseDuration > feed.parseMax) feed.parseMax = parseDuration
                                feed.dispatchSum += dispatchDuration
                                if (dispatchDuration > feed.dispatchMax) feed.dispatchMax = dispatchDuration
                                val key = feed.runId to feed
                                if (windowStart.elapsedNow() >= FeedProfiling.reportInterval) {
                                    reportKey = key
                                } else {
                                    arm = key
                                }
                            }
                            afterFeedSampleAttempt?.invoke()
                            // Arm before any sink can park: the timer keeps the window's own deadline.
                            arm?.let { key ->
                                val installed = feedTimerState.value.second
                                if (installed == null || installed.first != key || !installed.second.isActive) {
                                    // A key is only made from a committed sample, so its window is open.
                                    armFeedTimer(key, key.second.window!!)
                                }
                            }
                            // An overdue window is taken here; a longer interval can reject the take, so re-arm it.
                            reportKey?.let { key ->
                                val stale = feedTimerState.getAndUpdate { it.first to null }.second
                                stale?.second?.cancel()
                                if (takeFeedReport(key) == null) armFeedTimer(key, key.second.window!!)
                            }
                            if (committed) feedStall("dispatch", dispatchDuration, line.length, events.size, dispatchEndedAt!!)
                        }
                    } else {
                        // This is the strange mode to read books and create characters
                        // A mode tag can hand back partway through the buffer, and what is left
                        // of it is raw text again - ahead of anything still on the socket.
                        val text =
                            if (pendingText.isNotEmpty()) {
                                pendingText.also { pendingText = "" }
                            } else {
                                socket.readAvailable()
                            }
                        if (text == null) break
                        // check for <mode> tag
                        val modeStart = text.indexOf("<mode")
                        if (modeStart >= 0) {
                            rawPrint(text.substring(0, modeStart))
                            parseText = true
                            // Everything from the tag on is protocol. Buffer it for the branch
                            // above rather than parsing it here: it may hold several lines, and
                            // the read can stop mid-line, in which case the next one finishes it.
                            pendingText = text.substring(modeStart)
                        } else {
                            rawPrint(text)
                        }
                    }
                } catch (e: IOException) {
                    logger.d(e) { "IO exception: " + e.message }
                    break
                }
            }
        }

        scope.launch {
            if (mode is ConnectionMode.Direct) {
                socket.write(mode.key + "\n")
                logger.d { "Sent key" }
                socket.write("/FE:WRAYTH /VERSION:1.0.1.28 /P:SAGA /XML\n")
                logger.d { "Sent FE info" }
            }
            try {
                feedLoop()
                // A peer EOF can land after a window's deadline but before its timer runs; take the
                // overdue window now, since the teardown below retires the timer and seals its channel.
                if (!locallyClosed && !feedTimerState.value.first) takeFeedReport()
            } finally {
                // Stopping or losing the connection retires any timer armed for this read loop.
                retireFeedTimer()
                feedState?.reports?.close()
                feedState?.stalls?.close()
            }
            // Teardown never waits on the publisher: a parked report sink must not hold a socket open.
            disconnected()
        }
    }

    private suspend fun handleEvent(event: WraythEvent) {
        when (event) {
            WraythHandledEvent -> {}

            is WraythModeEvent -> {
                if (event.id.equals("cmgr", true)) {
                    parseText = false
                }
            }

            is WraythStreamEvent -> {
                lineBuffer.discardComponent()
                flushBuffer(true)
                val id = event.id ?: "main"
                if (event.needsWindow && id != "main" && id !in windows) {
                    // Wrayth reports this back to the server as an error and leaves the text where
                    // it was, so it shows, and scripts match it, as if the push had not been sent.
                    // Said once per stream, since a game that does it will do it on every line.
                    if (undeclaredStreams.add(id)) {
                        getMainStream().appendLine(
                            StyledString(
                                "The game sent text to a window it never declared (\"$id\"); showing it here instead",
                                WarlockStyle.Error,
                            ),
                        )
                    }
                } else {
                    currentStream = getStream(id)
                }
            }

            is WraythClearStreamEvent -> {
                getStream(event.id).clear()
            }

            is WraythDataReceivedEvent -> {
                bufferText(StyledString(event.text))
            }

            is WraythWorldEvent -> {
                bufferText(StyledString(event.text))
            }

            is WraythEolEvent -> {
                // We're working under the assumption that an end tag is always on the same line as the start tag
                flushBuffer(event.ignoreWhenBlank)
            }

            is WraythAppEvent -> {
                val game = event.game
                val character = event.character
                if (game != null && character != null) {
                    val characterId = "${event.game}:${event.character}".lowercase()
                    _characterId.value = characterId
                    logMutex.withLock {
                        if (logClosed || logClosing) return@withLock
                        logName = "${event.game}_${event.character}"
                        val pending = logBuffer.toList()
                        logBuffer.clear()
                        if (pending.isNotEmpty()) {
                            ensureLogWorker()
                            pending.forEach { task -> logTasks.trySend { task() } }
                        }
                    }
                    if (characterRepository.getCharacter(characterId) == null) {
                        CoroutineScope(ioDispatcher).launch {
                            characterRepository.saveCharacter(
                                GameCharacter(
                                    id = characterId,
                                    gameCode = game,
                                    name = character,
                                ),
                            )
                        }
                    }
                    _gameName.value = game
                    _characterName.value = character
                }
            }

            is WraythOutputEvent -> {
                monospace = event.className?.equals("mono", true) ?: false
            }

            is WraythStyleEvent -> {
                currentStyle = event.style
            }

            is WraythPushStyleEvent -> {
                styleStack.addLast(event.style)
            }

            WraythPopStyleEvent -> {
                styleStack.removeLastOrNull()
            }

            is WraythPromptEvent -> {
                currentTypeAhead.update { max(0, it - 1) }
                styleStack.clear()
                lineBuffer.discardComponent()
                currentStyle = null
                currentStream = null
                if (!isPrompting) {
                    getMainStream().appendPartial(
                        StyledString(event.text).let { if (monospace) it.applyMonospace() else it },
                        isPrompt = true,
                    )
                    isPrompting = true
                }
                notifyListeners(ClientPromptEvent)
            }

            is WraythTimeEvent -> {
                val newTime = Instant.fromEpochSeconds(event.time)
                val now = Clock.System.now()
                val adjustedTime = now + delta
                if (event.time > adjustedTime.epochSeconds) {
                    // We're in the previous second
                    delta = newTime - now
                } else if (event.time < adjustedTime.epochSeconds) {
                    // We're in the next second
                    delta = newTime + 1.seconds - now
                }
            }

            is WraythRoundTimeEvent -> {
                event.time.toLongOrNull()?.let {
                    _roundTimeEnd.value = it
                }
            }

            is WraythCastTimeEvent -> {
                event.time.toLongOrNull()?.let {
                    _castTimeEnd.value = it
                }
            }

            is WraythIndicatorEvent -> {
                if (event.visible) {
                    _indicators.update { it + event.iconId }
                } else {
                    _indicators.update { it - event.iconId }
                }
            }

            is WraythSettingsInfoEvent -> {
                gameCode = event.instance
                // The game with a pulse to time. The window is there from the start, so it is in
                // place before the first pulse comes, up to a minute or so in.
                if (event.instance?.startsWith("GS") == true) {
                    openTimersWindow()
                }

                // We don't actually handle server settings

                // The connection hangs until an empty command is sent, matches Wrayth
                sendCommandDirect("")
            }

            is WraythDialogDataEvent -> {
                if (event.id == null) {
                    dialogDataId?.let { windowRegistry.getOrCreatePanel(it).updateState() }
                }
                dialogDataId = event.id
                if (event.clear && event.id != null) {
                    this@WraythClient.windowRegistry.getOrCreatePanel(event.id).clear()
                    streamBoxes.values.removeAll { it.panelId == event.id }
                }
            }

            is WraythDialogObjectEvent -> {
                dialogDataId?.let {
                    val data = event.data
                    if (data is PanelObject.StreamBox) streamBoxes[data.id] = StreamBoxSlot(panelId = it, box = data)
                    windowRegistry.getOrCreatePanel(it).setObject(data)
                }
            }

            is WraythDynaStreamEvent -> {
                val id = event.id
                if (id != null) {
                    if (id in streamBoxes) {
                        // The text around it is still one line, so it is set aside rather than flushed.
                        lineBuffer.openDiversion()
                        openDynaStream = DynaStreamTarget.Box(id)
                    } else {
                        // No panel holds a box by that name: a stream window does, as dynaStream was
                        // read before streamBoxes were.
                        handleEvent(WraythStreamEvent(id))
                        openDynaStream = DynaStreamTarget.Stream
                    }
                } else {
                    when (val open = openDynaStream) {
                        is DynaStreamTarget.Box -> {
                            val text = lineBuffer.closeDiversion()
                            val slot = streamBoxes[open.id]
                            if (slot != null && text != null && text.toText().isNotEmpty()) {
                                val previous = slot.box.text
                                updateStreamBox(slot, if (previous == null) text else previous + StyledString("\n") + text)
                            }
                        }

                        DynaStreamTarget.Stream -> {
                            handleEvent(WraythStreamEvent(null))
                        }

                        // A closing tag with nothing open, such as the end of a dynaStream with no id.
                        null -> {}
                    }
                    openDynaStream = null
                }
            }

            is WraythClearDynaStreamEvent -> {
                streamBoxes[event.id]?.let { updateStreamBox(it, null) }
            }

            is WraythCompassEndEvent -> {
                notifyListeners(ClientCompassEvent(directions.toPersistentHashSet()))
                directions.clear()
            }

            is WraythDirectionEvent -> {
                directions += event.direction
            }

            is WraythLeftEvent -> {
                _leftHand.value = event.value
            }

            is WraythRightEvent -> {
                _rightHand.value = event.value
            }

            is WraythSpellEvent -> {
                _spellHand.value = event.value
            }

            is WraythComponentDefinitionEvent -> {
                // bufferText styles this the way it styles the text either side of it on the line,
                // and content substituted in later renders with that.
                bufferText(
                    text =
                        StyledString(
                            persistentListOf(
                                StyledStringVariable(
                                    name = event.id,
                                    styles = persistentListOf(),
                                ),
                            ),
                        ),
                )
                lineBuffer.openComponent(event.id)
            }

            is WraythComponentStartEvent -> {
                lineBuffer.openComponent(event.id)
            }

            WraythComponentEndEvent -> {
                val closed = lineBuffer.closeComponent()
                if (closed != null) {
                    val (id, value) = closed
                    // Either replace the component in the map with the new value
                    //  or remove the component from the map (if we got an empty one)
                    componentsMutex.withLock {
                        components =
                            if (value.substrings.isEmpty()) {
                                components.removing(id)
                            } else {
                                components.putting(id, value)
                            }
                    }
                    windowRegistry.updateComponent(id, value)
                } else {
                    // mismatched component tags?
                }
            }

            is WraythNavEvent -> {
                _roomId.value = event.roomId
                // Room meta stays: the game sends <roommeta> ahead of <nav> (at login, at least),
                // and the next room's replaces it. Saga keeps it the same way.
                _creatures.value = emptyMap()
                notifyListeners(ClientNavEvent)
            }

            is WraythPulseEvent -> {
                // Timed from receipt rather than from the pulse's own time: that is on the game's
                // clock, which getCurrentTime() corrects as prompts come in, and a correction would
                // move the countdown. Capturing here also keeps collector delays from extending it.
                val received = timerTimeSource.markNow()
                val info =
                    PulseInfo(
                        time = getCurrentTime(),
                        manaNext = event.manaNext,
                        minSeconds = event.minSeconds,
                        maxSeconds = event.maxSeconds,
                    )
                timerPulse.value = TimedPulse(info = info, received = received)
                _lastPulse.value = info
                openTimersWindow()
            }

            is WraythCreatureStatusEvent -> {
                _creatures.update { it + (event.status.exist to event.status) }
            }

            is WraythRoomMetaEvent -> {
                // As Saga does: one sent inside another stream (a remote view of some other
                // room) isn't about this room.
                if (currentStream.isMainStream) {
                    _roomMeta.value = event.roomMeta
                }
            }

            is WraythObjectivesStartEvent -> {
                objectivesAction = event.action
                objectivesBatch = mutableListOf()
            }

            is WraythObjectiveEvent -> {
                objectivesBatch?.add(ObjectiveBuilder(event.attributes))
            }

            is WraythObjectiveChildEvent -> {
                objectivesBatch?.lastOrNull()?.addChild(event.name, event.attributes)
            }

            WraythObjectivesEndEvent -> {
                objectivesBatch?.let { batch ->
                    _objectives.update { applyObjectives(it, objectivesAction, batch.map { builder -> builder.build() }) }
                }
                objectivesBatch = null
                objectivesAction = null
            }

            is WraythBackgroundEvent -> {
                handleBackground(event)
            }

            is WraythStreamWindowEvent -> {
                addWindow(event.window)
            }

            is WraythDialogWindowEvent -> {
                // Every panel the game opens is registered, resident or not, so it has a title and a
                // type to render with. Resident is what decides whether it may be saved, not whether
                // we know about it. An openDialog for a panel that is already up is the game updating
                // its contents, which the nested dialogData has already done by now.
                val window = event.window
                lateinit var info: WindowInfo
                _windowInfo.update { windowInfo ->
                    val existing = windowInfo.firstOrNull { it.name == window.id }
                    info =
                        WindowInfo(
                            name = window.id,
                            title = window.title,
                            subtitle = null,
                            windowType = WindowType.PANEL,
                            showTimestamps = false,
                            backgroundImage = existing?.backgroundImage,
                            resident = window.resident,
                            location = WindowLocation.fromProtocol(window.location),
                            requestedWidth = window.width,
                            requestedHeight = window.height,
                        )
                    windowInfo.replaceOrAdd(info) { it.name == info.name }
                }
                notifyListeners(ClientWindowInfoEvent(info))
                // The vitals and command bars are chrome we draw ourselves, so a panel bound for
                // one is registered above but never opened as a window in the layout.
                if (!info.location.isChrome) {
                    notifyListeners(ClientOpenWindowEvent(name = window.id))
                }
            }

            is WraythCloseDialogEvent -> {
                streamBoxes.values.removeAll { it.panelId == event.id }
                notifyListeners(ClientCloseWindowEvent(name = event.id))
            }

            is WraythActionEvent -> {
                bufferText(
                    StyledString(
                        text = event.text,
                        style = WarlockStyle.Link(WarlockAction.SendCommand(event.command)),
                    ),
                )
            }

            is WraythOpenUrlEvent -> {
                try {
                    val url = resolve(baseUri, Uri.parse(event.url))
                    notifyListeners(ClientOpenUrlEvent(url))
                } catch (_: Exception) {
                    // Silently ignore exceptions
                }
            }

            is WraythUpdateVerbsEvent -> {
                // Load before asking, so a server that answers "nothing new" leaves us with a full
                // set of commands rather than none. Without a cached list the serial is 1, which is
                // what the real client sends when it has only the list that shipped with it.
                val listName = event.listName
                verbListName = listName
                // Only on the way in: this tag arrives more than once a session, and by the second
                // time the list is already in hand and the file has nothing newer to say.
                val cached = if (commandListSerial == null) listName?.let { commandListStore?.load(it) } else null
                if (cached != null) {
                    commandListSerial = cached.serial
                    cliCoords =
                        cliCoords.mutate { map ->
                            cached.commands.forEach { map[it.coord] = it }
                        }
                }
                sendCommandDirect("_menu update ${commandListSerial ?: "1"}")
            }

            is WraythCmdTimestampEvent -> {
                // Arrives just after `</cmdlist>`, so the entries it names are already merged in.
                commandListSerial = event.serial
                verbListName?.let { commandListStore?.save(it, event.serial, cliCoords.values) }
            }

            is WraythStartCmdList -> {
                // ignore for now
            }

            is WraythEndCmdList -> {
                cliCoords =
                    cliCoords.mutate { map ->
                        cliCache.forEach { cli ->
                            map[cli.coord] = cli
                        }
                    }
                cliCache.clear()
            }

            is WraythCliEvent -> {
                cliCache.add(event.cmd)
            }

            is WraythPushCmdEvent -> {
                handlePushCmd(event)
            }

            is WraythMenuStartEvent -> {
                event.id?.let {
                    currentMenuId = it
                }
            }

            is WraythMenuItemEvent -> {
                handleMenuItem(event)
            }

            is WraythMenuEndEvent -> {
                _menuData.update { menu ->
                    if (menu.id != currentMenuId) {
                        menu
                    } else {
                        menu.copy(items = cachedMenuItems.toPersistentList())
                    }
                }
                cachedMenuItems.clear()
            }

            is WraythUnhandledTagEvent -> {
                // Once per tag name, and only when debug output is on: a tag we do not handle is
                // usually harmless, but it is the first thing to look for when something the game
                // sent did not show up, and it is invisible from inside the game otherwise.
                if (event.firstSighting && logger.config.minSeverity <= Severity.Debug) {
                    getMainStream().appendLine(
                        StyledString(
                            "unhandled tag: <${event.tag}>",
                            WarlockStyle.Error,
                        ),
                    )
                }
            }

            is WraythParseErrorEvent -> {
                getMainStream().appendLine(
                    StyledString(
                        "parse error: ${event.text}",
                        WarlockStyle.Error,
                    ),
                )
            }

            is WraythResourceEvent -> {
                flushBuffer(true)
                gameCode?.filter { it.isLetter() }?.lowercase()?.let { code ->
                    val url = "https://www.play.net/bfe/$code-art/${event.picture}.jpg"
                    logger.d { "Got resource: $url" }
                    (currentStream ?: getMainStream()).appendResource(url)
                    if (currentStream.isMainStream) {
                        isPrompting = false
                    }
                }
            }
        }
    }

    private suspend fun handleBackground(event: WraythBackgroundEvent) {
        var updatedWindow: WindowInfo? = null
        _windowInfo.update { currentWindowInfo ->
            val index = currentWindowInfo.indexOfFirst { it.name == event.windowName }
            if (index != -1) {
                val window = currentWindowInfo[index]
                val backgroundImage =
                    if (event.image != null) {
                        ClientBackgroundImage(
                            image = resolveBackgroundImage(event.image),
                            mode = event.mode,
                            gradientStart = event.gradientStart,
                            gradientEnd = event.gradientEnd,
                            opacity = event.opacity,
                            horizontalAlignment = event.horizontalAlignment,
                            verticalAlignment = event.verticalAlignment,
                        )
                    } else {
                        null
                    }
                updatedWindow =
                    window.copy(
                        backgroundImage = backgroundImage,
                    )
                val updatedInfo = currentWindowInfo.toMutableList()
                updatedInfo[index] = updatedWindow
                updatedInfo
            } else {
                currentWindowInfo
            }
        }
        updatedWindow?.let { notifyListeners(ClientWindowInfoEvent(it)) }
    }

    private fun handlePushCmd(event: WraythPushCmdEvent) {
        val cmd = event.cmd
        if (cmd.coord != null) {
            val action =
                WarlockAction.SendCommandWithLookup {
                    val cmdDef = cliCoords[cmd.coord]
                    if (cmdDef != null) {
                        replaceTemplateSymbols(
                            text = cmdDef.command,
                            cmdNoun = cmd.noun,
                            cmdId = cmd.exist,
                            eventNoun = null,
                        )
                    } else {
                        print(
                            StyledString(
                                "Could not find cli for coord: ${cmd.coord}",
                                WarlockStyle.Error,
                            ),
                        )
                        ""
                    }
                }
            styleStack.addLast(
                WarlockStyle.Link(action),
            )
        } else if (cmd.exist != null) {
            styleStack.addLast(
                WarlockStyle.Link(
                    WarlockAction.OpenMenu { requestMenu(cmd) },
                ),
            )
        } else {
            styleStack.addLast(WarlockStyle(""))
        }
    }

    private fun handleMenuItem(event: WraythMenuItemEvent) {
        cliCoords[event.coord]?.let { command ->
            val cmd = currentCmd
            if (cmd != null) {
                cachedMenuItems.add(
                    WarlockMenuItem(
                        label =
                            replaceTemplateSymbols(
                                text = command.menu,
                                cmdNoun = cmd.noun,
                                cmdId = cmd.exist,
                                eventNoun = event.noun,
                            ),
                        category = command.category,
                        action = {
                            sendCommand(
                                replaceTemplateSymbols(
                                    text = command.command,
                                    cmdNoun = cmd.noun,
                                    cmdId = cmd.exist,
                                    eventNoun = event.noun,
                                ),
                            )
                        },
                    ),
                )
            }
        }
    }

    private suspend fun updateStreamBox(
        slot: StreamBoxSlot,
        text: StyledString?,
    ) {
        val box = slot.box.copy(text = text)
        streamBoxes[box.id] = slot.copy(box = box)
        val panel = windowRegistry.getOrCreatePanel(slot.panelId)
        panel.setObject(box)
        panel.updateState()
    }

    private fun bufferText(text: StyledString) {
        var styledText = text
        currentStyle?.let { styledText = styledText.applyStyle(it) }
        styleStack.forEach { styledText = styledText.applyStyle(it) }
        if (monospace) styledText = styledText.applyMonospace()
        lineBuffer.append(styledText)
    }

    private suspend fun appendToStream(
        styledText: StyledString,
        stream: TextStream,
        ignoreWhenBlank: Boolean,
    ) {
        val reachedMain = doAppendToStream(styledText, stream, ignoreWhenBlank)
        val publish = streamLineFeed.isWatched(stream.id)
        // Most lines are in streams nobody is collecting: nothing more to do for them.
        if (!reachedMain && !publish) return
        val text = styledText.toText()
        if (text.isNotBlank()) {
            val event = ClientTextEvent(text, stream.id)
            if (publish) streamLineFeed.send(event)
            if (reachedMain) {
                logSimple { text }
                notifyListeners(event)
            }
        }
    }

    /** Appends the line to [stream], and to the stream it falls back to; true if main got it. */
    private suspend fun doAppendToStream(
        styledText: StyledString,
        stream: TextStream,
        ignoreWhenBlank: Boolean,
    ): Boolean {
        if (ignoreWhenBlank && styledText.isBlank()) {
            return false
        }
        stream.appendLine(styledText, ignoreWhenBlank)
        if (stream.isMainStream) {
            isPrompting = false
            return true
        } else {
            // send text to `ifClosed` stream, if stream isn't main
            windows[stream.id]?.ifClosed?.let { ifClosed ->
                val ifClosedStream = getStream(ifClosed)
                if (ifClosedStream.isMainStream) {
                    isPrompting = false
                }
                val style = windows[stream.id]?.styleIfClosed
                ifClosedStream.appendLine(
                    text = style?.let { styledText.applyStyle(WarlockStyle(it)) } ?: styledText,
                    ignoreWhenBlank = ignoreWhenBlank,
                    showWhenClosed = stream.id,
                )
                return ifClosedStream.isMainStream
            }
            return false
        }
    }

    private suspend fun flushBuffer(ignoreWhenBlank: Boolean) {
        // Null while a component is still open: its content is not the line's, and the line is not
        // finished until the component that interrupted it closes.
        val styledText = lineBuffer.takeLine() ?: return
        appendToStream(styledText, currentStream ?: getMainStream(), ignoreWhenBlank)
    }

    override suspend fun sendCommand(line: String): SendCommandType =
        withContext(NonCancellable) {
            printCommand(line)
            commandQueue.send(line)
            SendCommandType.COMMAND
        }

    override suspend fun sendWidgetCommand(
        command: String,
        echo: String?,
    ) {
        // Wrayth semantics: the widget's cmd goes to the server as-is (it is often an internal form
        // like "_ready weapon") and only the echo attribute, when present, is shown to the user.
        echo?.let { printCommand(it) }
        sendCommandDirect(command)
    }

    override fun requestMenu(
        exist: String,
        noun: String?,
    ): Int = requestMenu(WraythCmd(coord = null, noun = noun, exist = exist))

    private fun requestMenu(cmd: WraythCmd): Int {
        val menuId = menuCount++
        _menuData.value = WarlockMenuData(menuId, emptyList())
        currentCmd = cmd
        scope.launch {
            sendCommandDirect("_menu #${cmd.exist} $menuId")
        }
        return menuId
    }

    override suspend fun sendCommandDirect(command: String) {
        withContext(writeContext) {
            try {
                logger.d { "Writing command: $command" }
                socket.write("<c>$command\n")

                logSimple { ">$command" }
                logComplete { "<command>$command</command>" }
            } catch (e: IOException) {
                print(StyledString("Could not send command: ${e.message}", WarlockStyle.Error))
            }
        }
    }

    override fun disconnect() {
        locallyClosed = true
        retireFeedPublishers?.invoke()
        // A user-requested disconnect is a clean shutdown whose transport may flush remote state.
        if (claimDisconnect()) closeTransport(cleanShutdown = true)
        scope.launch {
            getMainStream().appendLine(StyledString("Closed connection to server."))
        }
    }

    private suspend fun disconnected() {
        if (claimDisconnect()) {
            // Close first: a blocked server-close notice must never hold the transport open.
            closeTransport(cleanShutdown = false)
            scope.launch {
                getMainStream().appendLine(
                    StyledString(text = "Connection closed by server.", style = WarlockStyle.Echo),
                )
            }
        }
        // Signals that the read loop finished its disconnect path, claimed or not.
        afterDisconnectAttempt?.invoke()
    }

    // Retire now: the read loop may still be held in dispatch, and a retired timer blocks new samples.
    private fun claimDisconnect(): Boolean {
        retireFeedTimer()
        return closeClaimed.compareAndSet(false, true)
    }

    private fun closeTransport(cleanShutdown: Boolean) {
        try {
            if (cleanShutdown) {
                socket.close()
            } else {
                socket.closeWithoutSync()
            }
        } catch (_: IOException) {
            // Ignore exception
        }
        // Publish only after the close attempt, so observers tearing down do not race the transport.
        _disconnected.value = true
    }

    private suspend fun rawPrint(text: String) {
        logComplete { text }
        logSimple { text }
        isPrompting = false
        val lines = text.split(newLinePattern)
        val mainStream = getMainStream()
        lines.dropLast(1).forEach { fullLine ->
            mainStream.appendPartialAndEol(StyledString(fullLine).applyMonospace())
        }
        mainStream.appendPartial(StyledString(lines.last()).applyMonospace(), isPrompt = false)
    }

    override suspend fun print(message: StyledString) {
        withContext(ioDispatcher) {
            val stream = getMainStream()
            stream.appendLine(if (monospace) message.applyMonospace() else message)
            notifyText(ClientTextEvent(message.toText(), stream.id))
        }
    }

    suspend fun printCommand(command: String) {
        withContext(ioDispatcher) {
            val styled = StyledString(command, WarlockStyle.Command)
            val stream = getMainStream()
            stream.appendPartialAndEol(if (monospace) styled.applyMonospace() else styled)
            notifyText(ClientTextEvent(command, stream.id))
        }
    }

    override suspend fun debug(message: String) {
        val debugStream = getStream("debug")
        val watched = streamLineFeed.isWatched("debug")
        // This is every line from the server: skip it entirely for a stream nobody is showing.
        if (!debugStream.hasSubscribers && !watched) return
        if (debugStream.hasSubscribers) {
            doAppendToStream(StyledString(message), debugStream, false)
        }
        if (watched && message.isNotBlank()) {
            streamLineFeed.send(ClientTextEvent(message, "debug"))
        }
    }

    override suspend fun appendDebug(message: String) {
        appendClientLine(StyledString(message), getStream("debug"))
    }

    override suspend fun scriptDebug(message: String) {
        appendClientLine(StyledString(message), getStream("scriptoutput"))
    }

    // A line the client writes to one of its own streams. It is on [streamLines], like every
    // stream's, but not on [eventFlow], which has never carried these.
    private suspend fun appendClientLine(
        text: StyledString,
        stream: TextStream,
    ) {
        doAppendToStream(text, stream, false)
        // debug() has every line from the server: skip the copy unless someone wants it.
        if (!streamLineFeed.isWatched(stream.id)) return
        val plain = text.toText()
        if (plain.isNotBlank()) {
            streamLineFeed.send(ClientTextEvent(plain, stream.id))
        }
    }

    override suspend fun getStream(name: String): TextStream = windowRegistry.getOrCreateStream(name)

    override fun setMaxTypeAhead(value: Int) {
        maxTypeAhead = value.coerceAtLeast(0)
    }

    private suspend fun notifyListeners(event: ClientEvent) {
        _eventFlow.emit(event)
    }

    // A main-window line written by the client itself rather than parsed from a stream.
    private suspend fun notifyText(event: ClientTextEvent) {
        if (streamLineFeed.isWatched(event.streamId)) streamLineFeed.send(event)
        notifyListeners(event)
    }

    fun setProxy(proxy: WarlockProxy) {
        this.proxy = proxy
        val generation = startWebUiGeneration()
        proxyStdOutJob?.cancel()
        proxyStdOutJob = null
        proxyStdOutJob =
            proxy.stdOut
                .onEach {
                    logger.d { "Proxy output: $it" }
                    LichWebUiUrl.parse(it)?.let { url ->
                        commitWebUiUrl(generation, url)
                    }
                    scriptDebug(it)
                }.catch {
                    logger.e(it) { "Error reading stdout" }
                }.onCompletion {
                    commitWebUiUrl(generation, null)
                }.launchIn(scope)
        proxy.stdErr
            .onEach {
                logger.d { "Proxy error: $it" }
                appendClientLine(StyledString(it, listOf(WarlockStyle.Error)), getStream("scriptoutput"))
            }.catch {
                logger.e(it) { "Error reading stderr" }
            }.launchIn(scope)
    }

    private suspend fun addWindow(window: WraythStreamWindow) {
        val stream = getStream(window.name)
        stream.showTimestamps(window.timestamp)
        stream.setApplyStyling(window.applyStyling)
        windows[window.name] = window
        lateinit var info: WindowInfo
        _windowInfo.update { windowInfo ->
            val existing = windowInfo.firstOrNull { it.name == window.name }
            info =
                WindowInfo(
                    name = window.name,
                    title = window.title,
                    subtitle = window.subtitle,
                    windowType = WindowType.STREAM,
                    showTimestamps = window.timestamp,
                    backgroundImage = existing?.backgroundImage,
                    nameFilterOption = window.nameFilterOption,
                    location = WindowLocation.fromProtocol(window.location),
                    followsNewText = !window.scrollsManually,
                )
            windowInfo.replaceOrAdd(info) { it.name == window.name }
        }
        notifyListeners(
            ClientWindowInfoEvent(info),
        )
    }

    /**
     * Describes the client's own Timers window without opening it, so that one the character's saved
     * layout restores has its title and contents before any pulse.
     */
    private suspend fun announceTimersWindow() {
        // Placed and sized as the game's own timer panels (Buffs, Cooldowns) are.
        val info =
            WindowInfo(
                name = TIMERS_WINDOW,
                title = "Timers",
                subtitle = null,
                windowType = WindowType.PANEL,
                showTimestamps = false,
                backgroundImage = null,
                location = WindowLocation.RIGHT,
                requestedHeight = 150,
            )
        _windowInfo.update { it + info }
        notifyListeners(ClientWindowInfoEvent(info))
    }

    /** Opens the Timers window, the first time it is asked to. */
    private suspend fun openTimersWindow() {
        if (timersWindowOpened) return
        timersWindowOpened = true
        notifyListeners(ClientOpenWindowEvent(name = TIMERS_WINDOW))
    }

    /** Counts the Timers window's rows down, on the last pulse's own second boundaries. */
    private suspend fun keepTimersCurrent() {
        val panel = windowRegistry.getOrCreatePanel(TIMERS_WINDOW)
        var waiting = false
        try {
            combine(timerPulse, _disconnected) { pulse, disconnected -> pulse.takeUnless { disconnected } }
                .collectLatest { timed ->
                    if (timed != null) waiting = false
                    val pulse = timed?.info
                    val received = timed?.received
                    do {
                        val sincePulse = received?.elapsedNow() ?: Duration.ZERO
                        pulseTimerObjects(pulse, sincePulse).forEach { panel.setObject(it) }
                        panel.updateState()
                        if (pulse == null) {
                            waiting = true
                            break
                        }
                        delay((1000L - sincePulse.inWholeMilliseconds.mod(1000L)).milliseconds)
                        // Past two pulses' time neither row changes any more.
                    } while (sincePulse <= (pulse.minSeconds * 2).seconds)
                }
        } finally {
            // A local close cancels this collector before the transport publishes _disconnected, so
            // the combine never sees it. Stop here: once the countdown writes are done, leave the
            // rows waiting instead of frozen on their last countdown.
            if (!waiting) {
                withContext(NonCancellable) {
                    pulseTimerObjects(pulse = null, sincePulse = Duration.ZERO).forEach { panel.setObject(it) }
                    panel.updateState()
                }
            }
        }
    }

    override fun getComponents(): Map<String, StyledString> = components

    override fun getComponent(name: String): StyledString? = components.getIgnoringCase(name)

    override suspend fun closeAndAwait() {
        // An awaited close is the explicit exit path: its transport handshake may sync remote state.
        val timers = timersJob
        close(cleanShutdown = true)
        // close() cancelled the timer collector; wait for it to leave the panel waiting before
        // teardown returns, even when the caller itself is cancelled.
        withContext(NonCancellable) {
            timers?.join()
        }
        try {
            socket.closeAndAwait()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The transport may already have been closed by the read loop.
        }
    }

    override fun close() {
        close(cleanShutdown = false)
    }

    private fun close(cleanShutdown: Boolean) {
        // Retire feed admission before cancelling: a read loop parked in its commit gate is not cancellable there and could otherwise commit a sample and publish a stall after close.
        locallyClosed = true
        retireFeedPublishers?.invoke()
        val claimed = claimDisconnect()
        startWebUiGeneration()
        scope.cancel()
        proxyStdOutJob?.cancel()
        proxyStdOutJob = null
        // Off [scope], which was just cancelled: the logger is retired even after the session ends.
        CoroutineScope(ioDispatcher).launch {
            logMutex.withLock {
                if (logClosed || logClosing) return@withLock
                logClosing = true
                ensureLogWorker()
                logTasks.trySend {
                    try {
                        logMutex.withLock {
                            logClosed = true
                            logBuffer.clear()
                            logName?.let { fileLogging.closeLogger(it) }
                            logName = null
                        }
                    } finally {
                        logTasks.close()
                    }
                }
            }
        }
        // Only the close claim's owner releases the transport and publishes its completion.
        if (claimed) closeTransport(cleanShutdown)
        proxy?.close()
        proxy = null
    }

    private suspend fun logComplete(message: () -> String) = logBuffered { name -> fileLogging.logComplete(name, message) }

    private suspend fun logSimple(message: () -> String) = logBuffered { name -> fileLogging.logSimple(name, message) }

    private suspend fun logBuffered(write: suspend (String) -> Unit) {
        logMutex.withLock {
            if (logClosed || logClosing) return
            val name = logName
            if (name != null) {
                ensureLogWorker()
                logTasks.trySend { write(name) }
            } else {
                if (logBuffer.size >= MAX_LOG_BUFFER_SIZE) logBuffer.removeFirst()
                logBuffer.addLast { logName?.let { write(it) } }
            }
        }
    }

    private fun ensureLogWorker() {
        if (logWorker != null) return
        logWorker =
            CoroutineScope(ioDispatcher).launch {
                for (task in logTasks) {
                    runCatching { task() }.onFailure { logger.e(it) { "File logging failed" } }
                }
            }
    }

    private suspend fun getMainStream() = getStream("main")

    private fun replaceTemplateSymbols(
        text: String,
        cmdNoun: String?,
        cmdId: String?,
        eventNoun: String?,
    ): String =
        text
            .replace("@", cmdNoun ?: "")
            .replace("#", cmdId?.let { "#$it" } ?: "")
            .replace("%", eventNoun ?: "")

    companion object {
        internal const val MAX_LOG_BUFFER_SIZE = 2000
    }
}

val TextStream?.isMainStream
    get() = this == null || this.id == "main"

private sealed interface DynaStreamTarget {
    // A panel's streamBox, gathering the dynaStream's text until it closes.
    data class Box(
        val id: String,
    ) : DynaStreamTarget

    // A stream window, written to as a pushStream would be.
    data object Stream : DynaStreamTarget
}

// A streamBox as last sent to [panelId], with whatever dynaStream text it holds by now.
private data class StreamBoxSlot(
    val panelId: String,
    val box: PanelObject.StreamBox,
)

private val windowsAbsolutePathRegex = Regex("^[A-Za-z]:[\\\\/].*")

private fun resolveBackgroundImage(image: String): String {
    val path = image.trim()
    if (path.startsWith('/')) {
        return "file://$path"
    }
    if (windowsAbsolutePathRegex.matches(path)) {
        return "file:///${path.replace('\\', '/')}"
    }
    return path
}
