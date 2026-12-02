# Telemetry for LLMs

This guide describes the on-disk telemetry files Warlock writes today, as the code writes them: the directory layout, the header on every object, and the cursor protocol for reading them. It is written for automated readers (LLM agents). For human-facing triage, see `docs/PERFORMANCE_MONITORING.md`.

## 1. Files

Telemetry lives in a per-process directory `telemetry-<pid>` under the user data dir (`appDirs.getUserDataDir()`, see `Main.kt`). The directory is created only once a run starts (`TelemetrySink.kt`), not at process launch. Inside it:

- `snapshot.json` — one JSON object (with the standard header) rewritten atomically on each snapshot; its own `seq` counter (see below).
- `samples.jsonl` — one JSON object per line, one per recorded sample.
- `events.jsonl` — one JSON object per line, one per recorded event (e.g. `session`, `run_stopped`, `diag_captured`).
- `diag/` — diagnostics captures (histograms / thread dumps) written on demand.

Each JSONL stream rotates at 8 MiB (`8L * 1024 * 1024`). Rotation keeps 3 rotations: `.1` is the newest rotated file, `.2` the next, `.3` the oldest; the oldest is replaced by the shift. Rotated files keep the same header/seq rules as the current file. `endpoint.json` is not written (P5 not built).

## 2. Header on every object

Every object written (snapshot, samples, events) carries a header with these fields:

- `schemaVersion` — always 1 today.
- `pid` — the process pid that wrote the object. A new process gets a new `pid`.
- `runId` — the run id. A new run in the same process gets a new `runId`.
- `seq` — per-stream sequence number, starting at 1 for each new run per stream (the snapshot's header `seq` is its own counter, not the streams').
- `tsEpochMs` — epoch milliseconds of the write.
- `tsIso` — the same timestamp as an ISO-8601 string.

A body key with the same name as a header key is ignored (header keys win).

## 3. Cursor protocol

Keep `(runId, lastSeq)` per stream (samples, events, and the snapshot as applicable).

To read a stream from where you left off:

1. Read rotated files `.3`, then `.2`, then `.1`, then the current file.
2. Parse each line; skip a torn final line (an incomplete trailing line is ignored).
3. If the object's `runId` differs from your stored `runId`, it is a new session: seq restarts at 1. Nothing is renumbered — do not rewrite old files.
4. Advance `(runId, lastSeq)` to the newest object you have consumed.

## 4. Snapshot top-level fields

The snapshot writer emits exactly these top-level keys:

