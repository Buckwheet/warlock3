SIZE_GUARD_MAX: 400
# Issue #18: Frame-stall diagnostics: say what a long frame gap actually is   [spec v1]

## Problem
`PerformanceMonitor` reports `fps` and `frameMaxMs` from the interval between consecutive frame callbacks (`recordFrameNanos`, window of the last `MAX_FRAMES = 120`). Live runs showed `frameMaxMs` readings of ~1 s (996 ms, 1189 ms) with GC at 0 ms, a healthy text pipeline (stream-queue wait 0.3 ms, parse 0.2 ms) and the UI thread sampled in ordinary places (native window wait, Skia flush/draw) by a JFR recording. The number says "a gap happened" but not **what the gap was**. Two very different things look identical in it:
1. the window was not being presented (minimized, occluded, unfocused and throttled by the OS), so the frame clock legitimately paused, and
2. a real stall: the UI/render thread was blocked or the GPU/driver present took a second.

Also: `FrameTimingEffect` (`desktopApp/src/main/kotlin/warlockfe/warlock3/app/WarlockApp.kt`) loops `withFrameNanos`, and awaiting a frame **requests** the next one. So while profiling is on the app redraws at display rate even with nothing to show (idle readings of 66-177 fps with zero incoming lines prove it). Profiling therefore changes what it measures. This must be documented, and the new detector must not make it worse.

## Goal
When the gap between two frames is long, emit one `frame_stall` event that records how long it was, whether the window was focused, and **what the UI thread's stack was while the gap was still happening**, so a reader can tell (1) from (2) and, for (2), see where the thread was stuck. Nothing else about the existing metrics changes.

## What already exists (reuse it, do not duplicate it)
- `FrameTimingEffect(monitor, enabled, awaitFrameNanos)` in `WarlockApp.kt`: the one place frames are awaited; its `awaitFrameNanos` is injectable and tested (see `desktopApp/src/test/.../PerformanceMonitorTest.kt`, the tests around "the stopped effect kept requesting frames": they count frame requests with a fake clock).
- The stall-event pattern: `FeedStallEvent`/`StreamStallEvent` flow `PerformanceMonitor.recordFeedStall` (bounded `ArrayDeque`, like `feedStallEvents`) -> `TelemetrySink.feedStall` -> `recorder.recordEvent("feed_stall", event.toTelemetryBody())` (`TelemetrySink.kt`). `frame_stall` follows exactly that pattern: a small event class, a bounded in-memory list on the monitor, a sink method with a no-op default, a `toTelemetryBody()`.
- Run identity: events belong to a run (`runId`); a frame that straddles a Stop/Start must not be credited to either run (same rule as `recordFrameNanos`).

## Design (implement exactly this)
1. **`FrameStallDetector`** (new file, `desktopApp/.../app/FrameStallDetector.kt`), a plain class with NO threads and NO Compose, clock injected as a `() -> Long` nanoTime. Threshold `STALL_NANOS = 250 ms` (constant). API:
   - `onFrame(uiThread: Thread, focused: Boolean?)`: called from the frame loop each frame. If a gap is open it closes it: the elapsed time is `now - lastFrame`; if `>= STALL_NANOS`, return/emit exactly ONE `FrameStallEvent(gapMs, focusedBefore, focusedAfter, stack, stackAtMs)`; then start the next gap.
   - `poll()`: called by a separate watchdog every ~50 ms. If a gap has been open `>= STALL_NANOS` and its stack has not been captured yet, capture `uiThread.stackTrace` (first 25 frames, rendered `Class.method` strings) and remember when (ms into the gap). Capture at most once per gap. A gap that never reaches the threshold captures nothing.
   - `focused` is `null` when the platform can't say. Use the focus flag already available to Compose (`LocalWindowInfo.current.isWindowFocused`) if this Compose version has it; otherwise pass `null` and say so in the doc. Do NOT invent window-state plumbing.
