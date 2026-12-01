# Warlock 3 Performance & Memory Monitoring Guide (For Investigating Agents)

This document explains how to read **live telemetry**, inspect **JVM heap vs native/OS memory**, and diagnose high memory usage on Windows for `feat/v3.2.0-beta.3-memopt` (`D:\GSIV Development\warlock-3.2-memopt`).

> **Context:** During initial 2-tabbed character testing (e.g., Karkith + Amn via `.\gradlew.bat :desktopApp:run --args="--profile"`), Task Manager / OS memory can look surprisingly high. Read Section 2 carefully before jumping to conclusions: Task Manager mixes the Gradle daemon, HotSpot dev overhead, JVM heap/non-heap, and native Skia/Direct3D allocations.

---

## 1. Reading Live Telemetry From an Already-Running Session (No Restart Required)

### A. Live CSV Log (`perf-<PID>.csv`)
When `--profile` is passed on startup (`Main.kt:330-332`) **or** the user clicks **Help -> Performance... -> Start profiling**, `Main.kt:422-446` samples metrics every **5 seconds** and appends a CSV row on `Dispatchers.IO`.

- **Windows location:** `%LOCALAPPDATA%\WarlockFE\warlock\perf-<PID>.csv`
  (From `AppDirs { appName = "warlock"; appAuthor = "WarlockFE" }` in `Main.kt:824-828`.)
- **Exact CSV schema** (`PerformanceMonitor.kt:250-252`):
  ```csv
  timestamp,windows,tabs,connected,heapUsedMb,heapCommittedMb,heapMaxMb,nonHeapUsedMb,threads,gcCount,gcDeltaCount,gcDeltaTimeMs,fps,frameMaxMs
  ```

PowerShell snippet to identify the **actual Warlock process** (separating it from any Gradle Daemon!) and tail its live telemetry + OS memory:

```powershell
# 1. Distinguish Warlock (MainKt) from GradleDaemon / KotlinCompileDaemon:
Get-CimInstance Win32_Process -Filter "Name = 'java.exe' OR Name = 'javaw.exe' OR Name = 'warlock.exe'" |
  Select-Object ProcessId, ParentProcessId,
    @{N='WS_MB';E={[math]::Round($_.WorkingSetSize/1MB,1)}},
    @{N='Private_MB';E={[math]::Round($_.PageFileUsage/1MB,1)}},
    ThreadCount, HandleCount, CommandLine |
  Format-List

# 2. Check Windows Process PrivateMemorySize64 vs WorkingSet64 for Warlock's PID:
$warlockPid = (Get-CimInstance Win32_Process -Filter "CommandLine LIKE '%warlockfe.warlock3.app.MainKt%'").ProcessId
Get-Process -Id $warlockPid | Select-Object Id, ProcessName,
  @{N='WorkingSet_MB';E={[math]::Round($_.WorkingSet64/1MB,1)}},
  @{N='PrivateMem_MB';E={[math]::Round($_.PrivateMemorySize64/1MB,1)}},
  @{N='PagedMem_MB';E={[math]::Round($_.PagedMemorySize64/1MB,1)}},
  Threads, Handles

# 3. Inspect the live CSV for that PID:
$csv = Join-Path $env:LOCALAPPDATA "WarlockFE\warlock\perf-$warlockPid.csv"
Get-Content $csv -Tail 20
```

> Note: If the user forgot `--profile` at launch and clicked **Start profiling** in **Help -> Performance...**, the filename still uses the running Warlock process's PID (`perf-$warlockPid.csv`).

### B. In-App Dialog & Clipboard Report (**Help -> Performance...**)
Implemented in `desktopApp/src/main/kotlin/warlockfe/warlock3/app/PerformanceDialog.kt` and `PerformanceMonitor.kt`:

