# Telemetry and bug reporting

Warlock 3 has optional, anonymous crash reporting, product telemetry, and bug
reporting. Everything that leaves your device is opt-in, and every automatic
category is off by default.

There are three independent paths:

| Path | Where you turn it on | Default | Destination |
| --- | --- | --- | --- |
| **Crash reports** | **Settings → Crash reports** | Off until you answer the first-launch notice | Sentry |
| **Product telemetry and bug reports** | **Help → Telemetry & Bug Reporting…** (desktop) | Every category off | PostHog (US) |
| **Local performance telemetry** | **Help → Performance…** or `--profile` | Off unless you start profiling for the session | Local disk only |

Development and debug builds never send crash reports.

## Opt-in privacy model

- **Everything defaults to off.** The four telemetry categories live in
  `telemetry-preferences.json` in Warlock's user config directory. A missing,
  unreadable, or malformed file reads as all off, and a flag that is not a JSON
  boolean or has duplicate keys invalidates the file back to the all-off
  default. Crash-report consent is stored separately in
  `crash-reporting.txt`; until you answer **Send crash reports?**, nothing is
  sent.
- **Anonymous PostHog mode.** Every event carries
  `"$process_person_profile": false` and `"$geoip_disable": true`.
  `distinct_id` is a random UUID generated when the process starts and used
  only for that launch: it is not persisted, there is no user profile, and the
  UUID is removed from local batch copies. Uploads go over HTTPS only to
  `https://us.i.posthog.com/batch/` (a non-HTTPS endpoint is refused) and are
  gzip-compressed.
- **IP addresses are never in an event payload.** `$geoip_disable: true` skips
  PostHog's location enrichment. Like any HTTPS request, the connection's IP
  address is visible to the server at the network layer; the receiving PostHog
  project must discard client IP data, and the client cannot prevent the
  network peer from seeing the source address.