| field | type | meaning |
| --- | --- | --- |
| `schemaVersion` | number | Schema version of the telemetry format (always 1 today). |
| `pid` | number | Process pid that wrote the snapshot. |
| `runId` | number | Run id of the active run. |
| `seq` | number | Per-stream sequence number of this snapshot (the snapshot's own counter). |
| `tsEpochMs` | number | Epoch milliseconds of the write. |
| `tsIso` | string | Same timestamp as an ISO-8601 string. |
| `writtenAtEpochMs` | number | Epoch milliseconds at which the snapshot was written. |
| `intervalMs` | number | Sample interval in milliseconds (`TELEMETRY_INTERVAL_MS = 5_000L`). |
| `lastSeq` | object | `{ "samples": <seq>, "events": <seq> }` — the newest seq each stream has written. |
| `latestSample` | object | The last sample body, carrying `runId` and `metrics`. |
| `session` | object | Session info: `build`, `jvm` (`jvm` or `native`), `maxHeapMb`, `os`, `intervalMs`. |
| `metrics` | object | Latest metrics snapshot from the metric registry. |
| `capabilities` | object | Declared capabilities: defaults `heapMemory`, `nonHeapMemory`, `threadCount`, `gc`, plus the registry's declared capabilities. |
| `activeAlerts` | array | Currently active alerts. |
| `telemetryOverheadMs` | number | Writer time accumulated since the previous sample record was written. |
| `telemetryDropped` | number | Number of records the writer queue dropped. |
| `telemetryErrors` | number | Number of write errors the writer queue recorded. |

### Hung-app rule

A poller computes `now - writtenAtEpochMs > 3 * intervalMs`: that means the app is hung or gone.

### E. Accessibility gauge (telemetry snapshot)

Implemented in `A11yGauges.kt` (`desktopApp/src/main/kotlin/warlockfe/warlock3/app/`). `metrics["a11y.active"]` is 1 when an accessibility (UI Automation) client has switched the Nucleus/Tao accessibility tree walk on, 0 when it has not, and -1 when the switch cannot be read (the library class or method is missing, or the native library did not load). Use it to tell whether a CPU measurement run had the walk switched on.

### F. Frame gap idle counter (metric)

Written by `PipelineHistograms.kt:25` and `TelemetrySink.kt:97`. `metrics["frame_gap_idle"]` counts frame gaps that were idle rather than stalls: a gap longer than 30 s (`AlertThresholds.FRAME_IDLE_GAP_MS`), or a gap of at least 250 ms whose captured main-thread stack has the native event loop (`NativeTaoBridge.nativeRunBlocking`) as its top frame. Such a gap emits no `frame_stall` event. Read it as "the window was not drawing", not as a stall.

### G. Uncaught exception counter (metric)

`metrics["uncaught_exceptions"]` counts uncaught exceptions past the first 3 in a run (`UNCAUGHT_EVENT_LIMIT`). Those write no event. Counted by `RecorderUncaughtSink` (`TelemetrySink.kt`) through `UncaughtExceptionTelemetry` (`UncaughtExceptionTelemetry.kt`).

## 5. Event kinds

`events.jsonl` carries one JSON object per line. Each object's body is the event's payload; the header fields (`schemaVersion`, `pid`, `runId`, `seq`, `tsEpochMs`, `tsIso`) come from the standard header. Every `kind` the code writes:

- `session` — `TelemetryRecorder.kt:110`. Written once at the start of a run; body is the session info plus `capabilities`.
- `run_stopped` — `TelemetryRecorder.kt:116`. Written once when the run stops; body is empty.
- `diag_captured` — `TelemetryRecorder.kt:79`. Written when a diagnostics capture is requested; body carries `file` and `trigger`.
- `alert` — `TelemetryRecorder.kt:128`. One line per alert raised or cleared; body carries `code`, `severity`, `state`, `evidence`, `suggestion` (see `TelemetryAlert.toJson()`).
- `stream_report` — `TelemetrySink.kt:74`. Written on each stream profile report; body keys from `toTelemetryBody()` (see `TelemetrySink.kt:117` onward).
- `stream_stall` — `TelemetrySink.kt:79`. Written on a stream stall; body keys from `toTelemetryBody()`.
- `feed_report` — `TelemetrySink.kt:84`. Written on each feed profile report; body keys from `toTelemetryBody()`.
- `feed_stall` — `TelemetrySink.kt:89`. Written on a feed stall; body keys from `toTelemetryBody()`.
- `frame_stall` — `TelemetrySink.kt:95`. Written on a frame stall; body keys from `toTelemetryBody()`. Not written for a gap over 30 s, or a gap whose innermost main-thread frame is the native event loop; those increment `frame_gap_idle` and emit no event.
- `uncaught_exception` — written by `UncaughtExceptionTelemetry` on an uncaught exception, while telemetry runs (`--profile` or Help -> Performance). Body: `thread`, `exceptionClass`, `message` (at most 300 characters), `stackTop` (at most 25 frames), `causeChain` (at most 5 causes, each with `class` and `firstFrame`), `atMs`, `focusedWindowName` and `activeTab` when known, `selection` (counts and serials only) when a selection controller is reachable. At most 3 events per run; the first also requests one diagnostics bundle (trigger `UNCAUGHT_EXCEPTION`).

`samples.jsonl` is a separate stream; its records are not events and are not listed here.

## 6. Alert codes

Eleven alert codes. Five are growth-family codes. All are raised and cleared through the same gate; severity and evidence keys vary per code.

| Code | Severity | Evidence keys | Next step (suggestion) |
| --- | --- | --- | --- |
| `LEAK_SUSPECT` | `WARN` | `unit`, `slopePerHour`, `rSquared`, `window`, `first`, `last` | capture a class histogram (diagnostics, issue #16 P4) |
| `OFFHEAP_GROWTH` | `WARN` | `unit`, `slopePerHour`, `rSquared`, `window`, `first`, `last` | compare process.committedMb with heap and non-heap; check buffers.* and threads.byGroup |
| `HANDLES_GROWING` | `WARN` | `unit`, `slopePerHour`, `rSquared`, `window`, `first`, `last` | compare process.openHandles with threads.byGroup and buffers.*; capture a thread dump |
| `THREADS_GROWING` | `WARN` | `group`, `slopePerHour`, `rSquared`, `window` | capture a thread dump; compare threads.byGroup with process.openHandles |
| `HEAP_NEAR_MAX` | `WARN`, or `CRITICAL` when `fraction > 0.95` | `postGcLiveMb`, `heapMaxMb`, `fraction` | capture a class histogram and a thread dump (diagnostics, issue #16 P4) |
| `CPU_SUSTAINED` | `WARN` | `cpuLoad`, `intervals`, `topThreads` | capture diagnostics: thread dump with CPU per thread (issue #16 P4) |
| `GC_THRASH` | `WARN` | `percentOfInterval`, `thresholdPercent` | check gc.pauseMs and gc.rate, then the allocation sources in a class histogram (issue #16 P4) |
| `PARSE_SLOW` | `WARN` | `parseP95Ms`, `dispatchP95Ms`, `limitMs` | check feed.parseMaxMs and stream.execMaxMs; capture a thread dump on the parse thread (issue #16 P4) |
| `STALL_BURST` | `WARN` | `streamStalls`, `feedStalls`, `intervalDelta`, `limit` | check stream and feed stalls, then the sources of stalls (issue #16 P4) |
| `UI_FROZEN` | `CRITICAL` when `uiLagMs` over `UI_LAG_MS`, else `WARN` | `uiLagMs`, `frameMaxMs`, `framesOverBudgetIntervals` | capture a thread dump, then check the UI thread in it (issue #16 P4) |
| `TELEMETRY_DEGRADED` | `WARN` | `droppedDelta`, `errorDelta`, `overheadMs`, `budgetMs` | check telemetry writer health: queue depth, writer errors, disk latency |

`UI_FROZEN` is `CRITICAL` when the UI lag is over `UI_LAG_MS`, and `WARN` for frames over budget.

Thresholds: growth codes require at least 10 points, `rSquared >= 0.8`, and a slope of at least 50 MB/hour (`LEAK_SUSPECT`, `OFFHEAP_GROWTH`), 60 handles/hour (`HANDLES_GROWING`), or 60 threads/hour (`THREADS_GROWING`). `LEAK_SUSPECT` and `THREADS_GROWING` use a 15-minute window (180 samples at the 5 s interval) and also need at least 10 minutes of span (`last` timestamp minus `first`), plus a rise of at least 20 MB (`LEAK_SUSPECT`) or at least 20 threads (`THREADS_GROWING`), last point minus first point. `OFFHEAP_GROWTH` and `HANDLES_GROWING` keep the 20-sample window and have no rise or span rule. An alert clears only after the old part of the ramp leaves the 15-minute window, so a `LEAK_SUSPECT` or `THREADS_GROWING` alert can stay raised for up to 15 minutes after growth stops. `HEAP_NEAR_MAX` triggers when `fraction > 0.9` (`postGcLiveMb / heapMaxMb`).

Hysteresis: an alert is raised once on a bad sample and cleared once, after 2 good samples in a row.

## 7. Triage playbook

Each alert code in section 6 mapped to the next step and the matching section of `docs/PERFORMANCE_MONITORING.md`.

| Code | Next step | Section of `PERFORMANCE_MONITORING.md` |
| --- | --- | --- |
| `LEAK_SUSPECT` | capture a class histogram (diagnostics, issue #16 P4) | Section 2 (memory accounting) and Section 5 (Diagnostic Triage Table) |
| `OFFHEAP_GROWTH` | compare process.committedMb with heap and non-heap; check buffers.* and threads.byGroup | Section 2 (memory accounting) and Section 5 (Diagnostic Triage Table) |
| `HEAP_NEAR_MAX` | capture a class histogram and a thread dump (diagnostics, issue #16 P4) | Section 2 (memory accounting) and Section 5 (Diagnostic Triage Table) |
| `HANDLES_GROWING` | compare process.openHandles with threads.byGroup and buffers.*; capture a thread dump | Section 5 (Diagnostic Triage Table, thread dump) and Section 3 (Live Deep-Dive Commands) |
| `THREADS_GROWING` | capture a thread dump; compare threads.byGroup with process.openHandles | Section 5 (Diagnostic Triage Table, thread dump) and Section 3 (Live Deep-Dive Commands) |
| `CPU_SUSTAINED` | capture diagnostics: thread dump with CPU per thread (issue #16 P4) | Section 3 (Live Deep-Dive Commands) |
| `GC_THRASH` | check gc.pauseMs and gc.rate, then the allocation sources in a class histogram (issue #16 P4) | Section 5 (Diagnostic Triage Table) |
| `PARSE_SLOW` | check feed.parseMaxMs and stream.execMaxMs; capture a thread dump on the parse thread (issue #16 P4) | Section 4 (Stream & Feed Profiler Internals) and `### C` (Frame stalls) |
| `STALL_BURST` | check stream and feed stalls, then the sources of stalls (issue #16 P4) | Section 4 (Stream & Feed Profiler Internals) and `### C` (Frame stalls) |
| `UI_FROZEN` | capture a thread dump, then check the UI thread in it (issue #16 P4) | Section 1, `### C` (Frame stalls) |
| `TELEMETRY_DEGRADED` | check telemetry writer health: queue depth, writer errors, disk latency | Section 1, `### A` (Live CSV Log) |

## 8. Poll loop

A cheap read-compare-react loop an LLM can run using `tools/telemetry_poll.py`.

1. Run the poller with a persistent cursor file: `python3 tools/telemetry_poll.py <telemetry-root> --cursor <cursor-file>` (keep the cursor file across polls; it tracks the last consumed position).
2. Exit code 2: an active critical alert is present — read the printed critical alert and follow its `suggestion`.
3. Exit code 1: the app is hung or gone (the snapshot is stale or missing) — do not keep polling; report the stall.
4. Exit code 0: read the digest, then sleep ~5 s (matching the 5 s sample interval) before the next poll.

Escalation: take a diagnostic capture only when an alert code in section 6 asks for one — the manual route is Help -> Performance -> Capture diagnostics (`TelemetrySink.kt:36`). Otherwise do not capture.

## 9. Diag bundle

A bundle is a directory written under `diag/` inside the `telemetry-<pid>/` tree when a diagnostic capture fires. The directory name is `<tsEpochMs as 13 digits>-<trigger>` (e.g. `1764556800000-LEAK_SUSPECT`); a same-millisecond capture gets `-2`, `-3`, ... appended. The bundle is announced by a `diag_captured` event carrying `file` (the bundle directory name) and `trigger`.

Files inside the bundle:

| File | Contents |
| --- | --- |
| `classes.txt` | Class histogram, top 60 classes (`DIAG_CLASS_TOP`), one per line. On a runtime where the DiagnosticCommand MBean is unavailable (e.g. native image) this contains only the unavailable marker line (`HISTOGRAM_UNAVAILABLE`). |
| `threads.json` | Thread dump with CPU per thread. Empty array if unavailable. |
| `metrics.json` | Full metric snapshot at capture time. |
| `alerts.json` | The active alerts at capture time. |
| `manifest.json` | Small JSON manifest; see below. |

`manifest.json` keys: `schemaVersion`, `pid`, `runId`, `trigger`, `tsEpochMs`, `classHistogram` (`ok` or `unavailable`), `threads` (`ok` or `unavailable`).

Trigger codes that capture automatically (on a RAISED event only): `LEAK_SUSPECT`, `OFFHEAP_GROWTH`, `HEAP_NEAR_MAX`, `CPU_SUSTAINED`. The manual trigger is `manual` (Help -> Performance -> Capture diagnostics). No heap dump is ever taken.

Limits: per-code cooldown `DIAG_COOLDOWN_MS` = 30 minutes; `DIAG_PER_SESSION` = 12 bundles per session; `DIAG_DIR_MAX_BYTES` = 64 MiB for the whole `diag/` directory (oldest bundle deleted first); `DIAG_CLASS_TOP` = 60 classes in `classes.txt`.
