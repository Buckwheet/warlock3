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
