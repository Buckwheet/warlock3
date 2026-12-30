# Telemetry and bug reporting

Warlock 3 includes optional, anonymous crash reporting, performance telemetry, and manual bug reporting. Every category is **opt-in and off by default**. Another front end of ours reports to the same PostHog project, and every message says which app it comes from.

| Path | Where | Default | Destination |
| --- | --- | --- | --- |
| **Crash reports** | **Settings → Crash & telemetry** | Off until you answer **Send crash reports?** | PostHog (US) |
| **Performance, interaction & system telemetry** | **Settings → Crash & telemetry** | All 4 toggles off | PostHog (US) |
| **Manual bug reports** | **Settings → Crash & telemetry** | User-triggered only | PostHog (US) |
| **Local performance profiler** | **Help → Performance...** or `--profile` | Off unless started | Local disk only |

## Opt-in privacy model

- **Everything defaults to off.** The four telemetry toggles (`performanceMetrics`, `interactionTiming`, `systemProfile`, `attachDiagnostics`) are stored in `<config dir>/telemetry-preferences.json`. Missing or malformed files read as all off. Crash-report consent is stored separately in `<config dir>/crash-reporting.txt`.
- **Which app, which release, which channel.** Every event and crash report carries four tags set in one place, so no message can forget them: `app` (the app's name, fixed when the app is built — `warlock3` here; never read from the settings or the version), `app_release`, `channel` (`release`, `beta`, `test` or `dev`, from the version) and `schema` (`2`; events of older versions have none). An event without `app` comes from an older version of this app. A `dev` version sends nothing at all, whatever the settings say.
- **A hard limit on what one computer sends.** No more than **50 events in one launch and 200 in one day** per computer, whatever any bug in this code does. The day's count is a small file beside the telemetry preferences — a date and a number, nothing that identifies anyone. Ten slots of the launch limit are kept for `app_session_start`, `app_session_end`, `connection_outcome`, `updater_outcome` and `app_startup`, so noise cannot push them out. Over-limit events are not queued and not saved; they are counted by name and `app_session_end` carries the total as `dropped_events`. A bug report you send by hand always goes out and never counts.
- **Summaries instead of one event per measurement.** Interaction times leave as one hourly summary (and the rest at the end of the session); slow lines, full queues, GC pauses and stalls leave as the first of each kind plus an hourly summary; window frame metrics leave as one app-wide event per 15 minutes. A real problem is still seen at once; the volume is not.
- **Anonymous PostHog mode.** Every outbound event sets `"$process_person_profile": false` and `"$geoip_disable": true`, and uses an ephemeral random UUID `distinct_id` generated once per launch (never persisted to disk and stripped from local batch copies). Uploads are gzip-compressed over HTTPS only to `https://us.i.posthog.com/batch/`.
- **IP addresses.** Event payloads contain no IP address field and disable GeoIP lookup (`$geoip_disable: true`). PostHog's HTTP endpoint still sees the connection's source IP at the network layer during upload.
- **Strict string scrubbing.** Automatic string properties pass through `DiagnosticsPrivacy.withSafeStrings()` (`safeName`), replacing file paths, command-line flags, `key=value` pairs, and unexpected punctuation with `"[filtered]"`. Window names are mapped to fixed anonymous kinds (`main`, `thoughts`, `room`, `group_hud`, `panel`, `other`)—custom user titles are never sent.
- **No upstream third-party reporting.** Crash reports and telemetry are sent exclusively to this fork's PostHog project (never to Sentry or the upstream `sproctor/warlock3` project).

## What each option sends

All toggles live in **Settings → Crash & telemetry**:

| Toggle | What it sends when enabled |
| --- | --- |
| **Send anonymous crash reports** | On uncaught crashes in release builds, sends a PostHog `$exception` event with exception type, scrubbed message, top 30 stack frames, release version (`desktop@<version>`), the four tags above, and a fingerprint built from the app's name, the exception type and the first three of our own stack frames so equal crashes of both apps do not land in one issue. Each kind of crash is sent **once in a launch** and at most **3 times in a day**; all kinds together at most **20 in a day** — an app that crashes at each start does not send hundreds. What is not sent is still saved on the computer, and the next crash of the same kind that is sent carries `repeated`, the number of those that were not. Crash reports have their own limit: the telemetry limits above never stop one, and a crash never uses theirs. A local copy is saved in `<data dir>/crash-reports/` before sending. |
| **Performance & Lag Metrics** (`performanceMetrics`) | `session_health` (FPS, heap/off-heap/direct/post-GC memory, process & thread-group CPU %, GC pause totals, scrollback depth bucket) every 15 minutes; the **first** `gc_pause_spike` (≥ 100 ms), `stream_parse_spike` (≥ 25 ms) and `stream_queue_backlog` (> 100) of a launch as today, all later ones summed into one hourly `spike_summary` (name, count, largest value, and for slow lines the largest number of highlight rules); `ui_stall` at most **5 in a launch**, one per different top frame, the rest only counted; `window_frame_metrics` as **one event per 15 minutes for the whole app** (a list by anonymized window kind: number of windows, worst frame p95/max, summed recomposition and line counts); plus `connection_outcome`, `proxy_handoff`, `app_startup` and `updater_outcome`. |
| **UI Interaction Timing** (`interactionTiming`) | One `interaction_summary` per hour — and the rest at the end of the session — with `name`, `count`, `avg_ms`, `p95_ms`, `max_ms` and `items_max` per interaction (story scrolls, list rebuilds, HUD recomposes, tab switches, drags, finds). No single measurement is ever sent; turning the toggle off throws away what was collected. |
| **System & Hardware Profile** (`systemProfile`) | Adds `os_name` and `renderer` to opted-in telemetry events and emits `app_session_start` / `app_session_end` (`os_name`, `arch`, `renderer`, `runtime`, `display_dpi`, `clean_exit`, and `dropped_events` when the limit above dropped anything). |
| **Auto-Attach Diagnostic Bundles** (`attachDiagnostics`) | Stores the choice, but currently **changes nothing**: diagnostic bundles are captured locally when telemetry alerts fire (heap near max, off-heap growth, leak suspects, sustained CPU), whatever this switch says. Captures stay under `telemetry-<pid>/diag/` and never include heap dumps. |

### Less than what you agreed to, plus an app name

The app now sends **less** than these switches ever agreed to: one event per measurement became hourly summaries, spikes are capped to the first of each kind, window metrics are aggregated app-wide, and a hard limit bounds everything a computer can send. On top of that, every message now says which app it comes from. Nobody has to be asked again: every switch stays exactly as you left it, and every switch is off for everyone new.

### Manual bug reports

In **Settings → Crash & telemetry**, you can submit a manual `bug_report` at any time:
- **Summary:** User-typed text (trimmed to 1,000 characters). Do not include passwords, account/character names, or private game text.
- **Attach scrubbed performance metrics (optional):** Attaches a scrubbed `PerformanceSample` snapshot.
- A bug report always goes out — the hard limit never holds it back, and it never counts against the limit.

### What is never sent

- Account names, passwords, character names, or SGE/Lich credentials
- Game stream text, commands, macros, aliases, highlight patterns, or custom window titles
- Hostnames, local file paths, or persistent user/install IDs

## Events we send

These are all the event names this code sends to PostHog; a test compares this list with the code and fails when one is missing on either side.

- `app_session_start`
- `app_session_end`
- `connection_outcome`
- `updater_outcome`
- `app_startup`
- `session_health`
- `window_frame_metrics`
- `gc_pause_spike`
- `stream_parse_spike`
- `stream_queue_backlog`
- `ui_stall`
- `proxy_handoff`
- `interaction_summary`
- `spike_summary`
- `bug_report`
- `$exception`

## Local storage, preview, and deletion

- **Preview Next Payload:** Shows the exact pretty-printed JSON queued for the next PostHog upload without sending it, including the four tags.
- **Local copies:** Saved in `<data dir>/crash-reports/` (up to 25 files, plus the small crash count file) and `<data dir>/telemetry-batches/` (capped at 5 MiB, oldest pruned automatically).
- **Delete Local Data:** Clears local batch/report copies immediately. Deleting local copies does not recall data already uploaded to PostHog.
- **Disable anytime:** Unchecking any toggle takes effect immediately, throws away what was collected for it, and strips disabled categories from any queued events before upload.