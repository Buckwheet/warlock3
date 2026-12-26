# Telemetry and bug reporting

Warlock 3 includes optional, anonymous crash reporting, performance telemetry, and manual bug reporting. Every category is **opt-in and off by default**.

| Path | Where | Default | Destination |
| --- | --- | --- | --- |
| **Crash reports** | **Settings → Crash & telemetry** | Off until you answer **Send crash reports?** | PostHog (US) |
| **Performance, interaction & system telemetry** | **Settings → Crash & telemetry** | All 4 toggles off | PostHog (US) |
| **Manual bug reports** | **Settings → Crash & telemetry** | User-triggered only | PostHog (US) |
| **Local performance profiler** | **Help → Performance...** or `--profile` | Off unless started | Local disk only |

## Opt-in privacy model

- **Everything defaults to off.** The four telemetry toggles (`performanceMetrics`, `interactionTiming`, `systemProfile`, `attachDiagnostics`) are stored in `<config dir>/telemetry-preferences.json`. Missing or malformed files read as all off. Crash-report consent is stored separately in `<config dir>/crash-reporting.txt`.
- **Anonymous PostHog mode.** Every outbound event sets `"$process_person_profile": false` and `"$geoip_disable": true`, and uses an ephemeral random UUID `distinct_id` generated once per launch (never persisted to disk and stripped from local batch copies). Uploads are gzip-compressed over HTTPS only to `https://us.i.posthog.com/batch/`.
- **IP addresses.** Event payloads contain no IP address field and disable GeoIP lookup (`$geoip_disable: true`). PostHog's HTTP endpoint still sees the connection's source IP at the network layer during upload.
- **Strict string scrubbing.** Automatic string properties pass through `DiagnosticsPrivacy.withSafeStrings()` (`safeName`), replacing file paths, command-line flags, `key=value` pairs, and unexpected punctuation with `"[filtered]"`. Window names are mapped to fixed anonymous kinds (`main`, `thoughts`, `room`, `group_hud`, `panel`, `other`)—custom user titles are never sent.
- **No upstream third-party reporting.** Crash reports and telemetry are sent exclusively to this fork's PostHog project (never to Sentry or the upstream `sproctor/warlock3` project).

## What each option sends

All toggles live in **Settings → Crash & telemetry**:

| Toggle | What it sends when enabled |
| --- | --- |
| **Send anonymous crash reports** | On uncaught crashes in release builds, sends a PostHog `$exception` event with exception type, scrubbed message, top 30 stack frames, and release version (`desktop@<version>`). A local copy is saved in `<data dir>/crash-reports/` before sending. |
| **Performance & Lag Metrics** (`performanceMetrics`) | `ui_stall` (frame gaps ≥ 250 ms + top 3 scrubbed frames), periodic/exit `session_health` (FPS, heap/off-heap/direct/post-GC memory, process & thread-group CPU %, GC pause totals, scrollback depth bucket), `window_frame_metrics` (anonymized window kind, frame p95/max, recomposition & line counts), `gc_pause_spike` (≥ 100 ms), `stream_parse_spike` (≥ 25 ms, rule counts only), `stream_queue_backlog` (> 100), `connection_outcome`, `proxy_handoff`, `app_startup`, and `updater_outcome`. |
| **UI Interaction Timing** (`interactionTiming`) | `interaction_timing` events (`story_page_scroll`, `prefix_sum_rebuild`, `group_hud_recompose`, `tab_switch`, `window_drag_gap`, `find_in_window_ms`) with duration and item count. |
| **System & Hardware Profile** (`systemProfile`) | Adds `os_name` and `renderer` to opted-in telemetry events and emits `app_session_start` / `app_session_end` (`os_name`, `arch`, `renderer`, `runtime`, `display_dpi`, `clean_exit`). |
| **Auto-Attach Diagnostic Bundles** (`attachDiagnostics`) | Stores opt-in for attaching scrubbed diagnostic summaries alongside stall alerts; local captures under `telemetry-<pid>/diag/` never include heap dumps. |

### Manual bug reports

In **Settings → Crash & telemetry**, you can submit a manual `bug_report` at any time:
- **Summary:** User-typed text (trimmed to 1,000 characters). Do not include passwords, account/character names, or private game text.
- **Attach scrubbed performance metrics (optional):** Attaches a scrubbed `PerformanceSample` snapshot.

### What is never sent

- Account names, passwords, character names, or SGE/Lich credentials
- Game stream text, commands, macros, aliases, highlight patterns, or custom window titles
- Hostnames, local file paths, or persistent user/install IDs

## Local storage, preview, and deletion

- **Preview Next Payload:** Shows the exact pretty-printed JSON queued for the next PostHog upload without sending it.
- **Local copies:** Saved in `<data dir>/crash-reports/` (up to 25 files) and `<data dir>/telemetry-batches/` (capped at 5 MiB, oldest pruned automatically).
- **Delete Local Data:** Clears local batch/report copies immediately. Deleting local copies does not recall data already uploaded to PostHog.
- **Disable anytime:** Unchecking any toggle takes effect immediately and strips disabled categories from any queued events before upload.