- **Free-text scrubbing.** Every string value in an `interaction_timing` event
  and in attached metrics is passed through `safeName`: a value must be 1–64
  characters of letters, digits, spaces, and `._#@()[]-`, with no `=` or `:`,
  no path separators, and no whitespace-preceded dash flag. Anything else —
  including an empty string, a filesystem path, a command line, or a
  `key=value` pair — is replaced with `"[filtered]"`. JSON keys, numbers,
  booleans, and `null` are kept. The one exception is the free-text **summary**
  you type into a bug report, which is sent as entered (trimmed to 1,000
  characters); see [Bug reports](#bug-reports).

## What each option sends

### Toggles in Help → Telemetry & Bug Reporting…

| Toggle | What it sends when on |
| --- | --- |
| **Performance & Lag Metrics** (`performanceMetrics`) | Stores your opt-in for performance and lag summaries. In the current build this toggle does not upload an event by itself: performance samples stay in the local `telemetry-<pid>/` files while performance profiling is on, and a scrubbed metrics snapshot is sent only if you explicitly tick **Attach scrubbed performance metrics** in a bug report. |
| **UI Interaction Timing** (`interactionTiming`) | Records UI interaction timings and queues `interaction_timing` events for PostHog. The measured interactions are `story_page_scroll` (page scroll in the main game window), `prefix_sum_rebuild` (scroll-list prefix-sum rebuild), and `group_hud_recompose` (Group HUD recomposition). Each event carries the scrubbed `name`, `duration_ms`, `item_count`, and `app_release`, plus the anonymity fields above and, only when **System & Hardware Profile** is also on, `os_name` and `renderer`. No game text, character or account names, or file paths are recorded. Turning the toggle off stops recording and drops queued `interaction_timing` events before upload. |
| **System & Hardware Profile** (`systemProfile`) | Does not queue an event of its own. When on, it adds `os_name` (the JVM's `os.name`, for example `Mac OS X`) and `renderer` (the Skiko renderer value, or `compose` when unset) to `interaction_timing` events. Turning it off strips `os_name` and `renderer` from any events still queued before they upload. |
| **Auto-Attach Diagnostic Bundles** (`attachDiagnostics`) | Stores your opt-in for attaching captured diagnostic bundles to reports. In the current build no diagnostic bundle is uploaded automatically; captures stay on disk under `telemetry-<pid>/diag/`. Every diagnostic bundle remains local, and no heap dump is ever taken. |

### Crash Reports

**Settings → Crash reports → Send anonymous crash reports** controls crash
reporting to Sentry. When on, Warlock sends a report if the app crashes in a
release build. The report contains the exception type, message, stack trace,
and cause chain, the release identifier (`desktop@<version>`,
`android@<version>`, or `ios@<version>`), an event ID, and the basic
platform/runtime context needed to triage the crash.

On desktop and Android, Sentry's client-side collection of user information,
hostname/server name, file paths, database query data, cookies, URL query
strings, and HTTP headers and bodies is disabled, GraphQL data collection is
disabled, and the event's user field is cleared on every report before it is
sent (including the per-install ID the Android SDK would otherwise attach). On
iOS, `sendDefaultPii` is false and the user field is cleared before sending.
The Sentry project also strips the sending IP and scrubs PII server-side.

A copy of each report is saved locally in `<data dir>/crash-reports/` before it
is handed to the SDK for sending, up to 25 reports (oldest deleted first). A
local copy does not prove the report reached Sentry. Deleting local copies in
**Settings → Crash reports** does not delete reports Sentry has already
received.

### Bug reports

**Help → Telemetry & Bug Reporting… → Report a Bug** sends a `bug_report`
event when you press **Send Bug Report** (enabled only for a non-blank
summary). This is a user-initiated action and is not gated by the four category
toggles.

- **Summary** — saved locally and sent as entered, trimmed to 1,000
  characters. It is **not** scrubbed, so do not include personal information,
  passwords, character or account names, or game text.
- **Attach scrubbed performance metrics** — when ticked, attaches the latest
  local performance sample (or one fresh sample on a fresh launch) as a
  `metrics` object. Every string in that object goes through `safeName`; paths
  become `"[filtered]"`. The sample contains counters such as window, tab,
  connected-tab, heap, thread, GC, FPS, and frame-time values.

### What is never sent

Automatic telemetry payloads never contain:

- IP addresses (see the network-layer note above), hostnames, or computer names;
- character names, account names, passwords, or Simutronics credentials;
- game text, typed commands, macro/script contents, or window contents;
- file paths, OS usernames, command lines, or environment values;
- a persistent cross-launch identifier (the PostHog `distinct_id` is a fresh
  per-launch UUID and is omitted from local copies);
- heap dumps or diagnostic bundles.

Local performance telemetry (`telemetry-<pid>/`) and diagnostic bundles
(`telemetry-<pid>/diag/`) are never uploaded automatically. The only
user-typed exception is the bug-report summary described above.

## Example scrubbed payloads

PostHog receives a batch wrapper with the public project key and a `batch`
array. Local copies under `telemetry-batches/` use the same shape but omit each
event's `distinct_id`.

### `ui_interaction` (UI interaction timing)

The UI-interaction timing event is named `interaction_timing` on the wire
(some material calls this payload `ui_interaction`). With **UI Interaction
Timing** and **System & Hardware Profile** both on:

```json
{
  "api_key": "<PostHog project key>",
  "batch": [
    {
      "event": "interaction_timing",
      "distinct_id": "0d5a8c1e-3b1e-4a5e-9f0c-6a4a8f3d2b71",
      "properties": {
        "$process_person_profile": false,
        "$geoip_disable": true,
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

Without **System & Hardware Profile**, the `os_name` and `renderer` keys are
absent. A value that fails the scrubber is shown as `"[filtered]"`, for
example:

```json
{
  "event": "interaction_timing",
  "properties": {
    "$process_person_profile": false,
    "$geoip_disable": true,
    "app_release": "3.2.0-beta.3",
    "name": "[filtered]",
    "duration_ms": 5.0,
    "item_count": 0
  }
}
```

### `bug_report`

A bug report with **Attach scrubbed performance metrics** ticked:

```json
{
  "api_key": "<PostHog project key>",
  "batch": [
    {
      "event": "bug_report",
      "distinct_id": "0d5a8c1e-3b1e-4a5e-9f0c-6a4a8f3d2b71",
      "properties": {
        "$process_person_profile": false,
        "$geoip_disable": true,
        "app_release": "3.2.0-beta.3",
        "summary": "Game froze after opening four tabs",
        "metrics": {
          "sampledAt": 1764556800000,
          "windows": 2,
          "tabs": 4,
          "connected": 3,
          "heapUsedMb": 412,
          "heapCommittedMb": 512,
          "heapMaxMb": 256,
          "nonHeapUsedMb": 96,
          "threads": 42,
          "gcCount": 18,
          "gcDeltaCount": 2,
          "gcDeltaTimeMs": 31,
          "fps": 60.0,
          "frameMaxMs": 16.7
        }
      }
    }
  ]
}
```

The `summary` above is sent verbatim after trimming; any personally
identifying text you type into it is your choice. Strings inside `metrics`
(for example a path planted in a gauge value) are replaced with
`"[filtered]"`.

## What is stored locally

`<data dir>` and `<config dir>` are Warlock's per-user data and config
directories (`appDirs.getUserDataDir()` / `appDirs.getUserConfigDir()` on
desktop, for example `%LOCALAPPDATA%\WarlockFE\warlock` on Windows; the app's
internal `filesDir` / `dataDir` on Android).

| Path | Contents | Retention |
| --- | --- | --- |
| `<config dir>/telemetry-preferences.json` | The four boolean opt-in flags. | Kept until changed; malformed or missing reads as all off. |
| `<config dir>/crash-reporting.txt` | Crash-report consent (`enabled` or `disabled`). Missing means not asked yet. | Kept until changed. |
| `<data dir>/telemetry-batches/` | Local copies of each PostHog batch (scrubbed, without `distinct_id`), one JSON file per batch. | Capped at 5 MiB total; oldest batches are deleted first. The **Local Reports** count in the dialog is the number of files here. |
| `<data dir>/crash-reports/` | Pretty-printed copies of crash reports exactly as handed to Sentry, named `<epochMs>-<eventId>.json`. | Up to 25 reports; oldest deleted first. |
| `<data dir>/telemetry-<pid>/` | Local performance telemetry while profiling is on: `snapshot.json`, `samples.jsonl`, `events.jsonl` (each JSONL stream rotates at 8 MiB, keeping `.1`–`.3`), and `diag/` diagnostic bundles (`classes.txt`, `threads.json`, `metrics.json`, `alerts.json`, `manifest.json`). | `diag/` is capped at 64 MiB (oldest bundle deleted first); at most 12 bundles per session and a 30-minute cooldown per trigger code. See [TELEMETRY_FOR_LLMS.md](TELEMETRY_FOR_LLMS.md) and [PERFORMANCE_MONITORING.md](PERFORMANCE_MONITORING.md). |
| `<data dir>/perf-<pid>.csv` | CSV rows sampled every 5 seconds while profiling is on. | Kept on disk until you delete it. |

Local batch copies are written before an upload attempt and also saved at
shutdown for events still queued, so they can show what was prepared for
sending even when the upload failed or was backed off.

## Previewing, inspecting, deleting, and turning off

### Preview the next payload

Open **Help → Telemetry & Bug Reporting…** and press **Preview Next Payload**.
The dialog shows the pretty-printed batch JSON that would be uploaded next,
with current opt-outs applied (for example queued `interaction_timing` events
disappear if **UI Interaction Timing** was switched off, and `os_name` /
`renderer` are stripped if **System & Hardware Profile** is off). Previewing
does not send or flush anything.

### Inspect local copies

- **Telemetry batches:** read the JSON files under
  `<data dir>/telemetry-batches/`, or use **Preview Next Payload** for what is
  currently queued.
- **Crash reports:** open **Settings → Crash reports** and select a report to
  read its full JSON in the right-hand pane.
- **Local performance telemetry and diagnostic bundles:** read the files under
  `<data dir>/telemetry-<pid>/` while profiling is on (or afterwards). These
  are local only and never uploaded automatically.

### Delete local telemetry data

- **Product telemetry batches:** in **Help → Telemetry & Bug Reporting…**,
  press **Delete Local Data**. It deletes everything under
  `telemetry-batches/` and the **Local Reports** count drops to 0.
- **Crash report copies:** in **Settings → Crash reports**, press **Delete
  these copies** and confirm. This deletes the local JSON copies; it does not
  delete reports Sentry has already received.
- **Local performance telemetry:** stop profiling (or launch without
  `--profile`), then delete `<data dir>/telemetry-<pid>/` and
  `<data dir>/perf-<pid>.csv`. Nothing in those files is sent anywhere.
- Deleting local copies never recalls data that was already uploaded.

### Disable reporting at any time

- **Product telemetry:** open **Help → Telemetry & Bug Reporting…** and
  uncheck **Performance & Lag Metrics**, **UI Interaction Timing**, **System &
  Hardware Profile**, or **Auto-Attach Diagnostic Bundles**. Each change is
  written atomically to `telemetry-preferences.json` immediately and takes
  effect for this session and the next launch. Turning **UI Interaction
  Timing** off stops interaction recording and drops queued interaction
  events; turning **System & Hardware Profile** off strips its fields from
  events still queued. Turning options off does not delete existing local
  copies — use **Delete Local Data** for that.
- **Crash reports:** open **Settings → Crash reports** and uncheck **Send
  anonymous crash reports**. Future crash reports are not started or sent
  until you opt in again. Local copies remain until you delete them.
- **Local performance telemetry:** press **Stop profiling** in **Help →
  Performance…** (or omit `--profile`). No files are written while profiling
  is off.
- Bug reports are only sent when you press **Send Bug Report**; closing the
  dialog or leaving the summary blank sends nothing.

## Related documentation

- [Telemetry for LLMs](TELEMETRY_FOR_LLMS.md) — on-disk local performance
  telemetry format, cursor protocol, event kinds, alert codes, and diagnostic
  bundles.
- [Performance & memory monitoring](PERFORMANCE_MONITORING.md) — how to read
  local performance telemetry and diagnose memory issues.
- [Lich MicroVM mode](lich-microvm.md) — a separate feature with its own data
  handling and privacy table.
