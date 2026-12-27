"""Check the offline chart using only generated measurements and standard XML parsing."""

import io
import json
import unittest
import xml.etree.ElementTree as ET
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from tempfile import TemporaryDirectory

if __package__:
    from . import plot_benchmark as chart
    from .test_benchmark import trial
else:
    import plot_benchmark as chart
    from test_benchmark import trial


def evidence():
    return {"schema": 1, "baseline": chart.check_benchmark.BASELINE, "candidate": chart.check_benchmark.CANDIDATE,
            "runs": [trial(*key) for key in chart.check_benchmark.ORDER]}


def constant_latency(normal, delayed):
    data = evidence()
    for run in data["runs"]:
        us = normal if run["mode"] == "normal" else delayed
        for row in run["rows"]:
            row[3], row[4] = (row[1] - 1) * us, row[1] * us
        end = max(row[4] for row in run["rows"])
        run["samples"] = [[0, 0, 0], [end // 2, 0, 0], [end, 0, 0]]
    return ET.fromstring(chart.render(data))


def group(svg, name):
    return svg.find(f".//{{*}}g[@id='{name}']")


class PlotBenchmarkTest(unittest.TestCase):
    def test_uses_pair_order_and_the_median_of_four_independent_payment_p95s(self):
        # This fixture has B slower than A. The chart must retain the original order.
        svg = ET.fromstring(chart.render(evidence()))
        for mode in ("normal", "delayed"):
            panel = group(svg, mode)
            values = [node.text for node in panel.findall("{*}text") if node.get("font-size") == "18"]
            self.assertEqual(values, ["0.488", "0.508", "1.487", "1.507", "8.488", "8.508",
                                      "9.487", "9.507", "4.9875", "5.0075"])
            dots = panel.findall("{*}circle")
            self.assertEqual(len(dots), 8)
            for a, b in zip(dots[::2], dots[1::2]):
                self.assertLess(float(a.get("cx")), float(b.get("cx")))

    def test_exact_ties_remain_distinct_on_separate_zero_based_scales(self):
        svg = constant_latency(1, 60_000)
        for mode, end in (("normal", "0.004"), ("delayed", "80")):
            panel = group(svg, mode)
            ticks = [t.text for t in panel.findall("{*}text") if t.get("text-anchor") == "middle"]
            self.assertEqual((ticks[0], ticks[-1]), ("0", end))
            dots = panel.findall("{*}circle")
            self.assertEqual(len({dot.get("cx") for dot in dots}), 1)
            for a, b in zip(dots, dots[1:]):
                self.assertGreater(float(b.get("cy")) - float(a.get("cy")), 2 * float(a.get("r")))
            markers = [p.get("d") for p in panel.findall("{*}path") if p.get("fill")]
            self.assertEqual(len(set(markers)), 2)

    def test_long_intervals_fit_the_scale_and_numeric_columns(self):
        svg = constant_latency(10**14, 10**14)
        for dot in svg.findall(".//{*}circle"):
            self.assertTrue(chart.LEFT <= float(dot.get("cx")) <= chart.RIGHT)
        for t in group(svg, "normal").findall("{*}text"):
            if t.get("font-size") == "18":
                self.assertLessEqual(len(t.text), 10)
                self.assertEqual(float(t.text), 10**11)

    def test_invalid_evidence_cannot_supply_chart_labels_or_hide_a_missing_effect(self):
        data = evidence()
        with self.assertRaises(ValueError):
            chart.render({**data, "candidate": "<title>unverified</title>"})
        data["runs"][0]["rows"][0][-1] = 0
        with self.assertRaises(ValueError):
            chart.render(data)

    def test_cli_checks_the_exact_bytes_and_detects_an_edited_chart(self):
        with TemporaryDirectory() as folder, redirect_stdout(io.StringIO()), redirect_stderr(io.StringIO()):
            raw, target = Path(folder) / "data.json", Path(folder) / "plot.svg"
            raw.write_text(json.dumps(evidence()), encoding="utf-8")
            chart.main([str(raw), "--output", str(target)])
            chart.main([str(raw), "--check", str(target)])
            target.write_bytes(target.read_bytes() + b"\n")
            with self.assertRaises(SystemExit) as error:
                chart.main([str(raw), "--check", str(target)])
            self.assertEqual(error.exception.code, 1)

    def test_cli_protects_the_measurements_even_if_named_like_a_chart(self):
        with TemporaryDirectory() as folder, redirect_stderr(io.StringIO()):
            raw = Path(folder) / "source.svg"
            body = json.dumps(evidence()).encode("utf-8")
            raw.write_bytes(body)
            with self.assertRaises(SystemExit):
                chart.main([str(raw), "--output", str(raw)])
            self.assertEqual(raw.read_bytes(), body)


if __name__ == "__main__":
    unittest.main()
