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

    def test_digest_rounds_float_fps_to_one_decimal(self):
        snap = make_snapshot(latest={"runId": 1, "pid": 123, "heapUsedMb": 128, "heapMaxMb": 512, "fps": 222.27265341758653, "frameMaxMs": 33})
        text = telemetry_poll.digest(snap, [sample(1)], [])
        self.assertIn("fps 222.3 frameMax 33", text)
        self.assertNotIn("222.27", text)

    def test_digest_rounds_float_frame_max_to_one_decimal(self):
        snap = make_snapshot(latest={"runId": 1, "pid": 123, "heapUsedMb": 128, "heapMaxMb": 512, "fps": 60, "frameMaxMs": 33.456})
        text = telemetry_poll.digest(snap, [sample(1)], [])
        self.assertIn("frameMax 33.5", text)
        self.assertNotIn("33.456", text)
        self.assertNotIn("33.46", text)

    def test_digest_rounds_float_fps_at_one_to_one_decimal(self):
        snap = make_snapshot(latest={"runId": 1, "pid": 123, "heapUsedMb": 128, "heapMaxMb": 512, "fps": 1.239, "frameMaxMs": 33})
        text = telemetry_poll.digest(snap, [sample(1)], [])
        self.assertIn("fps 1.2 ", text)
        self.assertNotIn("1.239", text)
        snap = make_snapshot(latest={"runId": 1, "pid": 123, "heapUsedMb": 128, "heapMaxMb": 512, "fps": 1.2, "frameMaxMs": 33})
        text = telemetry_poll.digest(snap, [sample(1)], [])
        self.assertIn("fps 1.2 ", text)
        self.assertNotIn("1.20", text)

    def test_digest_keeps_integer_values_unchanged(self):
        text = telemetry_poll.digest(make_snapshot(), [sample(1)], [])
        self.assertIn("fps 60 frameMax 33", text)
        self.assertNotIn("60.0", text)

    def test_digest_rounds_float_heap_to_one_decimal(self):
        snap = make_snapshot(latest={"runId": 1, "pid": 123, "heapUsedMb": 127.999, "heapMaxMb": 512, "fps": 60, "frameMaxMs": 33})
        text = telemetry_poll.digest(snap, [sample(1)], [])
        self.assertIn("heap 128.0/512", text)
        self.assertNotIn("127.999", text)

    def test_digest_rounds_fps_below_one_to_two_decimals(self):
        snap = make_snapshot(latest={"runId": 1, "pid": 123, "heapUsedMb": 128, "heapMaxMb": 512, "fps": 0.456, "frameMaxMs": 33})
        text = telemetry_poll.digest(snap, [sample(1)], [])
        self.assertIn("fps 0.46 frameMax 33", text)
        self.assertNotIn("0.456", text)

    def test_digest_rounds_fps_at_one_up_to_one_decimal(self):
        snap = make_snapshot(latest={"runId": 1, "pid": 123, "heapUsedMb": 128, "heapMaxMb": 512, "fps": 1.04, "frameMaxMs": 33})
        text = telemetry_poll.digest(snap, [sample(1)], [])
        self.assertIn("fps 1.0 ", text)
        self.assertNotIn("1.04", text)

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

