"""Compare the p95 of independent payment requests across four verified pairs."""

import argparse
from html import escape
from pathlib import Path

if __package__:
    from . import check_benchmark
else:
    import check_benchmark


INK, MUTED, GRID = "#102f42", "#405c70", "#d5e1e8"
COLORS = {"A": "#594392", "B": "#00675f"}
LEFT, RIGHT = 162, 758
COLUMNS = {"A": 929, "B": 1084}


def milliseconds(us):
    """Keep half-microseconds in medians and bound the width of very large labels."""
    value = us / 1_000
    return f"{value:.3e}" if value >= 100_000 else f"{value:.4f}".rstrip("0").rstrip(".")


def tick_step(peak):
    """Fit four equal intervals. Use integer microseconds even for sub-ms fixtures."""
    unit = 1
    while 4 * 10 * unit < peak:
        unit *= 10
    return next(n * unit for n in (1, 2, 3, 4, 5, 6, 8, 10) if 4 * n * unit >= peak)


def render(document):
    report = check_benchmark.verify(document)
    runs = {(r["mode"], r["pair"], r["version"]): r["alphaFast"]["p95Us"] for r in report["runs"]}
    medians = {(g["mode"], g["version"]): g["alphaFast"]["p95Us"] for g in report["medians"]}
    parts = [
        '<svg xmlns="http://www.w3.org/2000/svg" width="1120" height="782" viewBox="0 0 1120 782" '
        'role="img" aria-labelledby="title description">',
        '<title id="title">How long do independent payments wait?</title>',
        '<desc id="description">HTTP p95 in milliseconds for the same 448 payments per run. '
        'A serializes confirmations by merchant. B serializes by payment. '
        f'With delays the median p95 was {milliseconds(medians["delayed", "A"])} for A '
        f'and {milliseconds(medians["delayed", "B"])} for B. '
        f'In the control it was {milliseconds(medians["normal", "A"])} for A '
        f'and {milliseconds(medians["normal", "B"])} for B.</desc>',
        '<rect width="1120" height="782" fill="#fff"/>',
        '<g font-family="Segoe UI, DejaVu Sans, sans-serif">',
    ]

    def text(x, y, label, size=17, color=INK, weight=400, align="start"):
        parts.append(f'<text x="{x:g}" y="{y:g}" fill="{color}" text-anchor="{align}" '
                     f'font-size="{size}" font-weight="{weight}">{escape(label)}</text>')

    def line(x1, y1, x2, y2, color=GRID, width=1):
        parts.append(f'<path d="M{x1:.2f} {y1} L{x2:.2f} {y2}" stroke="{color}" stroke-width="{width}"/>')

    def panel(mode, top, title, note):
        groups = [(f"Pair {p}", [runs[mode, p, v] for v in "AB"]) for p in range(1, 5)]
        step = tick_step(max(max(values) for _, values in groups))
        groups.append(("Median", [medians[mode, v] for v in "AB"]))

        parts.append(f'<g id="{mode}">')
        text(36, top, title, 21, INK, 700)
        text(231, top, note, 16, MUTED)
        for version in "AB":
            text(COLUMNS[version], top, f"{version} (ms)", 17, COLORS[version], 700, "end")
        parts.append(f'<rect x="28" y="{top + 163}" width="1064" height="44" rx="5" fill="#edf4f6"/>')
        for tick in range(5):
            x = LEFT + tick * (RIGHT - LEFT) / 4
            line(x, top + 18, x, top + 207)
            text(x, top + 230, milliseconds(tick * step), 15, MUTED, align="middle")

        for index, (label, values) in enumerate(groups):
            median = label == "Median"
            y = top + (185 if median else 35 + index * 35)
            weight = 700 if median else 500
            text(36, y + 6, label, 17, INK if median else MUTED, weight)
            positions = [LEFT + (RIGHT - LEFT) * v / (4 * step) for v in values]
            line(positions[0], y - 7, positions[1], y + 7, "#8599a5", 2)
            # A stays above B even when both times map to the same pixel.
            for version, us, x, cy in zip("AB", values, positions, [y - 7, y + 7]):
                color = COLORS[version]
                if median:
                    parts.append(f'<path d="M{x:.2f} {cy - 6} l6 6 -6 6 -6 -6 Z" fill="{color}"/>')
                else:
                    parts.append(f'<circle cx="{x:.2f}" cy="{cy}" r="5.5" fill="{color}"/>')
                text(COLUMNS[version], y + 6, milliseconds(us), 18, color, weight, "end")
        parts.append("</g>")

    text(36, 46, "How long do independent payments wait?", 31, INK, 700)
    text(36, 80, "HTTP response time for the same 448 payments from one merchant in every run.", 19, MUTED)
    text(36, 121, "A   /   Merchant-level lock", 18, COLORS["A"], 700)
    text(343, 121, "B   /   Payment-level lock", 18, COLORS["B"], 700)
    text(1084, 121, "p95 in milliseconds", 18, MUTED, 600, "end")
    line(36, 141, 1084, 141)
    panel("delayed", 178, "Delayed traffic", "64 other payments at this merchant each get a 60 ms delay.")
    line(36, 435, 1084, 435)
    panel("normal", 472, "Control", "No added delay. The same 64 IDs remain outside the chart.")
    line(36, 724, 1084, 724)
    text(36, 748, "Each dot is one run’s p95. Diamonds show the median of four p95s. "
         "A appears above B in each row.", 16, MUTED)
    text(36, 771, "Each panel has its own scale starting at zero. "
         "Local benchmark with two Java instances and PostgreSQL.", 16, MUTED)
    return "\n".join(parts + ["</g>", "</svg>"]) + "\n"


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("evidence", type=Path)
    target = parser.add_mutually_exclusive_group(required=True)
    target.add_argument("--output", type=Path)
    target.add_argument("--check", type=Path)
    args = parser.parse_args(argv)
    try:
        svg = render(check_benchmark.load(args.evidence)).encode("utf-8")
        if args.check:
            with args.check.open("rb") as source:
                if source.read(len(svg) + 1) != svg:
                    raise ValueError("chart differs from verified payment timings")
            print("PASS | Payment latency chart matches all 16 runs")
        else:
            if args.output.suffix != ".svg" or (args.output.exists() and args.output.samefile(args.evidence)):
                raise ValueError("use a separate .svg output file")
            args.output.write_bytes(svg)
    except (OSError, ValueError, RecursionError) as exc:
        parser.exit(1, f"Cannot plot benchmark: {exc}\n")


if __name__ == "__main__":
    main()