- **Buttons:**
  - **Start profiling / Stop profiling:** toggles `PerformanceMonitor.setEnabled(...)`, incrementing `runId` and resetting GC interval baselines.
  - **Sample now:** forces an immediate `PerformanceSample` without consuming the 5s CSV interval's `gcBaseline`.
  - **Reset:** clears ring buffers and re-baselines GC totals (keeps current `runId`).
  - **Copy report:** copies `PerformanceMonitor.formatReport()` to clipboard.
- **Ring-buffer bounds inside `PerformanceMonitor.kt:17-22`:**
  - `MAX_FRAMES = 120`, `MAX_SAMPLES = 60`, `MAX_STREAM_REPORTS = 20`, `MAX_STALLS = 20`, `MAX_FEED_REPORTS = 20`, `MAX_FEED_STALLS = 20`, `MAX_FRAME_STALLS = 50`.
- **Report sections (`formatReport()`, lines 319-359):**
  1. `Frames`: rolling 120-frame `fps` and `maxFrame` (ms). `fps` and `frameMaxMs` are inter-frame intervals over the last 120 frames. They read stale when the window stops presenting, because the frame clock pauses.
  2. `Latest` & `Peak`: `heapUsed/heapCommitted/heapMax` (MB), `nonHeap` (MB), cumulative + delta `gc`, `threads`, `windows`, `tabs`, `connected`, `fps`, `maxFrame`.
  3. `Stream reports`: last 5 `StreamProfileSnapshot` entries (`tag`, `ops`, `windowMs`, `maxWait`, `exec max`, `depth`, `flushCount`, `avgFlushMs`, `maxFlushMs`, `topOps`).
  4. `Stalls`: last 5 `StreamStallEvent` entries (ops/flushes exceeding `15ms`).
  5. `Feed / Parse reports / stalls`: last 5 `FeedProfileSnapshot` entries (`lines`, `chars`, `events`, `parse avg/max`, `dispatch avg/max`) and `FeedStallEvent` entries (`stage = parse | dispatch` exceeding `15ms`).

### C. Frame stalls (frame_stall events)

Implemented in `desktopApp/src/main/kotlin/warlockfe/warlock3/app/FrameStallDetector.kt` and wired in `FrameTimingEffect` (`WarlockApp.kt:44`).

- The `FrameTimingEffect` loop requests a frame on every display refresh, even with nothing to draw. While profiling is on, idle CPU is higher than with profiling off. Profiling changes what it measures.
- Each frame gap of at least 250 ms emits one `frame_stall` event in `events.jsonl` with `gapMs`, `focusedBefore`, `focusedAfter`, `stack` (up to 25 frames of the UI thread, from a 50 ms watchdog) and `stackAtMs` (ms into the gap at which the stack was taken; null if the gap ended first), except a gap longer than 30 s (`AlertThresholds.FRAME_IDLE_GAP_MS`) or a gap whose innermost main-thread frame is the native event loop. Those count in the registry as `frame_gap_idle` instead and emit no event.
- The watchdog captures the stacks once a gap reaches 150 ms (`AlertThresholds.FRAME_STALL_EARLY_CAPTURE_MS`), so a stall that reports at 250 ms already has a stack. `stackAtMs` is then at least 150 ms for any event that has a stack.
- Reading an event: `focusedBefore=false` or `focusedAfter=false` suggests a presentation pause (minimized, occluded or unfocused window). Both `true` with a `stack` ending in native or Skia frames suggests a real render or present stall, and the stack names where.
- `mainStack` is the process `main` thread's stack, captured in the same sample as `stack` (same 25-frame cap). `stackThreadName` and `mainStackThreadName` name the two threads; `mainStack` is empty and `mainStackThreadName` is null when the main thread could not be found.
- Read the pair together: identical stacks mean the frame thread and `main` are the same thread. Different stacks mean the cause may be on `main` (for example the native event loop), not on the frame thread.
- `null` focus means the platform could not say. The focus flag is a proxy for "presented"; true minimized or occluded state is not available.
- The watchdog's cost is a few wakeups per second while profiling is on. It is declared here and measured in a live run.
- Note: there is no enumerated list of `events.jsonl` kinds in the repo; `frame_stall` is recorded here rather than in a central kinds list.

