"""Reproducible PostgreSQL outbox experiment using session-private temporary tables."""

from __future__ import annotations

import argparse
import math
import os
import platform
from datetime import UTC, datetime
from time import perf_counter_ns
from urllib.parse import urlsplit

import psycopg
from psycopg import sql


_TABLES = ("bench_before", "bench_after")
_WARMUPS = 10
_BATCH = 250
_INSERT = """
    INSERT INTO {table} (id, topic, aggregate_id, payload_json, published_at, attempts, created_at, next_attempt_at)
    SELECT n, CASE WHEN mod(n, 10) = 0 THEN 'platform_event.v1' ELSE 'run_event' END,
           'run_' || lpad(n::text, 32, '0'),
           json_build_object('type', 'synthetic', 'sample', repeat('x', 160)),
           CASE WHEN mod(n, 5000) <> 0 THEN timestamp '2026-12-30' END,
           1, timestamp '2026-12-30',
           CASE WHEN mod(n, 10000) = 0 THEN timestamp '2026-12-31 00:03'
                WHEN mod(n, 5000) = 0 THEN timestamp '2026-12-31 00:01' END
    FROM generate_series(1, 100000) n
"""
_CLAIM = """
    SELECT * FROM {table}
    WHERE topic = 'platform_event.v1' AND published_at IS NULL AND next_attempt_at <= %s
    ORDER BY next_attempt_at, id
    LIMIT 1 FOR UPDATE SKIP LOCKED
"""
_WRITE = """
    INSERT INTO {table} (id, topic, aggregate_id, payload_json, published_at, attempts, created_at, next_attempt_at)
    SELECT n, 'platform_event.v1', 'run_' || lpad(n::text, 32, '0'),
           json_build_object('type', 'synthetic', 'sample', repeat('x', 160)),
           NULL, 0, timestamp '2026-12-31', timestamp '2026-12-31'
    FROM generate_series(%s, %s) n
"""


def _isolated_dsn(value: str) -> str:
    try:
        url = urlsplit(value)
        if (
            url.scheme in {"postgresql", "postgresql+psycopg", "postgresql+psycopg2"}
            and url.hostname == "127.0.0.1"
            and url.port
            and url.path in {"/supermew_ci", "/storeagent_test"}
            and not url.query
            and not url.fragment
        ):
            return url._replace(scheme="postgresql").geturl()
    except ValueError:
        pass
    raise ValueError(
        "TEST_PLATFORM_DATABASE_URL must name a dedicated loopback test database"
    )


def _query(statement: str, name: str) -> sql.Composed:
    return sql.SQL(statement).format(table=sql.Identifier("pg_temp", name))


def _prepare(db: psycopg.Connection) -> None:
    for name in _TABLES:
        db.execute(
            sql.SQL(
                """CREATE TEMPORARY TABLE {} (
                    id integer PRIMARY KEY, topic varchar(128) NOT NULL,
                    aggregate_id varchar(128) NOT NULL, payload_json json NOT NULL,
                    published_at timestamp, attempts integer NOT NULL,
                    created_at timestamp NOT NULL, next_attempt_at timestamp
                ) ON COMMIT DROP"""
            ).format(sql.Identifier(name))
        )
        db.execute(_query(_INSERT, name))
        db.execute(_query("CREATE INDEX ON {table}(topic)", name))
        db.execute(_query("CREATE INDEX ON {table}(aggregate_id)", name))
    db.execute(
        _query(
            "CREATE INDEX bench_due ON {table}(topic, next_attempt_at, id) "
            "WHERE published_at IS NULL AND next_attempt_at IS NOT NULL",
            _TABLES[1],
        )
    )
    for name in _TABLES:
        db.execute(_query("ANALYZE {table}", name))


def _measure(
    db: psycopg.Connection,
    samples: int,
    *,
    cutoff: datetime | None,
    expected_id: int | None,
) -> tuple[list[float], list[float]]:
    timings: tuple[list[float], list[float]] = ([], [])
    statements = [
        _query(_WRITE if cutoff is None else _CLAIM, name) for name in _TABLES
    ]
    for i in range(samples + _WARMUPS):
        start_id = 100001 + i * _BATCH
        args = (cutoff,) if cutoff else (start_id, start_id + _BATCH - 1)
        for index in (0, 1) if i % 2 == 0 else (1, 0):
            start = perf_counter_ns()
            result = db.execute(statements[index], args)
            row = result.fetchone() if cutoff else None
            elapsed_us = (perf_counter_ns() - start) / 1000
            if (row[0] if row else None) != expected_id:
                raise RuntimeError("the two plans must return the same expected row")
            if cutoff is None and result.rowcount != _BATCH:
                raise RuntimeError("incomplete write sample")
            if i >= _WARMUPS:
                timings[index].append(elapsed_us)
    return timings


