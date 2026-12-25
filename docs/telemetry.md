# Telemetry and bug reporting

Warlock 3 has optional, anonymous crash reporting, product telemetry, and bug
reporting. Every category is opt-in and off by default.

| Path | Where | Default | Destination |
| --- | --- | --- | --- |
| **Crash reports** | **Settings → Crash reports** | Off until you answer **Send crash reports?** | Sentry |
| **Product telemetry and bug reports** | Planned **Help → Telemetry & Bug Reporting…**, pending #182 | Every category off | PostHog (US) |
| **Local performance telemetry** | **Help → Performance...** or `--profile` | Off unless you start profiling | Local disk only |

**Branch status:** crash reporting and local performance telemetry are wired
into this build. `PostHogTelemetryClient`, `TelemetryPreferencesStore` and
`TelemetryBatchRingBuffer` are implemented and unit-tested, but nothing in the
production app constructs or opens them yet: there is no **Help → Telemetry &
Bug Reporting…** menu, telemetry dialog or bug-report form on this branch, and
no product telemetry is sent. Details marked **pending #182** describe that code
and the planned controls; re-verify them when #182 lands. The current client
also does not set `$geoip_disable`.

## Opt-in privacy model

- **Everything defaults to off.** The four categories (`performanceMetrics`,
  `interactionTiming`, `systemProfile`, `attachDiagnostics`) live in
  `telemetry-preferences.json` (pending #182). A missing, unreadable or
  malformed file — corrupt JSON, unknown fields, non-boolean flags or duplicate
  keys — reads as all off. Crash-report consent is stored separately in
  `crash-reporting.txt`; nothing is sent until you answer **Send crash reports?**
  Development and debug builds never send crash reports.
- **Anonymous PostHog mode (pending #182).** Every event carries
  `"$process_person_profile": false`. `distinct_id` is a random UUID generated
  when the client is created (once per process launch), not persisted, and
  removed from local batch copies. Uploads go over HTTPS only to
  `https://us.i.posthog.com/batch/` (non-HTTPS endpoints are refused) and are
  gzip-compressed.
- **IP addresses.** Event payloads contain no IP address field and the client
  does not send `$geoip_disable`. The PostHog server still sees the connection's
  source IP at the network layer, and may log it in request logs, even if its
  event ingestion discards or ignores the address afterward. Use a VPN or proxy
  if you need to hide your source address.
- **Format filter, not semantic redaction.** Every string value in
  `interaction_timing` properties and bug-report `metrics` passes through
  `safeName`: 1–64 characters of letters, digits, spaces and `._#@()[]-`, with
  no `=`, `:`, `/` or `\`, and no whitespace-preceded `-` flag. Anything else
  (empty strings, filesystem paths, command lines, `key=value`, ISO timestamps)
  becomes `"[filtered]"`. It is a format filter only: because `.` and digits
  are allowed, values such as `alice.local`, `example.com`, `192.0.2.1` or a
  bare username like `alice` pass unchanged. JSON keys, numbers, booleans and
  `null` are kept. Bug-report summaries are the one unscrubbed free-text field.
- **System & Hardware Profile copies JVM system properties.** With this toggle
  on, the client reads `os.name` (falling back to `unknown`) and
  `org.jetbrains.skiko.renderer` (falling back to `compose`) and inserts their
  values into `interaction_timing` (then runs them through the format filter).
  Normally these are an OS name and renderer identifier, but they are
  user-overridable JVM properties (`-Dos.name=...`), so they can carry any
  string the filter accepts.
- **Crash-report exception text is forwarded as provided.** See
  [Crash reports](#crash-reports): the disabled SDK categories stop automatic
  fields, but exception messages and stack traces are not rewritten.

## What each option sends

### Toggles in Help → Telemetry & Bug Reporting… (pending #182)

These flags persist in `TelemetryPreferences` today; the dialog that edits them
is pending #182.

| Toggle (field) | What it sends when on |
| --- | --- |
| **Performance & Lag Metrics** (`performanceMetrics`) | Stores opt-in only; the client sends no event solely because this is on. Local performance samples stay on disk unless you attach them to a bug report. |
| **UI Interaction Timing** (`interactionTiming`) | Lets `recordInteraction` queue `interaction_timing` events: scrubbed `name`, `duration_ms`, `item_count`, `app_release`, `$process_person_profile: false`, and — only if **System & Hardware Profile** is also on — `os_name` and `renderer`. Instrumented interactions are `story_page_scroll`, `prefix_sum_rebuild`, and `group_hud_recompose`. When off, new interaction events are not queued; events already queued are not rewritten or removed by this branch's client. |
| **System & Hardware Profile** (`systemProfile`) | Sends no event of its own. When on at the time an interaction is recorded, adds `os_name` (JVM `os.name`, or `unknown`) and `renderer` (JVM `org.jetbrains.skiko.renderer`, or `compose`) to `interaction_timing`; both are filtered like any other string value. |
| **Auto-Attach Diagnostic Bundles** (`attachDiagnostics`) | Stores opt-in only; nothing on this branch uploads diagnostic bundles automatically. Captures stay under `telemetry-<pid>/diag/`; no heap dump is taken. |

### Crash reports

**Settings → Crash reports → Send anonymous crash reports** controls reporting
to Sentry. Release builds only. When on, Warlock sends a crash report for an
uncaught crash containing the exception type, message, stack trace, cause
chain, release identifier (`desktop@<version>`, `android@<version>`, or
`ios@<version>`), event ID, and basic platform/runtime context.

On desktop and Android, the SDK's automatic collection of user info, server
name/hostname, file paths, database query data, cookies, URL query values, HTTP
headers and bodies, and GraphQL data is disabled, and `event.user` is cleared
before sending (including Android's per-install ID). On iOS, `sendDefaultPii` is
false and `event.user` is cleared. The Sentry server sees the connection's
source IP; the Sentry project strips the sending IP and scrubs PII server-side.

**Exception messages, stack traces and cause chains are sent as produced by the
running code and are not rewritten by the client.** They can therefore contain a
file path, hostname, or other text from the throwing code; the disabled
collections only stop the SDK from adding those fields on its own.

A copy of each report is saved under `<data dir>/crash-reports/` as
`<epochMs>-<eventId>.json` before the SDK sends it, up to 25 (oldest deleted
first). A copy does not prove delivery, and deleting local copies does not
delete reports Sentry already received.

### Bug reports (pending #182)

There is no bug-report form on this branch. `PostHogTelemetryClient.submitBugReport`
builds a `bug_report` event when invoked; it is not gated by the four toggles.

- **Summary** — sent as entered after trimming to 1,000 characters, not
  scrubbed. Do not include personal information, passwords, character or account
  names, or game text.
- **Attach scrubbed performance metrics** — attaches a `metrics` object (a
  `PerformanceSample.toTelemetryBody()` snapshot: `sampledAt`, windows, tabs,
  connected tabs, heap, threads, GC totals and deltas, FPS, frame time). Every
  string goes through `safeName`, so paths and other unsafe values become
  `"[filtered]"`.

### What is never sent

Automatic product-telemetry payloads (pending #182) intentionally carry only
the fields listed above: the event name, `app_release`, the scrubbed
`interaction_timing` fields, the optional `os_name`/`renderer` system-property
values, and — for bug reports — the trimmed summary and attached performance
snapshot. They never include:

- IP address or hostname fields, or computer names collected by the client
  (the network peer still sees the source address; see above). The format
  filter does not detect hostname- or IP-shaped strings that fit its allowed
  characters, and **System & Hardware Profile** forwards the JVM `os.name` and
  `org.jetbrains.skiko.renderer` property values;
- character names, account names, passwords, or Simutronics credentials
  collected by the client (the format filter does not detect a personal name
  that fits its allowed characters, and the bug-report summary is unscrubbed);
- game text, typed commands, macro/script contents, or window contents;
- filesystem paths, command lines, or environment values collected by the
  client (paths, `key=value` and flags are rejected by the format filter, but
  keys and non-strings are kept);
- a persistent cross-launch identifier (`distinct_id` is a fresh per-launch
  UUID, omitted from local copies);
- heap dumps or diagnostic bundles.

Crash reports are not covered by the "never contains paths/hostnames" promise
for exception text; see the disclosure above. Local performance telemetry and
diagnostic bundles under `telemetry-<pid>/` are never uploaded automatically.
The only user-typed free text that can be sent is a bug-report summary.

## Example scrubbed payloads

PostHog receives `{ "api_key": "<project key>", "batch": [...] }`. Local copies
omit each event's `distinct_id`. These show what `PostHogTelemetryClient`
builds on this branch (pending #182 for the UI and transport wiring).

### `ui_interaction` (wire event `interaction_timing`)

With **UI Interaction Timing** and **System & Hardware Profile** on:

```json
{
  "api_key": "<PostHog project key>",
  "batch": [
    {
      "event": "interaction_timing",
      "distinct_id": "0d5a8c1e-3b1e-4a5e-9f0c-6a4a8f3d2b71",
      "properties": {
        "$process_person_profile": false,
        "app_release": "3.2.0-beta.3",
        "name": "story_page_scroll",
        "duration_ms": 12.5,
        "item_count": 3,
        "os_name": "Mac OS X",
        "renderer": "compose"
      }
    }
  ]
}
```

Without **System & Hardware Profile**, `os_name` and `renderer` are absent. An
unsafe value such as `C:\Users\alice\secret.txt` or `a=b` becomes
`"[filtered]"`.

### `bug_report`

With a metrics snapshot attached:

```json
{
  "api_key": "<PostHog project key>",
  "batch": [
    {
      "event": "bug_report",
      "distinct_id": "0d5a8c1e-3b1e-4a5e-9f0c-6a4a8f3d2b71",
      "properties": {
        "$process_person_profile": false,
        "app_release": "3.2.0-beta.3",
        "summary": "Game froze after opening four tabs",
        "metrics": {
          "sampledAt": "[filtered]",
          "windows": 2,
          "tabs": 4,
          "connected": 3,
          "heapUsedMb": 412,
          "heapCommittedMb": 512,
          "heapMaxMb": 768,
          "nonHeapUsedMb": 96,
          "threads": 42,
          "gcCount": 18,
          "gcDeltaCount": 2,
          "gcDeltaTimeMs": 13,
          "fps": 60.0,
          "frameMaxMs": 16.7
        }
      }
    }
  ]
}
```

The `summary` is sent verbatim after trimming; strings inside `metrics` are
scrubbed. `sampledAt` is an ISO-8601 timestamp (`Instant.now().toString()`);
its colons fail the format filter, so it is serialized as `"[filtered]"`. A
path or other unsafe value in a metric string likewise becomes `"[filtered]"`.
`fps` and `frameMaxMs` are numbers, or `null` when non-finite.

## What is stored locally

`<data dir>` and `<config dir>` are Warlock's per-user data and config
directories (`appDirs.getUserDataDir()`/`getUserConfigDir()` on desktop,
`filesDir`/`dataDir` on Android).

| Path | Contents | Retention |
| --- | --- | --- |
| `<config dir>/crash-reporting.txt` | Crash-report consent (`enabled`/`disabled`); missing means not asked. | Kept until changed. |
| `<data dir>/crash-reports/` | Pretty-printed copies of crash reports as handed to Sentry, `<epochMs>-<eventId>.json`. | Up to 25; oldest deleted first. |
| `<data dir>/telemetry-<pid>/` | Local performance telemetry while profiling: `snapshot.json`, `samples.jsonl`, `events.jsonl` (8 MiB rotation, keeping `.1`–`.3`), and `diag/` bundles. | `diag/` capped at 64 MiB (oldest bundle first), at most 12 bundles per session and a 30-minute cooldown per trigger. See [TELEMETRY_FOR_LLMS.md](TELEMETRY_FOR_LLMS.md). |
| `<data dir>/perf-<pid>.csv` | CSV rows sampled every 5 seconds while profiling. | Kept until you delete it. |
| `<config dir>/telemetry-preferences.json` (pending #182) | Four boolean opt-in flags. | Kept until changed; malformed reads as all off. |
| Local PostHog batch copies (pending #182) | Copies of each batch without `distinct_id`, one JSON file per batch (`TelemetryBatchRingBuffer`). | Capped at 5 MiB total; oldest deleted first. No production directory is wired on this branch. |

## Previewing, inspecting, deleting, and turning off

### Available in this build

- **Crash reports:** open **Settings → Crash reports** to read a saved report's
  full JSON in the right-hand pane. Uncheck **Send anonymous crash reports** at
  any time: the switch changes immediately, but the choice is written to disk
  and the Sentry SDK is closed on a background worker. Closing the SDK can wait
  for and flush reports already queued for sending, so a crash report queued
  just before you uncheck may still reach Sentry. No new reports are started or
  queued once the close completes, and the opt-out is read back on the next
  launch. **Delete these copies** (with confirmation) deletes the local JSON
  copies only, not reports Sentry already received.
- **Local performance telemetry:** start or stop profiling with **Help →
  Performance...** or omit `--profile`. To remove the local files, stop
  profiling, then delete `<data dir>/telemetry-<pid>/` and
  `<data dir>/perf-<pid>.csv`. Nothing there is uploaded automatically.
- Deleting local copies never recalls data already uploaded.

### Pending #182 (product telemetry and bug reports)

No product-telemetry UI exists on this branch. Planned controls:

- **Preview:** show the pretty-printed batch JSON `previewNextPayload()` would
  upload next, without sending or flushing. The current client does not filter
  already-queued events or strip `os_name`/`renderer` after recording.
- **Inspect local copies:** read the JSON files written by
  `TelemetryBatchRingBuffer`, or use the preview.
- **Delete local data:** clear the local batch directory.
- **Disable reporting:** uncheck any of the four toggles; each change writes
  `telemetry-preferences.json` atomically and applies to new events for this
  session and the next launch. Turning options off does not delete existing
  local copies.
- Bug reports are sent only when the user presses **Send Bug Report** (enabled
  for a non-blank summary); closing the form sends nothing.

## Related documentation

- [Telemetry for LLMs](TELEMETRY_FOR_LLMS.md) — local performance telemetry
  format, cursor protocol, event kinds, alert codes, diagnostic bundles.
- [Performance & memory monitoring](PERFORMANCE_MONITORING.md)
- [Lich MicroVM mode](lich-microvm.md)