### D. Group mirror metrics (telemetry snapshot)

Implemented in `GroupMirrorGauges.kt` (`desktopApp/src/main/kotlin/warlockfe/warlock3/app/`) and recorded through `TelemetryRecorder.kt`. The keys live under the `metrics` object of `telemetry-<pid>/snapshot.json`, published only while profiling is on.

- `groupMirror.leaderPresent` (bool): whether a leader sibling is present.
- `groupMirror.liveSiblings` (int): live siblings in the group.
- `groupMirror.mirrorWindows` (int): mirror windows rendered.
- `groupMirror.trackedSiblings` (int): siblings tracked by the mirror; `null` until the first publish.
- `groupMirror.mirrorRecompositions` (int): mirror recompositions since the last sample.
- `groupMirror.panelUpdates` (`{"total": n, "bySibling": {name: n}}`): panel updates since the last sample.
- `groupMirror` (capability): true once the mirror has published; `null` values with `groupMirror` false mean the mirror is not measured yet.
- `a11y.active` (int): 1 when an accessibility client has switched the Tao accessibility walk on, 0 when not, -1 when it cannot be read.

A short poller recipe: read `metrics` from `telemetry-<pid>/snapshot.json` each sample; compare `trackedSiblings` with `liveSiblings` over two consecutive samples, since the async release can lag one sample after a close.

Note: Help -> Performance shows a `Group mirror:` section with the same numbers.

---

## 2. Understanding Memory Accounting (Why Task Manager Looks Higher Than `heapUsedMb`)

`PerformanceMonitor` queries `ManagementFactory.getMemoryMXBean()` (`heapMemoryUsage` and `nonHeapMemoryUsage` only). It **cannot** see off-heap native memory. When checking Windows memory during `.\gradlew.bat :desktopApp:run`, account for **five separate buckets**:

| Bucket | Where you see it | What lives there | Typical notes / config |
| --- | --- | --- | --- |
| **1. Gradle Daemon (`java.exe`)** | Task Manager ("Java(TM) Platform SE binary") | Gradle build/dependency cache | Separate OS process from Warlock; often **500 MB–1.5 GB**! Always match `CommandLine LIKE '%warlockfe.warlock3.app.MainKt%'`. Wait/use `--no-daemon` when measuring overall system impact. |
| **2. Warlock JVM Heap** | `perf-<pid>.csv` (`heapUsedMb` / `heapCommittedMb`) | Kotlin objects, `ComposeTextStream` lines/offsets, Compose slot tables, parsed skin/highlight maps, Coil decoded bitmaps | Bounded in `desktopApp/build.gradle.kts:100-108` by `-Xms48m -Xmx256m -XX:+UseG1GC -XX:MinHeapFreeRatio=15 -XX:MaxHeapFreeRatio=30 -XX:+UseStringDeduplication`. |
| **3. Warlock JVM Non-Heap** | `perf-<pid>.csv` (`nonHeapUsedMb`) | Metaspace (loaded classes), JIT CodeCache, Compressed Class Space | **Dev JVM (`:desktopApp:run`, Java 25) only.** HotSpot JIT + Compose/Jewel/Ktor class metadata can easily use **120–250+ MB** non-heap on desktop! Production releases use GraalVM native image (`desktopApp/build.gradle.kts:126-136`) instead of HotSpot. |
| **4. External Native / Off-Heap RSS** | Task Manager (`WorkingSet` / `PrivateMemorySize64`) minus `(heapCommitted + nonHeap)` | **Skiko / Skia** (GPU textures, glyph/font caches, swapchain/backbuffers), **Nucleus/Tao** + **Direct3D/OpenGL** driver allocations, **Ktor/NIO DirectByteBuffers**, **Room/SQLite** page cache, JVM **thread stacks** (`threads * ~1 MB`) | Invisible to `MemoryMXBean`! If `PrivateMem_MB >> heapCommittedMb + nonHeapUsedMb`, the growth is **off-heap native** (often Skia caches, DirectByteBuffers, SQLite native, or Windows D3D driver memory). |
| **5. Uncollected vs Live Heap** | `heapCommittedMb` vs `heapUsedMb` after `GC.run` | Dead objects waiting for G1GC, or G1 region retention | Triggering `jcmd <PID> GC.run` tells you immediately if heap shrinks back down or stays pinned by live references. |

