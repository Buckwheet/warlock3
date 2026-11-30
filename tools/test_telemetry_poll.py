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


if __name__ == "__main__":
    unittest.main()
