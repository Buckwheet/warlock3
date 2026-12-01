import json
import os
import tempfile
import unittest

import telemetry_poll


def write_lines(path, records):
    with open(path, "w", encoding="utf-8") as f:
        for rec in records:
            f.write(json.dumps(rec) + "\n")


def rec(run_id, seq):
    return {"schemaVersion": 1, "pid": 123, "runId": run_id, "seq": seq,
            "tsEpochMs": 1000 + seq, "tsIso": "2026-01-01T00:00:00Z"}


class FindNewestTest(unittest.TestCase):
    def test_find_newest_picks_latest_snapshot_and_ignores_other_dirs(self):
        with tempfile.TemporaryDirectory() as root:
            older = os.path.join(root, "telemetry-1")
            newer = os.path.join(root, "telemetry-2")
            other = os.path.join(root, "perf-1")
            for d in (older, newer, other):
                os.mkdir(d)
            snap_old = os.path.join(older, "snapshot.json")
            snap_new = os.path.join(newer, "snapshot.json")
            with open(snap_old, "w") as f:
                f.write("{}")
            with open(snap_new, "w") as f:
                f.write("{}")
            os.utime(snap_old, (1000000000, 1000000000))
            os.utime(snap_new, (2000000000, 2000000000))
            result = telemetry_poll.find_newest(root)
            self.assertEqual(result, newer)
            self.assertNotEqual(result, other)

    def test_find_newest_returns_none_without_telemetry_dir(self):
        with tempfile.TemporaryDirectory() as root:
            os.mkdir(os.path.join(root, "perf-1"))
            result = telemetry_poll.find_newest(root)
            self.assertIsNone(result)


class ReadNewTest(unittest.TestCase):
    def test_first_poll_returns_every_record(self):
        with tempfile.TemporaryDirectory() as d:
            write_lines(os.path.join(d, "events.jsonl"), [rec(1, 1), rec(1, 2), rec(1, 3)])
            _, records = telemetry_poll.read_new(d, "events.jsonl", None)
            self.assertEqual([r["seq"] for r in records], [1, 2, 3])

    def test_second_poll_returns_only_records_after_cursor(self):
        with tempfile.TemporaryDirectory() as d:
            write_lines(os.path.join(d, "events.jsonl"), [rec(1, 1), rec(1, 2), rec(1, 3)])
            _, records = telemetry_poll.read_new(d, "events.jsonl", (1, 2))
            self.assertEqual([r["seq"] for r in records], [3])
            self.assertNotIn(2, [r["seq"] for r in records])

    def test_follows_across_rotation(self):
        with tempfile.TemporaryDirectory() as d:
            write_lines(os.path.join(d, "events.jsonl.1"), [rec(1, 1), rec(1, 2)])
            write_lines(os.path.join(d, "events.jsonl"), [rec(1, 3), rec(1, 4)])
            _, records = telemetry_poll.read_new(d, "events.jsonl", (1, 2))
            self.assertEqual([r["seq"] for r in records], [3, 4])

    def test_skips_torn_final_line(self):
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "events.jsonl")
            with open(path, "w") as f:
                f.write(json.dumps(rec(1, 4)) + "\n")
                f.write('{"seq": 5, "runId": 1\n')
                f.write(json.dumps(rec(1, 6)) + "\n")
            _, records = telemetry_poll.read_new(d, "events.jsonl", None)
            self.assertEqual([r["seq"] for r in records], [4, 6])

    def test_new_run_returns_all_of_the_new_run(self):
        with tempfile.TemporaryDirectory() as d:
            records = [rec(1, i) for i in range(1, 41)] + [rec(2, i) for i in range(1, 4)]
            write_lines(os.path.join(d, "events.jsonl"), records)
            _, kept = telemetry_poll.read_new(d, "events.jsonl", (1, 40))
            self.assertEqual([(r["runId"], r["seq"]) for r in kept],
                             [(2, 1), (2, 2), (2, 3)])

    def test_rotated_away_cursor_run_returns_everything_present(self):
        with tempfile.TemporaryDirectory() as d:
            write_lines(os.path.join(d, "events.jsonl"), [rec(2, 1), rec(2, 2)])
            _, kept = telemetry_poll.read_new(d, "events.jsonl", (1, 40))
            self.assertEqual([r["seq"] for r in kept], [1, 2])



import contextlib
import io

def make_snapshot(written=1000, interval=5000, alerts=None, latest=None):
    return {"writtenAtEpochMs": written, "intervalMs": interval,
            "latestSample": latest if latest is not None else {
                "runId": 1, "pid": 123, "heapUsedMb": 128, "heapMaxMb": 512,
                "fps": 60, "frameMaxMs": 33},
            "activeAlerts": alerts if alerts is not None else []}

def sample(seq, run=1):
    return {"runId": run, "seq": seq}

def event(kind="sample", code=None, state=None, run=1, seq=1):
    e = {"runId": run, "seq": seq, "kind": kind}
    if code is not None:
        e["code"] = code
    if state is not None:
        e["state"] = state
    return e

def alert(code, severity, state):
    return {"code": code, "severity": severity, "state": state}

