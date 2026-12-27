"""Reconcile a paired payment benchmark and recompute its summary with the standard library."""

import argparse
import json
from pathlib import Path
from statistics import median

BASELINE = "c910e7483ee5225b98e6c6f2b2f36b8430e8ed79"
CANDIDATE = "7d81d40cb533a04c43a07f8cd0951331eea7c5f1"
LANES = (8, 4)
DEPTH = 64
REQUESTS = sum(LANES) * DEPTH
DELAY_US = 60_000
ORDER = tuple(
    (pair, version, mode)
    for pair in range(1, 5)
    for version in ("AB" if pair % 2 else "BA")
    for mode in (("normal", "delayed") if pair in (1, 4) else ("delayed", "normal"))
)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def _object(pairs):
    result = dict(pairs)
    require(len(result) == len(pairs), "duplicate JSON key")
    return result


def _integer(token):
    require(len(token) <= 19 and token.isdecimal(), "expected a nonnegative integer")
    return int(token)


def load(path):
    """Accept one UTF-8 document containing only integer measurements."""
    limit = 32 * 1024 * 1024
    with Path(path).open("rb") as source:
        raw = source.read(limit + 1)
    require(len(raw) <= limit, "benchmark exceeds 32 MiB")
    return json.loads(raw.decode("utf-8"), object_pairs_hook=_object,
                      parse_constant=_integer, parse_int=_integer, parse_float=_integer)


def _fields(value, expected, where):
    require(isinstance(value, dict) and value.keys() == set(expected.split()),
            f"{where}: unexpected fields")


def _natural(value):
    # bool is an int subclass in Python but cannot identify a node or a payment.
    return type(value) is int and 0 <= value <= 2**63 - 1


