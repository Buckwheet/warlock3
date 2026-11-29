SIZE_GUARD_MAX: 700
# Step 14c: performance telemetry an LLM poller can read, including the group UberBar mirror   [spec v1, owner request 2026-11-29; builds on 14b]
> **Rebased onto #16 (2026-11-29):** the general telemetry platform (`16-llm-telemetry-platform.md`) now owns the JSON snapshot, the incremental streams, the registry and the alerts. Build #16 first; this ticket then shrinks to registering the group UberBar mirror's metrics (decision 3 below) through #16's registry plus its tests and doc rows. Decisions 2 and 4 (the standalone JSON file and the CSV columns) are superseded by #16 P1.

## Problem
`docs/PERFORMANCE_MONITORING.md` tells investigating agents how to read live telemetry. Today that surface has two gaps for an automated poller, and a third once 14b lands:
1. **Only the CSV is machine-readable.** `perf-<pid>.csv` (every 5 s while profiling, schema in `PerformanceMonitor.csvHeader`) carries `windows,tabs,connected`, heap, threads, GC and `fps,frameMaxMs`. The richer data (last stream-queue reports and stalls, last feed/parse reports and stalls, peaks) exists only in `PerformanceMonitor.formatReport()`, which a human reaches through Help -> Performance... -> Copy report, or an agent scrapes from the `Perf` log line. A poller cannot read it.
2. **No structured snapshot.** There is no single file an agent can read and parse to see the whole current state.
3. **14b adds a new front end with no instrumentation.** When a group leader mirrors every sibling's `UberBar` panel into its window (14b), nothing reports how many mirrored windows exist, how often the siblings' panels update, how much recomposition the mirrored content costs, whether clicks are being routed, or whether a closed sibling is still tracked (a leak).
## Design decisions (owner request; implement exactly these)
1. **File-based, no network listener.** The poller's interface stays files in the same per-user directory as the CSV (`AppDirs`, see `Main.kt` around `perfLogFile`). Do NOT add an HTTP server, socket, JMX remote port or any listener. (An endpoint server may be proposed later; not here.)
2. **New JSON snapshot** `perf-<pid>.json` next to `perf-<pid>.csv`, written whenever a CSV sample is written (same cadence, same on/off switch, same run handling) and by "Sample now". It is the machine-readable twin of `formatReport()`: `schemaVersion` (start at 1), `runId`, `timestamp`, the latest sample (all CSV fields, same names), the peaks, the last stream reports and stalls, the last feed reports and stalls (the same ring buffers `formatReport` prints, with the same bounds), and a `groupMirror` object (decision 3). **Atomic replace:** write a temp file in the same directory and move it over the target, so a reader never sees a half-written file. Plain, flat, documented key names; durations in milliseconds with the unit in the name (`maxFlushMs`); no nested depth beyond what the reports need.
3. **`groupMirror` metrics** (all counters are cheap atomics, no allocation on a hot path, no new threads, bounded memory):
   - `leaderPresent` (bool), `liveSiblings` (what the group's 14a projection lists now), `mirrorWindows` (mirrored windows currently open), `trackedSiblings` (siblings the mirror code holds observers or references for; it must equal `liveSiblings`, and a larger value is the leak signal),
   - `panelUpdates` (emissions of the mirrored siblings' `UberBar` flows in the last interval, total and per sibling character name),
   - `mirrorRecompositions` (recompositions of the mirrored windows' content in the last interval; the cost signal),
   - `routedClicks` and `routedClickFailures` (cumulative for the run), with the character each last went to.
4. **CSV compatibility:** keep the existing 14 columns in the same order and APPEND only: `mirrorWindows,trackedSiblings,mirrorUpdates,mirrorRecompositions` at the end. Update the header test and any test that pins the schema.
5. **Report:** `formatReport()` gains a "Group mirror" section with the same numbers.
6. **Docs:** update `docs/PERFORMANCE_MONITORING.md` (this is the one doc this ticket may edit): the JSON path and schema, the four new CSV columns, and a short LLM-poller recipe (read the JSON, how often, what to compare) plus new triage rows for the mirror (for example `mirrorRecompositions` high while `mirrorUpdates` is low means over-composition; `trackedSiblings > liveSiblings` means a retained closed sibling; `routedClickFailures > 0` means routing errors). The doc must match the code exactly.
7. **No behavior change when profiling is off:** sampling stays opt-in as today; the counters may increment either way, but no file is written and nothing else runs.
## Out of scope
Network endpoints, changing existing CSV column names/order, new sampling intervals, charts or a UI for the new data, other panels, `core/`, `telnet/`, `scripting/`.
## Required tests (each asserts presence AND absence)
- the JSON file exists after a sample, parses, has `schemaVersion` 1, and its latest-sample fields equal the CSV row written for the same sample; with profiling off no JSON file is written.
- atomic replace: while one thread rewrites the file repeatedly, a reader thread never sees a file that fails to parse.
- ring-buffer parity: the JSON's stream/feed reports and stalls equal what `formatReport()` prints, including the existing bounds.
- `groupMirror` counters: updating a mirrored sibling's panel raises `panelUpdates` for that sibling and not another; a recomposition raises `mirrorRecompositions`; routing a click raises `routedClicks` and a click that fails raises `routedClickFailures`; with no leader every mirror metric is zero/false.
- leak signal: after a sibling closes, `trackedSiblings` equals `liveSiblings`; a deliberately retained reference (test double) makes them differ.
- CSV: the first 14 header names and order are unchanged and the four new names follow them; each row has the same number of fields as the header.
## Mutation requirement (the reviewer will check this)
Deleting any ONE of these must make a named test fail: the atomic temp-file move; the schemaVersion field; the `groupMirror` section; the per-sibling attribution of `panelUpdates`; the `trackedSiblings` accounting; the CSV append of the four columns; the "no file when profiling is off" rule. The final report names the killing test for each.
## Acceptance criteria
- All existing tests pass (notably `PerformanceMonitorTest.kt`, `StreamProfilingTest.kt`, `WraythFeedProfilingTest.kt`, the 14a/14b tests); existing CSV consumers still parse the first 14 columns.
- Production diff <= 300 lines; total diff <= 700 lines (the doc edit counts); `git diff --check` clean; `ktlintCheck` clean (run `./gradlew ktlintFormat` first, then `git status`: revert any file the formatter touched that is not yours).
- `./gradlew :core:jvmTest :wrayth:jvmTest :telnet:jvmTest :compose:jvmTest :desktopApp:test :desktopApp:compileKotlin ktlintCheck -PiosSkip=true --console=plain` passes.
## Explicit boundaries
- Do not touch `core/`, `telnet/`, `scripting/`, `SingleInstance.kt`, build files, or any doc except `docs/PERFORMANCE_MONITORING.md`. Do not change how streams or feeds are profiled; only expose what is already recorded.
- Stay in your worktree on your own branch; never run `ssh`, `scp`, `systemctl`, `git push`, or live-character commands. Run gradle in the foreground and never start background jobs. Commit your finished work on the branch.
- Acceptance checks are checks, not targets; report conflicts honestly instead of working around them.
