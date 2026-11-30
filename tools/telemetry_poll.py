"""Reference poller for a Warlock telemetry directory (issue #16 P6). Standard library only."""
import json
import os
import re

ROTATIONS = 3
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