def _percentile(timings: list[float], fraction: float) -> float:
    return sorted(timings)[math.ceil(fraction * len(timings)) - 1]


def _report(db: psycopg.Connection, samples: int) -> str:
    db.execute("SET LOCAL statement_timeout = '20s'")
    db.execute("SET LOCAL temp_buffers = '128MB'")
    version = db.execute("SHOW server_version").fetchone()[0]
    _prepare(db)
    size_before = db.execute("SELECT pg_relation_size('pg_temp.bench_due')").fetchone()[
        0
    ]
    report = [
        "PostgreSQL 事务 Outbox 部分索引对照实验",
        f"UTC {datetime.now(UTC).isoformat(timespec='seconds')}",
        f"PostgreSQL {version}    Python {platform.python_version()} ({platform.system()})    psycopg {psycopg.__version__}",
        "每表 100000 行，包含 90000 条已投递 Run Event、9980 条已投递平台事件、10 条可投递和 10 条租约中记录。",
        "两组均有主键、topic 与 aggregate_id 单列索引。after 额外使用 (topic, next_attempt_at, id) 部分索引。",
        "谓词为 published_at IS NULL AND next_attempt_at IS NOT NULL。",
        f"每组预热 {_WARMUPS} 次，采集 {samples} 次，交替执行顺序。分位数按最近秩计算，原始采样单位为微秒。",
        "单连接回环测试，同一事务，客户端计时含往返与取数。临时表使用 128 MB temp_buffers，关闭自动预编译。",
        "读操作仅测带锁领取 SELECT，不含应用层、数据库提交、跨事务锁竞争或消息投递。",
        f"写操作每批追加 {_BATCH} 条待投递事件，临时表不含生产 WAL、刷盘和复制成本。",
        f"读测试时部分索引占用 {size_before} 字节。",
    ]
    for scenario, minute, expected in (
        ("empty", 0, None),
        ("due", 2, 5000),
        ("insert", None, None),
    ):
        cutoff = None if minute is None else datetime(2026, 12, 31, 0, minute)
        timings = _measure(db, samples, cutoff=cutoff, expected_id=expected)
        report.append(f"\n[{scenario}]")
        for label, name, values in zip(
            ("before", "after"), _TABLES, timings, strict=True
        ):
            report.append(
                f"{label}  P50={_percentile(values, 0.50):.3f} us  P95={_percentile(values, 0.95):.3f} us"
            )
            report.append("samples_us " + " ".join(f"{v:.3f}" for v in values))
            if cutoff:
                explain = _query("EXPLAIN (ANALYZE, BUFFERS) " + _CLAIM, name)
                report.extend(r[0] for r in db.execute(explain, (cutoff,)))
    size_after = db.execute("SELECT pg_relation_size('pg_temp.bench_due')").fetchone()[
        0
    ]
    report.append(
        f"\n写入 {(_WARMUPS + samples) * _BATCH} 条待投递事件后部分索引占用 {size_after} 字节。"
    )
    return "\n".join(report)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--run",
        required=True,
        action="store_true",
        help="run on the explicit test fixture",
    )
    parser.add_argument("--samples", type=int, default=100)
    args = parser.parse_args()
    if not 20 <= args.samples <= 1000:
        parser.error("--samples must be between 20 and 1000")
    try:
        dsn = _isolated_dsn(os.environ.get("TEST_PLATFORM_DATABASE_URL", ""))
    except ValueError as exc:
        parser.error(str(exc))
    try:
        with psycopg.connect(
            dsn, hostaddr="127.0.0.1", connect_timeout=4, prepare_threshold=None
        ) as db:
            report = _report(db, args.samples)
    except psycopg.Error as exc:
        parser.error(f"PostgreSQL test fixture failed ({type(exc).__name__})")
    print(report)


if __name__ == "__main__":
    main()