---

## 3. Live Deep-Dive Commands (Windows, Without Restarting)

Warlock `:desktopApp:run` runs on **JDK 25** (`desktopApp/build.gradle.kts:77`). If `jcmd` is not on `PATH`, locate the JDK 25 `jcmd.exe` that Gradle is using:

```powershell
$jcmd = (Get-Command jcmd.exe -ErrorAction SilentlyContinue).Source
if (-not $jcmd) {
  $jcmd = Get-ChildItem "$env:USERPROFILE\.gradle\jdks" -Recurse -Filter "jcmd.exe" |
    Where-Object FullName -match '25' | Select-Object -First 1 -ExpandProperty FullName
}
$jcmd
```

With `$warlockPid` found from Section 1:

```powershell
# 1. Heap generation & metaspace summary
& $jcmd $warlockPid GC.heap_info

# 2. Force a full GC and re-check whether memory was live or reclaimable garbage
& $jcmd $warlockPid GC.run
Start-Sleep -Seconds 2
& $jcmd $warlockPid GC.heap_info

# 3. Top 40 live heap classes (spot retained buffers, strings, Bitmaps, Compose nodes)
& $jcmd $warlockPid GC.class_histogram | Select-Object -First 45

# 4. Thread dump (verify no leaked selector, logger, coroutine, or Skiko threads)
& $jcmd $warlockPid Thread.print | Select-String -Pattern '^"|^   java.lang.Thread.State'

# 5. Watch GC activity & metaspace live every 2s (5 samples)
$jstat = Join-Path (Split-Path $jcmd) "jstat.exe"
& $jstat -gcutil $warlockPid 2000 5
```

### Optional Next-Launch Instrumentation (When Restart Is OK)
1. **GC + Safepoint Log (built in via `-PgcLog`):**
   ```powershell
   .\gradlew.bat :desktopApp:run -PgcLog --args="--profile"
   ```
   Writes `D:\GSIV Development\warlock-3.2-memopt\desktopApp\build\gc-<pid>.log` (`build.gradle.kts:114-121`).
2. **JVM Native Memory Tracking (NMT) (temporary local edit only — do not commit):**
   Temporarily add `"-XX:NativeMemoryTracking=summary"` to `jvmArgs` in `desktopApp/build.gradle.kts`, launch, then run:
   ```powershell
   & $jcmd $warlockPid VM.native_memory baseline
   # ... play for 5-10 minutes ...
   & $jcmd $warlockPid VM.native_memory summary.diff
   ```
   NMT splits **JVM-owned native memory** (`Java Heap`, `Class`, `Thread`, `Code`, `GC`, `Internal/DirectBuffers`, `Arena/Symbol`) from **external C/DLL memory** (Skia/Skiko, Direct3D/OpenGL, SQLite). Any large gap between `Task Manager Private Bytes` and NMT `Total committed` points straight at Skia/D3D/driver/SQLite native allocations.
3. **Comparing Dev JVM vs Packaged GraalVM Image:**
   Notice in `desktopApp/build.gradle.kts:126-136` that releases ship a **GraalVM native image** (`maxHeapSize = "256m"`), which eliminates HotSpot JIT CodeCache and most Metaspace overhead seen during `:desktopApp:run`. Always compare against both another `java` baseline (`warlock-166`) and packaged builds when judging baseline RSS.

---

## 4. Stream & Feed Profiler Internals (Constants & Log Tags)

