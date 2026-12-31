"""Cross-check k6 samples and export one allowlisted CSV row per measured JVM window."""

from __future__ import annotations

import argparse
import csv
import gzip
import json
import math
import re
import sys
from pathlib import Path


def _percentile(ordered: list[float], fraction: float) -> float:
    """k6 Trend quantiles linearly interpolate adjacent sorted observations."""
    index = fraction * (len(ordered) - 1)
    left = int(index)
    return ordered[left] + (index - left) * (ordered[math.ceil(index)] - ordered[left])


def _check_csv(path: Path, http: dict[str, float]) -> None:
    durations: list[float] = []
    counts = {"http_reqs": 0, "http_req_failed": 0, "checks": 0}
    with gzip.open(path, "rt", encoding="utf-8", newline="") as stream:
        rows = csv.reader(stream)
        header = next(rows)
        metric, value, status = map(
            header.index, ("metric_name", "metric_value", "status")
        )
        for row in rows:
            kind = row[metric]
            if kind == "http_req_duration":
                duration = float(row[value])
                if not math.isfinite(duration) or duration < 0 or row[status] != "200":
                    raise ValueError(f"Invalid HTTP observation in {path.name}")
                durations.append(duration)
            elif kind in counts:
                if float(row[value]) != (0 if kind == "http_req_failed" else 1):
                    raise ValueError(f"Failed {kind} sample in {path.name}")
                counts[kind] += 1
    total = len(durations)
    if (
        not total
        or total != http["requests"]
        or set(counts.values()) != {total}
        or http["valid_rate"] != 1
        or http["failed_rate"] != 0
    ):
        raise ValueError(f"Incomplete or failed round in {path.name}")
    durations.sort()
    for p in (50, 95, 99):
        observed = _percentile(durations, p / 100)
        if not math.isclose(observed, http[f"p{p}_ms"], abs_tol=1e-5):
            raise ValueError(f"P{p} mismatch in {path.name}")


def collect(label: str, folder: Path, rounds: int) -> list[dict[str, object]]:
    if not re.fullmatch("[A-Za-z][A-Za-z0-9_-]{0,63}", label):
        raise ValueError("Invalid case label")
    expected = {f"round-{i}" for i in range(1, rounds + 1)}
    if (
        rounds not in range(1, 11)
        or {path.stem for path in folder.glob("round-*.json")} != expected
    ):
        raise ValueError(f"Expected {rounds} completed rounds in {folder}")
    results: list[dict[str, object]] = []
    context: tuple[int, ...] | None = None
    for i in range(1, rounds + 1):
        prefix = folder / f"round-{i}"
        data = json.loads(prefix.with_suffix(".json").read_text(encoding="utf-8"))
        http, jvm = data["http"], data["jvm"]
        current = (
            data.get("owners", 1),
            data["rows"],
            data["days"],
            data["vus"],
            data["warmup_seconds"],
            data["seconds"],
            jvm["max_heap_mib"],
        )
        if context is not None and context != current:
            raise ValueError(f"Inconsistent settings in {prefix.name}")
        context = current
        _check_csv(prefix.with_suffix(".csv.gz"), http)
        usage, n = jvm["usage"], http["requests"]
        results.append(
            {
                "case": label,
                "round": i,
                "owners": data.get("owners", 1),
                **{
                    k: data[k]
                    for k in ("rows", "days", "vus", "warmup_seconds", "seconds")
                },
                "requests": n,
                "errors": 0,
                **{
                    k: round(http[k], 4)
                    for k in ("qps", "p50_ms", "p95_ms", "p99_ms", "max_ms")
                },
                "cpu_cores": round(jvm["avg_cpu_cores"], 4),
                "cpu_ms_per_request": round(jvm["cpu_ms"] / n, 5),
                "heap_max_mib": jvm["max_heap_mib"],
                "heap_committed_peak_mib": jvm["peak_committed_mib"],
                "heap_used_peak_mib": round(jvm["peak_used_mib"], 3),
                "peak_platform_threads": jvm["peak_platform_threads"],
                "gc_count": jvm["collections"],
                "gc_pause_ms": round(jvm["gc_pause_ms"], 4),
                "gc_ms_per_1k": round(jvm["gc_pause_ms"] * 1000 / n, 4),
                "gc_max_ms": round(jvm["longest_pause_ms"], 4),
                "pinned_10ms": jvm["pinned_10ms"],
                "monitor_enter_10ms": jvm["monitor_enter_10ms"],
                **{
                    k: usage.get(k, "")
                    for k in (
                        "aggregates",
                        "hit",
                        "miss",
                        "joined",
                        "rejected",
                        "timeouts",
                        "read_error",
                        "write_error",
                        "invalid",
                    )
                },
            }
        )
    return results


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--case", action="append", required=True, metavar="LABEL=PATH")
    parser.add_argument("--rounds", type=int, choices=range(1, 11), default=3)
    args = parser.parse_args()
    rows = []
    for case in args.case:
        name, path = case.split("=", 1)
        rows.extend(collect(name, Path(path), args.rounds))
    writer = csv.DictWriter(sys.stdout, fieldnames=list(rows[0]), lineterminator="\n")
    writer.writeheader()
    writer.writerows(rows)


if __name__ == "__main__":
    main()