2. **`FrameStallEvent`**: `gapMs: Double`, `focusedBefore: Boolean?`, `focusedAfter: Boolean?`, `stack: List<String>` (empty if the gap ended before a capture), `stackAtMs: Double?`. Bounded: at most 50 events kept in memory (drop oldest), at most 25 stack frames each.
3. **Wiring**: `FrameTimingEffect` (inside the existing `LaunchedEffect(monitor, runId)`) records `Thread.currentThread()` and focus at each frame and calls `detector.onFrame`. It also launches ONE sibling coroutine on `Dispatchers.Default` that loops `delay(50); detector.poll()`. The watchdog MUST NOT request frames or touch the frame clock, and MUST end with the effect (profiling off or run change -> no polling, no events). Use `monitor.recordFrameStall(event, runId)`, which applies the same run check as `recordFrameNanos`.
4. **Telemetry**: `TelemetrySink.frameStall(event)` (no-op default), real sink writes `recorder.recordEvent("frame_stall", body)`; body fields: `gapMs`, `focusedBefore`, `focusedAfter`, `stack` (array of strings), `stackAtMs`. Add `frame_stall` to the event kinds documented for `events.jsonl`.
5. **Docs** (`docs/PERFORMANCE_MONITORING.md`, extend, never contradict): (a) `fps` and `frameMaxMs` are inter-frame intervals over the last 120 frames and read stale when the window stops presenting; (b) the profiling loop requests frames continuously, so profiling-on idle CPU is higher than profiling-off; (c) how to read a `frame_stall`: `focusedBefore=false` or `focusedAfter=false` suggests a presentation pause, `focused=true` both ends with a stack in native/Skia code suggests a real render/present stall, the stack names where.

## Do NOT
- change `recordFrameNanos`, `fps`, `frameMaxMs`, `MAX_FRAMES`, the CSV columns or `PerformanceSample` (the existing tests pin them);
- start any thread other than the one watchdog coroutine; create any file; take a JFR or a full thread dump (one thread's stack only);
- touch `core/`, `wrayth/`, `compose/`, build files, or the group-leader / mirror code.

## Required tests (presence AND absence), reusing the existing fake-clock style
Detector (pure, no Compose): no event for gaps below the threshold (249 ms) and one for exactly 250 ms; exactly ONE event per gap even if `poll` runs many times; the stack is captured once per gap and only after the threshold; a gap that ends before a capture yields an event with an empty stack and `stackAtMs = null`; `focusedBefore` and `focusedAfter` come from the two ends; `null` focus is passed through; the in-memory list is bounded at 50 and stacks at 25 frames; a fresh run starts with no open gap.
Effect/monitor (desktopApp tests, as the existing frame-timing tests): events are accepted only for the current run; profiling off or a run change stops the watchdog (no polls, no events, and the frame-request count does not grow because of it); `TelemetrySink.frameStall` writes one `frame_stall` line with the fields above.
Mutation (check by hand, REPORT it): remove the "once per gap" guard, remove the threshold comparison, and drop the run check; each must make a named test fail.

## Acceptance
Automated: `./gradlew :desktopApp:test --tests "*FrameStall*" --tests "*PerformanceMonitorTest*" --console=plain`, then the project's full check. Live (owner, after merge): run with `--profile`, minimize or alt-tab-away the window for 3 s: expect a `frame_stall` with `focusedBefore/After` showing the pause; normal play: expect none, or rare ones whose stack points at a real cause.

## Size and slicing
Production <= 150 lines, total with tests <= 400. Suggested cut (the slicer may refine): (1) `FrameStallDetector` + its pure tests; (2) `FrameStallEvent`, `PerformanceMonitor.recordFrameStall` (bounded, run-checked), `TelemetrySink.frameStall` + body + tests; (3) wire into `FrameTimingEffect` with the watchdog + effect tests; (4) docs. Each slice ~100 production lines max.

## Declared deviations / risks
- The watchdog polls every 50 ms while profiling is on; its cost is a handful of wakeups per second (declared, not measured; measure it in the live run).
- `Thread.getStackTrace()` on the UI thread is a safepoint-based call and cannot see a thread blocked inside the driver beyond the last Java frame; "stack ends in a native/Skia frame" is the most this can say about the GPU.
- Focus is only a proxy for "presented"; true minimized/occluded state is not available through the code in this repo.