- **UI Stream Queue (`StreamProfiling.kt`):**
  - Tag: `"StreamWorkQueue"`
  - `reportInterval = 5.seconds`, `stallThreshold = 15.milliseconds`
  - Key fields: `avgWaitMs`, `maxWaitMs`, `avgExecMs`, `maxExecMs`, `peakDepth`, `flushCount`, `avgFlushMs`, `maxFlushMs`, `topOps`.
- **Wrayth Parser & Event Dispatch (`FeedProfiling.kt`):**
  - `reportInterval = 5.seconds`, `stallThreshold = 15.milliseconds`
  - Key fields: `lines`, `chars`, `events`, `avgParseUs`, `maxParseMs`, `avgDispatchUs`, `maxDispatchMs`, `stage` (`parse` or `dispatch`).
- **Process Logger Tag (`Main.kt:333`):** `"Perf"` logs each 5s `formatSummary(sample)` line to stdout/stderr.

---

## 5. Diagnostic Triage Table

| Symptom Observed | Likely Cause | First Places to Check |
| --- | --- | --- |
| Task Manager shows huge Java process, but `perf-<pid>.csv` says `heapMaxMb = 256` & `threads ~ 35` | Measuring the **Gradle Daemon** instead of Warlock's JVM (`MainKt`) | Match `CommandLine LIKE '%MainKt%'` in Section 1; measure with `gradle --stop` after launch or packaged binary. |
| `heapUsedMb` climbs near `256` and `GC.run` drops it slightly or not at all; `gcDeltaTimeMs` spikes | Live Kotlin/Compose object retention on heap | Check `GC.class_histogram` top classes; inspect `ComposeTextStream` (`maxLines`, `displayBacking`, `buffer`), `HighlightIndex`, `WindowRegistryImpl`, `SkinLoader`, `ImageLoaderConfig`. |
| `heapUsedMb` is modest (`< 120 MB`), `nonHeapUsedMb` is `150–250 MB` | Normal HotSpot Java 25 dev overhead (Metaspace + JIT CodeCache + Compose/Jewel classes) | Compare `VM.native_memory summary` `Class` + `Code` buckets; test packaged GraalVM build (`packageGraalvm*`). |
| `PrivateMemorySize64` / `WorkingSet64` is `600 MB+` while `(heapCommitted + nonHeap)` is `< 350 MB` | Native off-heap memory (Skia glyph/surface/image caches, Direct3D/OpenGL textures, `DirectByteBuffer`, SQLite WAL/cache) | Run `VM.native_memory summary.diff`; inspect Skia resource cache / window redraws, Coil `ImageLoaderConfig`, and `java.nio.Bits` / `DirectByteBuffer` in `GC.class_histogram`. |
| `threads` increases as tabs/reconnections happen | Coroutine dispatcher / socket / logger / Skiko thread leak | Run `jcmd <PID> Thread.print`; inspect `AppContainer`, `SgeClientImpl`, `NetworkSocket`, `LoggingRepository`, `TabbedWindowState`. |
| `frameMaxMs > 16.7` or `StreamStallEvent` / `FeedStallEvent` > `15ms` | UI frame / GC safepoint / queue flush / parse stall | First check `frame_stall` events in `events.jsonl` for a frame gap; compare stall timestamps in `Help -> Performance...` against `gc-<pid>.log` (`-PgcLog`) and check `flushCount`/`maxFlushMs`/`topOps`. |
| `groupMirror.mirrorRecompositions` high while `groupMirror.panelUpdates.total` is low | over-composition of the mirror | Inspect mirror window recomposition in `GroupMirrorProfiling` / the mirrored sibling panels. |
| `groupMirror.trackedSiblings` above `groupMirror.liveSiblings` on two consecutive samples | A closed sibling is still retained (leak) | Check the async release path and `GroupMirrorStat` accounting in `GroupMirrorGauges` / `Main.kt`. |
| `groupMirror` false with `null` values | The mirror is not measured (profiling off, or no sample yet) | Start profiling in `Help -> Performance...` and wait for the first publish. |
