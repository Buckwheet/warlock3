"""Reference poller for a Warlock telemetry directory (issue #16 P6). Standard library only."""
import json
import os
import re

ROTATIONS = 3
DIGEST_MAX_LINES = 40  # ASSUMED (issue #15): event entry lines before the '... N more' tail
DIR_PATTERN = re.compile(r"^telemetry-(\d+)$")

def find_newest(root):
    """Path of the newest telemetry-<pid> dir under root, or None. Newest = snapshot.json mtime, else dir mtime."""
    best = None
    best_mtime = None
    for name in os.listdir(root):
        if not DIR_PATTERN.match(name):
            continue
        path = os.path.join(root, name)
        if not os.path.isdir(path):
            continue
        snap = os.path.join(path, "snapshot.json")
        if os.path.isfile(snap):
            mtime = os.path.getmtime(snap)
        else:
            mtime = os.path.getmtime(path)
        if best is None or mtime > best_mtime:
            best = path
            best_mtime = mtime
    return best

def read_new(directory, stream, cursor):
    """cursor is (runId, lastSeq) or None. Returns (new_cursor, records). Records are dicts in file order."""
    records = []
    for i in range(ROTATIONS, 0, -1):
        path = "%s.%d" % (os.path.join(directory, stream), i)
        if os.path.isfile(path):
            _load_lines(path, records)
    path = os.path.join(directory, stream)
    if os.path.isfile(path):
        _load_lines(path, records)
    if cursor is None:
        new_cursor = (records[-1]["runId"], records[-1]["seq"]) if records else None
        return new_cursor, records
    p = -1
    for idx, rec in enumerate(records):
        if rec.get("runId") == cursor[0]:
            p = idx
    kept = [rec for idx, rec in enumerate(records)
            if idx > p or (rec.get("runId") == cursor[0] and rec.get("seq", -1) > cursor[1])]
    new_cursor = (kept[-1]["runId"], kept[-1]["seq"]) if kept else cursor
    return new_cursor, kept

def _load_lines(path, out):
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            try:
                out.append(json.loads(line))
            except ValueError:
                pass

import sys

EXIT_OK, EXIT_STALE_OR_MISSING, EXIT_CRITICAL = 0, 1, 2

def exit_code(snapshot, now_ms):
    if snapshot is None:
        return EXIT_STALE_OR_MISSING
    for alert in snapshot.get("activeAlerts") or []:
        if alert.get("severity") == "critical" and alert.get("state") == "raised":
            return EXIT_CRITICAL
    written = snapshot.get("writtenAtEpochMs")
    interval = snapshot.get("intervalMs")
    if written is None or interval is None:
        return EXIT_STALE_OR_MISSING
    if now_ms - written > 3 * interval:
        return EXIT_STALE_OR_MISSING
    return EXIT_OK

def fmt_value(v):
    """Floats rounded to 1 decimal, or 2 below 1 so small values keep their digits; other values are printed as-is."""
    if isinstance(v, float):
        return str(round(v, 2 if v < 1 else 1))
    return str(v)

NAMED_KINDS = ("alert", "frame_stall", "diag_captured", "uncaught_exception")

def named_line(kind, e):
    """One event named with its code, state, trigger and file when present."""
    detail = [str(e[k]) for k in ("code", "state", "trigger", "file") if e.get(k) is not None]
    return " ".join([kind] + detail)

def event_lines(events):
    """Named kinds get one line each, in file order. Every other kind gets one count line, placed at its first occurrence."""
    lines = []
    slot = {}
    for e in events:
        kind = e.get("kind", e.get("type", "?"))
        if kind in NAMED_KINDS:
            lines.append(named_line(kind, e))
        elif kind in slot:
            slot[kind][1] += 1
        else:
            slot[kind] = [len(lines), 1]
            lines.append(None)
    for kind, (idx, n) in slot.items():
        lines[idx] = "%s x%d" % (kind, n)
    if len(lines) > DIGEST_MAX_LINES:
        extra = len(lines) - DIGEST_MAX_LINES
        lines = lines[:DIGEST_MAX_LINES] + ["... %d more" % extra]
    return lines

def digest(snapshot, samples, events):
    if snapshot is None:
        return "no snapshot"
    parts = []
    latest = snapshot.get("latestSample") or {}
    run_id = latest.get("runId", snapshot.get("runId"))
    pid = snapshot.get("pid", latest.get("pid"))
    import time
    written = snapshot.get("writtenAtEpochMs")
    age_s = None
    if written is not None:
        age_s = max(0, int((time.time() * 1000 - written) / 1000))
    parts.append("run %s pid %s" % (run_id, pid))
    if age_s is not None:
        parts.append("age %ds" % age_s)
    alerts = snapshot.get("activeAlerts") or []
    if alerts:
        parts.append("active alerts: " + "; ".join(
            "%s %s %s" % (a.get("code"), a.get("severity"), a.get("state")) for a in alerts))
    else:
        parts.append("no active alerts")
    if latest:
        parts.append("heap %s/%s fps %s frameMax %s" % (
            fmt_value(latest.get("heapUsedMb")), fmt_value(latest.get("heapMaxMb")),
            fmt_value(latest.get("fps")), fmt_value(latest.get("frameMaxMs"))))
    parts.append("new samples: %d (seq range %s-%s)" % (
        len(samples),
        samples[0].get("seq") if samples else None,
        samples[-1].get("seq") if samples else None))
    parts.append("new events: %d" % len(events))
    lines = ["  " + line for line in event_lines(events)]
    return "\n".join([" | ".join(parts)] + lines)

def main(argv):
    import argparse
    parser = argparse.ArgumentParser(description="Reference poller digest")
    parser.add_argument("root")
    parser.add_argument("--cursor", default=None)
    args = parser.parse_args(argv)
    directory = find_newest(args.root)
    cursor = None
    cursor_path = args.cursor
    if cursor_path and os.path.isfile(cursor_path):
        try:
            with open(cursor_path, "r", encoding="utf-8") as f:
                cursor = json.load(f)
        except ValueError:
            cursor = None
    if cursor is not None and cursor.get("dir") != directory:
        cursor = None
    snap = None
    if directory:
        snap_path = os.path.join(directory, "snapshot.json")
        if os.path.isfile(snap_path):
            try:
                with open(snap_path, "r", encoding="utf-8") as f:
                    snap = json.load(f)
            except ValueError:
                snap = None
    samples_cursor = tuple(cursor["samples"]) if cursor and cursor.get("samples") else None
    events_cursor = tuple(cursor["events"]) if cursor and cursor.get("events") else None
    new_samples_cursor, samples = (read_new(directory, "samples.jsonl", samples_cursor) if directory else (None, []))
    new_events_cursor, events = (read_new(directory, "events.jsonl", events_cursor) if directory else (None, []))
    import time
    now_ms = int(time.time() * 1000)
    code = exit_code(snap, now_ms)
    print(digest(snap, samples, events))
    if cursor_path and directory:
        new_cursor = {"dir": directory,
                      "samples": list(new_samples_cursor) if new_samples_cursor else None,
                      "events": list(new_events_cursor) if new_events_cursor else None}
        with open(cursor_path, "w", encoding="utf-8") as f:
            json.dump(new_cursor, f)
    return code

if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
