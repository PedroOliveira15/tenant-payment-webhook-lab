"""Synthetic evidence for the offline verifier. No server or Docker daemon is needed."""

import io
import json
import sys
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch

if __package__:
    from . import check_benchmark as check
else:
    import check_benchmark as check


def trial(pair, version, mode):
    rows = []
    base = (1, 1_000, 8_001, 9_000)[pair - 1] + (20 if version == "B" else 0)
    for shop, lanes in enumerate((8, 4)):
        for index in range(64 * lanes):
            # Every block of 64 alpha payments selects the same diagonal of eight IDs.
            selected = not shop and index % 64 in (0, 9, 18, 27, 36, 45, 54, 63)
            extra = (60_000 if mode == "delayed" else 1_000) if selected else 0
            start = (index // lanes) * 80_000 + index % lanes
            end = start + base + index + 1 + extra
            rows.append([shop, index + 1, index % 2, start, end, 200, "APPLIED", 1, 1, 1])
    last = max(row[4] for row in rows)
    samples = [[stamp, 0, 0] for stamp in range(0, last, 10_000)] + [[last + 1_000, 0, 0]]
    samples[1:4] = [[10_000, 2, 1], [20_000, 5, 0], [30_000, 3, 3]]
    return {"pair": pair, "version": version, "mode": mode, "rows": rows, "samples": samples}


class BenchmarkTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        normal, delayed = ("normal", "delayed"), ("delayed", "normal")
        schedule = [(1, "AB", normal), (2, "BA", delayed), (3, "AB", delayed), (4, "BA", normal)]
        cls.runs = [trial(p, v, m) for p, versions, modes in schedule for v in versions for m in modes]
        cls.data = {"schema": 1, "baseline": check.BASELINE, "candidate": check.CANDIDATE, "runs": cls.runs}
        cls.report = check.verify(cls.data)

    def replace_run(self, index=0, **updates):
        runs = self.runs.copy()
        runs[index] = {**runs[index], **updates}
        return {**self.data, "runs": runs}

    def change_cell(self, row, column, value, index=0):
        rows = self.runs[index]["rows"].copy()
        rows[row] = rows[row].copy()
        rows[row][column] = value
        return self.replace_run(index, rows=rows)

    def test_nearest_rank_per_segment_including_control_exclusions(self):
        first, delayed = self.report["runs"][:2]
        self.assertEqual(first["requests"], 768)
        self.assertEqual(first["alpha"], {"count": 512, "p95Us": 1312, "p99Us": 1468})
        self.assertEqual(first["alphaFast"], {"count": 448, "p95Us": 488, "p99Us": 508})
        self.assertEqual(first["beta"], {"count": 256, "p95Us": 245, "p99Us": 255})
        self.assertEqual(delayed["alphaFast"], first["alphaFast"])
        self.assertEqual(delayed["alpha"]["p95Us"], 60312)

    def test_snapshots_are_counts_not_wait_durations(self):
        first = self.report["runs"][0]
        self.assertEqual((first["sampleCount"], first["lockSamples"], first["tenantSamples"]),
                         (506, 3, 2))
        self.assertEqual((first["peakLockWaiters"], first["peakTenantWaiters"]), (5, 3))
        self.assertEqual(first["lockFraction"], round(3 / 506, 6))
        self.assertEqual(first["tenantFraction"], round(2 / 506, 6))

    def test_medians_of_run_statistics_keep_fractional_microseconds(self):
        first, second, third, fourth = self.report["medians"]
        self.assertEqual(first["alphaFast"]["p95Us"], 487 + 4500.5)
        self.assertEqual(second["alphaFast"]["p95Us"], 487 + 4520.5)
        self.assertEqual(third["alpha"]["p99Us"], 60_467 + 4500.5)
        self.assertEqual(fourth["alpha"]["p99Us"], 60_467 + 4520.5)
        # The denominator starts at t=0 and ends at the latest response across both tenants.
        self.assertEqual(self.report["runs"][0]["durationUs"], 5_041_520)
        rates = [768_000_000 / (5_041_519 + n) for n in (1_000, 8_001)]
        self.assertEqual(first["rps"], round(sum(rates) / 2, 3))

    def test_throughput_uses_whichever_tenant_finishes_last(self):
        data = self.change_cell(-1, 4, 5_042_000)  # beta's last response, before the final snapshot
        run = check.verify(data)["runs"][0]
        self.assertEqual(run["durationUs"], 5_042_000)
        self.assertEqual(run["rps"], round(768_000_000 / 5_042_000, 3))

    def test_out_of_order_output_rows_have_identical_summary(self):
        data = self.replace_run(rows=list(reversed(self.runs[0]["rows"])))
        self.assertEqual(check.verify(data), self.report)

    def test_rejects_ambiguous_raw_json(self):
        for content in (b'{"schema":1,"schema":1}', b'{"a":{"x":1,"x":2}}', b'NaN', b'Infinity',
                        b'1e0', b'1.0', b'{} {}', b'\xff'):
            with (self.subTest(content=content),
                  patch.object(Path, "open", return_value=io.BytesIO(content)),
                  self.assertRaises(ValueError)):
                check.load("fixture")

    def test_rejects_wrong_provenance_and_extra_fields(self):
        for bad in ({"schema": True}, {"schema": 2}, {"baseline": "a" * 40},
                    {"candidate": "b" * 40}, {"candidate": check.BASELINE}, {"candidate": "B" * 40},
                    {"candidate": "b" * 39}, {"host": "extraneous"}):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                check.verify({**self.data, **bad})
        with self.assertRaises(ValueError):
            check.verify(self.replace_run(password="unexpected"))

    def test_rejects_dropped_runs_and_broken_pairing(self):
        with self.assertRaises(ValueError):
            check.verify({**self.data, "runs": self.runs[:-1]})
        for index, updates in ((0, {"pair": True}), (4, {"version": "A"}), (8, {"mode": "normal"}),
                               (12, {"version": "A"}), (15, {"mode": "normal"})):
            with self.subTest(index=index), self.assertRaises(ValueError):
                check.verify(self.replace_run(index, **updates))

    def test_rejects_duplicate_missing_and_misrouted_ids(self):
        rows = self.runs[0]["rows"]
        for wrong in (rows[1:], rows + [rows[0]], [rows[0]] + rows[:-1], [rows[0][:9]] + rows[1:]):
            with self.assertRaises(ValueError):
                check.verify(self.replace_run(rows=wrong))
        for column, value in ((0, 2), (1, 0), (1, 513), (2, 1), (2, False), (3, 0.0)):
            with self.subTest(column=column, value=value), self.assertRaises(ValueError):
                check.verify(self.change_cell(0, column, value))

    def test_rejects_reversed_timestamps_and_lane_overlap_in_each_tenant(self):
        for row, column, value in ((0, 3, -1), (0, 4, 0), (8, 3, 100), (516, 3, 1)):
            with self.subTest(row=row), self.assertRaises(ValueError):
                check.verify(self.change_cell(row, column, value))

    def test_rejects_missing_delay_on_rotating_lane(self):
        start = self.runs[1]["rows"][9][3]
        with self.assertRaisesRegex(ValueError, "missing 60 ms delay"):
            check.verify(self.change_cell(9, 4, start + 59_999, index=1))

    def test_rejects_http_failures_replays_and_sql_disagreements(self):
        for column, value in ((5, 409), (6, "DUPLICATE_EVENT"), (7, True), (7, 0), (8, 0), (9, 2)):
            with self.subTest(column=column), self.assertRaises(ValueError):
                check.verify(self.change_cell(0, column, value))

    def test_rejects_invalid_lock_snapshots(self):
        for bad in ([], [[1, 1]], [[-1, 0, 0]], [[1, 0, 0], [1, 0, 0]], [[2, 0, 0], [1, 0, 0]],
                    [[0, 2, 3]], [[0, 13, 1]], [[0, True, 1]], [[0, 2, -1]], [[8_000_000, 0, 0]]):
            with self.subTest(samples=bad), self.assertRaises(ValueError):
                check.verify(self.replace_run(samples=bad))

    def test_rejects_partial_snapshot_windows(self):
        samples = self.runs[0]["samples"]
        for partial in (samples[:-1], samples[400:], [samples[0], samples[-1]], samples[:1]):
            with self.subTest(count=len(partial)), self.assertRaisesRegex(ValueError, "span the run"):
                check.verify(self.replace_run(samples=partial))

    def test_cli_writes_a_reproducible_utf8_summary(self):
        raw = io.BytesIO(json.dumps(self.data).encode("utf-8"))
        with (patch.object(sys, "argv", ["check", "raw.json", "--summary", "derived.json"]),
              patch.object(Path, "open", return_value=raw),
              patch.object(Path, "write_text") as write,
              redirect_stdout(io.StringIO()) as lines):
            check.main()
        write.assert_called_once_with(json.dumps(self.report, indent=2) + "\n",
                                      encoding="utf-8", newline="\n")
        self.assertEqual(lines.getvalue().count("PASS |"), 4)


if __name__ == "__main__":
    unittest.main()