class EventDigestTest(unittest.TestCase):
    def test_repeated_kinds_collapse_to_one_count_line(self):
        events = [event("feed_report", seq=i) for i in range(1, 4)] + [event("stream_report", seq=i) for i in range(4, 6)]
        text = telemetry_poll.digest(make_snapshot(), [sample(1)], events)
        self.assertIn("feed_report x3", text)
        self.assertIn("stream_report x2", text)
        self.assertEqual(text.count("feed_report"), 1)
        self.assertNotIn("stream_report x3", text)

    def test_alerts_stay_individually_named(self):
        events = [event("alert", code="PARSE_SLOW", state="raised", seq=1),
                  event("alert", code="PARSE_SLOW", state="cleared", seq=2)]
        text = telemetry_poll.digest(make_snapshot(), [sample(1)], events)
        self.assertIn("alert PARSE_SLOW raised", text)
        self.assertIn("alert PARSE_SLOW cleared", text)
        self.assertEqual(text.count("alert PARSE_SLOW"), 2)
        self.assertNotIn("alert PARSE_SLOW x", text)

    def test_frame_stall_and_diag_captured_are_named(self):
        events = [event("frame_stall", code="STALL", state="raised", seq=1),
                  {"runId": 1, "seq": 2, "kind": "diag_captured", "trigger": "LEAK_SUSPECT", "file": "1764556800000-LEAK_SUSPECT"}]
        text = telemetry_poll.digest(make_snapshot(), [sample(1)], events)
        self.assertIn("frame_stall STALL raised", text)
        self.assertIn("diag_captured LEAK_SUSPECT 1764556800000-LEAK_SUSPECT", text)
        self.assertNotIn("frame_stall x", text)
        self.assertNotIn("diag_captured x", text)

    def test_uncaught_exception_is_named(self):
        events = [{"runId": 1, "seq": 1, "kind": "uncaught_exception", "exceptionClass": "java.lang.IllegalStateException"},
                  {"runId": 1, "seq": 2, "kind": "uncaught_exception", "exceptionClass": "java.lang.IllegalStateException"}]
        text = telemetry_poll.digest(make_snapshot(), [sample(1)], events)
        self.assertIn("uncaught_exception", text)
        self.assertNotIn("uncaught_exception x", text)
        self.assertEqual(sum(1 for line in text.splitlines() if line.strip().startswith("uncaught_exception")), 2)

    def test_named_lines_keep_file_order(self):
        events = [event("feed_report", seq=1),
                  event("alert", code="A", state="raised", seq=2),
                  event("feed_report", seq=3),
                  event("frame_stall", code="S", state="raised", seq=4),
                  event("alert", code="B", state="raised", seq=5)]
        text = telemetry_poll.digest(make_snapshot(), [sample(1)], events)
        self.assertLess(text.index("alert A"), text.index("frame_stall"))
        self.assertLess(text.index("frame_stall"), text.index("alert B"))
        self.assertEqual(text.count("alert A"), 1)
        self.assertLess(text.index("feed_report x2"), text.index("alert A"))

    def test_no_events_prints_zero(self):
        text = telemetry_poll.digest(make_snapshot(), [sample(1)], [])
        self.assertIn("new events: 0", text)
        self.assertNotIn("feed_report", text)

    def test_cursorless_hour_digest_under_4kb(self):
        import time
        with tempfile.TemporaryDirectory() as root:
            d = os.path.join(root, "telemetry-1")
            os.mkdir(d)
            snap = make_snapshot(written=int(time.time() * 1000))
            with open(os.path.join(d, "snapshot.json"), "w") as f:
                json.dump(snap, f)
            events = []
            seq = 1
            for _ in range(912):
                events.append(event("feed_report", seq=seq)); seq += 1
            for _ in range(86):
                events.append(event("stream_report", seq=seq)); seq += 1
            events.append(event("alert", code="A", state="raised", seq=seq)); seq += 1
            events.append(event("frame_stall", code="S", state="raised", seq=seq)); seq += 1
            with open(os.path.join(d, "events.jsonl"), "w") as f:
                for e in events:
                    f.write(json.dumps(e) + "\n")
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                telemetry_poll.main([root])
            out = buf.getvalue()
            self.assertIn("feed_report x912", out)
            self.assertIn("stream_report x86", out)
            self.assertLess(len(out.encode("utf-8")), 4096)
            self.assertEqual(out.count("feed_report"), 1)


    def test_forty_entries_have_no_tail(self):
        events = [event("alert", code="CODE_%02d" % i, state="raised", seq=i+1) for i in range(40)]
        text = telemetry_poll.digest(make_snapshot(), [sample(1)], events)
        self.assertIn("alert CODE_39 raised", text)
        self.assertNotIn("... ", text)

    def test_forty_one_entries_show_one_more_tail(self):
        events = [event("alert", code="CODE_%02d" % i, state="raised", seq=i+1) for i in range(41)]
        text = telemetry_poll.digest(make_snapshot(), [sample(1)], events)
        self.assertIn("alert CODE_39 raised", text)
        self.assertIn("... 1 more", text)
        self.assertNotIn("CODE_40", text)

    def test_hundred_entries_tail_counts_the_rest(self):
        events = [event("alert", code="CODE_%03d" % i, state="raised", seq=i+1) for i in range(100)]
        text = telemetry_poll.digest(make_snapshot(), [sample(1)], events)
        self.assertIn("... 60 more", text)
        self.assertNotIn("CODE_40", text)

    def test_capped_digest_under_4kb_with_a_thousand_alerts(self):
        events = [event("alert", code="CODE_%04d" % i, state="raised", seq=i+1) for i in range(1000)]
        text = telemetry_poll.digest(make_snapshot(), [sample(1)], events)
        self.assertIn("... 960 more", text)
        self.assertLess(len(text.encode("utf-8")), 4096)

if __name__ == "__main__":
    unittest.main()