class ExitCodeTest(unittest.TestCase):
    def test_fresh_snapshot_without_alerts_exits_0(self):
        self.assertEqual(telemetry_poll.exit_code(make_snapshot(), 1000 + 1000), 0)

    def test_raised_critical_alert_exits_2(self):
        snap = make_snapshot(alerts=[alert("heap", "critical", "raised")])
        self.assertEqual(telemetry_poll.exit_code(snap, 2000), 2)

    def test_cleared_critical_alert_exits_0(self):
        snap = make_snapshot(alerts=[alert("heap", "critical", "cleared")])
        self.assertEqual(telemetry_poll.exit_code(snap, 2000), 0)

    def test_warn_alert_exits_0(self):
        snap = make_snapshot(alerts=[alert("heap", "warn", "raised")])
        self.assertEqual(telemetry_poll.exit_code(snap, 2000), 0)

    def test_missing_snapshot_exits_1(self):
        self.assertEqual(telemetry_poll.exit_code(None, 2000), 1)

    def test_snapshot_exactly_three_intervals_old_is_not_stale(self):
        snap = make_snapshot(written=1000, interval=1000)
        self.assertEqual(telemetry_poll.exit_code(snap, 1000 + 3000), 0)

    def test_snapshot_one_ms_past_three_intervals_is_stale(self):
        snap = make_snapshot(written=1000, interval=1000)
        self.assertEqual(telemetry_poll.exit_code(snap, 1000 + 3001), 1)

    def test_critical_wins_over_stale(self):
        snap = make_snapshot(written=0, interval=1000,
                             alerts=[alert("heap", "critical", "raised")])
        self.assertEqual(telemetry_poll.exit_code(snap, 10_000), 2)

class DigestTest(unittest.TestCase):
    def test_digest_names_the_active_alert_code(self):
        snap = make_snapshot(alerts=[alert("heap_growth", "critical", "raised")])
        text = telemetry_poll.digest(snap, [sample(1)], [])
        self.assertIn("heap_growth", text)
        self.assertIn("critical", text)

    def test_digest_says_no_active_alerts_when_none(self):
        text = telemetry_poll.digest(make_snapshot(), [sample(1)], [])
        self.assertIn("no active alerts", text)
        self.assertNotIn("critical", text)

    def test_digest_rounds_float_fps_to_two_decimals(self):
        snap = make_snapshot(latest={"runId": 1, "pid": 123, "heapUsedMb": 128, "heapMaxMb": 512, "fps": 222.27265341758653, "frameMaxMs": 33})
        text = telemetry_poll.digest(snap, [sample(1)], [])
        self.assertIn("fps 222.27 frameMax 33", text)
        self.assertNotIn("222.2726", text)

    def test_digest_rounds_float_frame_max_to_two_decimals(self):
        snap = make_snapshot(latest={"runId": 1, "pid": 123, "heapUsedMb": 128, "heapMaxMb": 512, "fps": 60, "frameMaxMs": 33.456})
        text = telemetry_poll.digest(snap, [sample(1)], [])
        self.assertIn("frameMax 33.46", text)
        self.assertNotIn("33.456", text)

    def test_digest_rounds_at_the_second_decimal_boundary(self):
        snap = make_snapshot(latest={"runId": 1, "pid": 123, "heapUsedMb": 128, "heapMaxMb": 512, "fps": 1.239, "frameMaxMs": 33})
        text = telemetry_poll.digest(snap, [sample(1)], [])
        self.assertIn("fps 1.24 ", text)
        self.assertNotIn("1.239", text)
        snap = make_snapshot(latest={"runId": 1, "pid": 123, "heapUsedMb": 128, "heapMaxMb": 512, "fps": 1.2, "frameMaxMs": 33})
        text = telemetry_poll.digest(snap, [sample(1)], [])
        self.assertIn("fps 1.2 ", text)
        self.assertNotIn("1.20", text)

    def test_digest_keeps_integer_values_unchanged(self):
        text = telemetry_poll.digest(make_snapshot(), [sample(1)], [])
        self.assertIn("fps 60 frameMax 33", text)
        self.assertNotIn("60.0", text)

    def test_digest_rounds_float_heap_to_two_decimals(self):
        snap = make_snapshot(latest={"runId": 1, "pid": 123, "heapUsedMb": 127.999, "heapMaxMb": 512, "fps": 60, "frameMaxMs": 33})
        text = telemetry_poll.digest(snap, [sample(1)], [])
        self.assertIn("heap 128.0/512", text)
        self.assertNotIn("127.999", text)

class MainTest(unittest.TestCase):
    def test_main_second_call_prints_only_new_samples(self):
        with tempfile.TemporaryDirectory() as root:
            d = os.path.join(root, "telemetry-1")
            os.mkdir(d)
            snap = make_snapshot()
            with open(os.path.join(d, "snapshot.json"), "w") as f:
                json.dump(snap, f)
            with open(os.path.join(d, "samples.jsonl"), "w") as f:
                f.write(json.dumps({"runId": 1, "seq": 1}) + "\n")
                f.write(json.dumps({"runId": 1, "seq": 2}) + "\n")
            cursor = os.path.join(root, "cursor.json")
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                telemetry_poll.main([root, "--cursor", cursor])
            first = buf.getvalue()
            buf = io.StringIO()
            with open(os.path.join(d, "samples.jsonl"), "a") as f:
                f.write(json.dumps({"runId": 1, "seq": 3}) + "\n")
            with contextlib.redirect_stdout(buf):
                telemetry_poll.main([root, "--cursor", cursor])
            second = buf.getvalue()
            self.assertIn("new samples: 1", second)
            self.assertNotIn("(seq range 1-2)", second)

if __name__ == "__main__":
    unittest.main()
