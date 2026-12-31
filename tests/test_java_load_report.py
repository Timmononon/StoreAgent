"""The interview report must not silently mix warmups, failed samples or different rounds."""

import csv
import gzip
import json
import shutil
from pathlib import Path

import pytest

from scripts.summarize_java_load import collect


def _round(folder: Path, *, success: bool = True, p95: float = 29) -> None:
    data = {
        "rows": 900,
        "days": 30,
        "vus": 2,
        "warmup_seconds": 8,
        "seconds": 10,
        "http": {
            "requests": 3,
            "valid_rate": 1,
            "failed_rate": 0,
            "qps": 0.3,
            "p50_ms": 20,
            "p95_ms": p95,
            "p99_ms": 29.8,
            "max_ms": 30,
        },
        "jvm": {
            "avg_cpu_cores": 1,
            "cpu_ms": 3,
            "max_heap_mib": 384,
            "peak_committed_mib": 192,
            "peak_used_mib": 110,
            "peak_platform_threads": 50,
            "collections": 1,
            "gc_pause_ms": 3,
            "longest_pause_ms": 3,
            "pinned_10ms": 0,
            "monitor_enter_10ms": 0,
            "usage": {"hit": 2, "aggregates": 1},
        },
        "ignored": "never-export-raw-data",
    }
    (folder / "round-1.json").write_text(json.dumps(data), encoding="utf-8")
    with gzip.open(folder / "round-1.csv.gz", "wt", encoding="utf-8", newline="") as f:
        writer = csv.writer(f)
        writer.writerow(["metric_name", "status", "metric_value"])
        for value in [30, 10, 20]:
            writer.writerows(
                [
                    ["http_reqs", "200", 1],
                    ["http_req_failed", "200", 0],
                    ["checks", "", int(success)],
                    ["http_req_duration", "200", value],
                ]
            )


def test_checks_raw_latencies_but_never_includes_warmup_or_unlisted_fields(tmp_path):
    _round(tmp_path)
    (tmp_path / "warmup.json").write_text("{}", encoding="utf-8")
    [row] = collect("fixture", tmp_path, 1)
    assert row["requests"] == 3
    assert row["gc_ms_per_1k"] == 1000
    assert row["cpu_ms_per_request"] == 1
    assert row["hit"] == 2 and row["rejected"] == ""
    assert "never-export" not in str(row)


def test_stale_files_failed_checks_and_summary_drift_stop_the_export(tmp_path):
    _round(tmp_path, success=False)
    with pytest.raises(ValueError, match="Failed checks"):
        collect("fixture", tmp_path, 1)
    _round(tmp_path, p95=10)
    with pytest.raises(ValueError, match="P95 mismatch"):
        collect("fixture", tmp_path, 1)
    (tmp_path / "round-3.json").write_text("{}", encoding="utf-8")
    with pytest.raises(ValueError, match="Expected 1"):
        collect("fixture", tmp_path, 1)


def test_different_load_sizes_cannot_be_combined_as_one_case(tmp_path):
    _round(tmp_path)
    data = json.loads((tmp_path / "round-1.json").read_text(encoding="utf-8"))
    data["owners"] = 4
    (tmp_path / "round-2.json").write_text(json.dumps(data), encoding="utf-8")
    shutil.copyfile(tmp_path / "round-1.csv.gz", tmp_path / "round-2.csv.gz")
    with pytest.raises(ValueError, match="Inconsistent settings"):
        collect("fixture", tmp_path, 2)