def _latencies(values):
    """Nearest rank. Sort the original microseconds before selecting the order statistics."""
    times = sorted(values)
    n = len(times)
    return {"count": n, "p95Us": times[(95 * n - 1) // 100], "p99Us": times[(99 * n - 1) // 100]}


def _traffic(rows, mode):
    require(isinstance(rows, list) and len(rows) == REQUESTS, f"expected {REQUESTS} HTTP responses")
    timings = {}
    for pos, row in enumerate(rows, 1):
        where = f"row {pos}"
        require(isinstance(row, list) and len(row) == 10, f"{where}: invalid HTTP record")
        shop, payment, node, start, end, http, status, receipts, paid, activations = row
        require(all(_natural(v) for v in row[:6] + row[7:]), f"{where}: invalid integer")
        require(shop < len(LANES) and 1 <= payment <= DEPTH * LANES[shop], f"{where}: unexpected payment")
        require((shop, payment) not in timings, f"{where}: duplicate tenant/payment")
        lane = (payment - 1) % LANES[shop]
        require(node == lane % 2, f"{where}: payment routed to wrong JVM")
        require(start < end, f"{where}: invalid start or finish")
        require((http, status) == (200, "APPLIED"), f"{where}: unexpected webhook response")
        require((receipts, paid, activations) == (1, 1, 1), f"{where}: effect mismatch")
        timings[shop, payment] = (start, end)

    # Unique keys, valid ranges and a full row count imply that every scheduled ID is present.
    # Responses need not be written to disk in send order.
    alpha, fast, beta = [], [], []
    for (shop, payment), (start, end) in timings.items():
        lanes = LANES[shop]
        if payment > lanes:
            require(timings[shop, payment - lanes][1] <= start,
                    f"overlap in shop {shop} before ID {payment}")
        elapsed = end - start
        if shop == 1:
            beta.append(elapsed)
            continue
        alpha.append(elapsed)
        tick, lane = divmod(payment - 1, lanes)
        # Use exactly the same 448 unselected IDs in both modes, even if some are slow.
        if lane != tick % lanes:
            fast.append(elapsed)
        elif mode == "delayed":
            require(elapsed >= DELAY_US, f"ID {payment}: missing 60 ms delay")

    duration = max(end for _, end in timings.values())
    return {"requests": REQUESTS, "durationUs": duration, "rps": REQUESTS * 1_000_000 / duration,
            "alpha": _latencies(alpha), "alphaFast": _latencies(fast), "beta": _latencies(beta)}


def _contention(samples, duration):
    """Count actual snapshots. A wait between snapshots may be invisible."""
    require(isinstance(samples, list) and samples, "missing lock samples")
    previous = -1
    locks = tenants = peak_locks = peak_tenants = 0
    for pos, row in enumerate(samples, 1):
        require(isinstance(row, list) and len(row) == 3 and all(map(_natural, row)),
                f"sample {pos}: invalid measurement")
        stamp, waiting, tenant = row
        require(stamp > previous, f"sample {pos}: timestamps must increase")
        require(tenant <= waiting <= sum(LANES), f"sample {pos}: impossible waiter count")
        locks += waiting > 0
        tenants += tenant > 0
        peak_locks = max(peak_locks, waiting)
        peak_tenants = max(peak_tenants, tenant)
        previous = stamp
    n = len(samples)
    # Include the initial and final snapshots. The scheduler need not deliver a fixed sampling rate.
    require(n >= 3 and 2 * samples[0][0] <= duration and samples[1][0] < duration <= samples[-1][0],
            "snapshots must span the run, including an intermediate observation")
    return {"sampleCount": n, "lockSamples": locks, "tenantSamples": tenants,
            "lockFraction": locks / n, "tenantFraction": tenants / n,
            "peakLockWaiters": peak_locks, "peakTenantWaiters": peak_tenants}


def _run(run, expected):
    _fields(run, "pair version mode rows samples", "run")
    pair, version, mode = expected
    require(_natural(run["pair"]) and (run["pair"], run["version"], run["mode"]) == expected,
            f"expected pair {pair}, version {version}, mode {mode}")
    traffic = _traffic(run["rows"], mode)
    return {"pair": pair, "version": version, "mode": mode,
            **traffic, **_contention(run["samples"], traffic["durationUs"])}


def _median(values):
    value = median(values)
    return int(value) if value == int(value) else value


def _median_run(runs, mode, version):
    group = [run for run in runs if run["mode"] == mode and run["version"] == version]
    result = {"version": version, "mode": mode}
    for key, value in group[0].items():
        if key in ("pair", "version", "mode"):
            continue
        if isinstance(value, dict):
            result[key] = {k: _median(row[key][k] for row in group) for k in value}
        else:
            result[key] = _median(row[key] for row in group)
    return result


def verify(data):
    """Validate the complete design before aggregating any timings. Never pool paired runs."""
    _fields(data, "schema baseline candidate runs", "benchmark")
    require(type(data["schema"]) is int and data["schema"] == 1, "expected schema 1")
    require(data["baseline"] == BASELINE, "unexpected baseline")
    candidate = data["candidate"]
    require(candidate == CANDIDATE, "unexpected candidate commit")
    require(isinstance(data["runs"], list) and len(data["runs"]) == len(ORDER),
            "expected four complete pairs with both workloads")
    runs = []
    for pos, (run, expected) in enumerate(zip(data["runs"], ORDER), 1):
        try:
            runs.append(_run(run, expected))
        except ValueError as exc:
            raise ValueError(f"run {pos}: {exc}") from exc
    groups = [_median_run(runs, mode, version) for mode in ("normal", "delayed") for version in "AB"]
    for result in runs + groups:
        result["rps"] = round(float(result["rps"]), 3)
        for name in ("lockFraction", "tenantFraction"):
            result[name] = round(float(result[name]), 6)
    return {"schema": 1, "baseline": BASELINE, "candidate": candidate, "runs": runs, "medians": groups}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("evidence", type=Path)
    parser.add_argument("--summary", type=Path, help="write deterministic JSON for comparison")
    args = parser.parse_args()
    try:
        result = verify(load(args.evidence))
        if args.summary:
            require(not args.summary.exists() or not args.summary.samefile(args.evidence),
                    "summary would overwrite evidence")
            args.summary.write_text(json.dumps(result, indent=2, allow_nan=False) + "\n",
                                    encoding="utf-8", newline="\n")
    except (ValueError, OSError, RecursionError) as exc:
        parser.exit(1, f"Invalid benchmark: {exc}\n")
    for row in result["medians"]:
        print(f"PASS | {row['mode']} {row['version']} | median of 4 runs | {row['rps']:.3f} req/s"
              f" | alphaFast p95/p99 {row['alphaFast']['p95Us']}/{row['alphaFast']['p99Us']} us"
              f" | tenant waits in {row['tenantFraction']:.2%} of samples")


if __name__ == "__main__":
    main()
