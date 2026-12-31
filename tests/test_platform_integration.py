"""Opt-in loopback tests. No production URL, shared schema or default RabbitMQ vhost."""

from __future__ import annotations

import asyncio
import json
import os
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from datetime import timedelta
from threading import Barrier
from urllib.parse import urlsplit
from uuid import uuid4

import aio_pika
import pytest
from alembic import command
from redis.asyncio import Redis
from sqlalchemy import create_engine, select, text, update
from sqlalchemy.engine import make_url
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import sessionmaker
from sqlalchemy.schema import CreateSchema, DropSchema

from backend.db.models import TransactionOutbox, utcnow
from backend.events.platform import PLATFORM_TOPIC
from backend.events.platform_outbox import PlatformOutbox, PlatformPublisher
from backend.events.platform_wire import EXCHANGE, DeliveryFailure, RabbitTransport
from backend.infra.database import alembic_config
from backend.rate_limits.adapters import RedisRateLimitAdapter
from backend.rate_limits.contracts import AccountLimits, RateLimitCheck
from backend.rate_limits.limiter import RateLimiter
import scripts.replay_platform_dead_letter as replay


def _test_url(name: str, schemes: set[str], resources: set[str]) -> str:
    raw = os.environ.get(name, "")
    if not raw:
        pytest.skip(f"{name} is not configured")
    parsed = urlsplit(raw)
    if (
        parsed.scheme not in schemes
        or parsed.hostname != "127.0.0.1"
        or not parsed.port
        or parsed.path not in resources
        or parsed.query
        or parsed.fragment
    ):
        pytest.fail(f"{name} must point to the isolated loopback fixture")
    return raw


def _test_database() -> str:
    return _test_url(
        "TEST_PLATFORM_DATABASE_URL",
        {"postgresql", "postgresql+psycopg", "postgresql+psycopg2"},
        {"/supermew_ci", "/storeagent_test"},
    )


@pytest.fixture
def platform_database():
    url = _test_database()
    schema = f"platform_test_{uuid4().hex}"
    root = create_engine(url, connect_args={"options": "-c statement_timeout=5000"})
    engine = root.execution_options(schema_translate_map={None: schema})
    with engine.begin() as db:
        db.execute(CreateSchema(schema))
        TransactionOutbox.__table__.create(db)
    try:
        dsn = make_url(url).update_query_dict({"options": f"-c search_path={schema}"})
        yield sessionmaker(bind=engine), dsn.render_as_string(hide_password=False)
    finally:
        with engine.begin() as db:
            TransactionOutbox.__table__.drop(db)
            db.execute(DropSchema(schema))
        root.dispose()


@pytest.fixture
def platform_sessions(platform_database):
    return platform_database[0]


def test_postgres_upgrade_recovers_an_interrupted_concurrent_index_build():
    url = _test_database()
    schema = f"platform_migration_test_{uuid4().hex}"
    root = create_engine(url)
    scoped_url = make_url(url).update_query_dict(
        {"options": f"-c search_path={schema} -c statement_timeout=15000"}
    )
    scoped = create_engine(scoped_url)
    with root.begin() as db:
        db.execute(CreateSchema(schema))
    try:
        config = alembic_config(scoped_url.render_as_string(hide_password=False))
        with scoped.begin() as db:
            assert db.scalar(text("SELECT current_schema()")) == schema
        command.upgrade(config, "0022_model_connections")
        with scoped.begin() as db:
            db.execute(
                text(
                    "INSERT INTO transaction_outbox (topic,aggregate_id,payload_json,attempts,created_at) "
                    "SELECT 'run_event','run_a','{}',0,CURRENT_TIMESTAMP FROM generate_series(1,2)"
                )
            )
            db.execute(
                text(
                    "ALTER TABLE transaction_outbox ADD COLUMN next_attempt_at timestamp"
                )
            )
        # A duplicate-key failure leaves exactly the invalid index state a
        # cancelled concurrent build leaves, without killing another session.
        validity = text(
            "SELECT indisvalid FROM pg_index "
            "WHERE indexrelid=to_regclass('ix_transaction_outbox_due')"
        )
        with scoped.connect().execution_options(isolation_level="AUTOCOMMIT") as db:
            with pytest.raises(IntegrityError):
                db.execute(
                    text(
                        "CREATE UNIQUE INDEX CONCURRENTLY ix_transaction_outbox_due "
                        "ON transaction_outbox (topic)"
                    )
                )
            assert db.scalar(validity) is False
        command.upgrade(config, "0023_platform_outbox")
        with scoped.begin() as db:
            assert db.scalar(validity) is True
            assert db.scalar(text("SELECT COUNT(*) FROM transaction_outbox")) == 2
            definition = db.scalar(
                text("SELECT pg_get_indexdef('ix_transaction_outbox_due'::regclass)")
            )
            assert "(topic, next_attempt_at, id)" in definition
            assert "published_at IS NULL" in definition
        command.downgrade(config, "0022_model_connections")
        with scoped.begin() as db:
            assert db.scalar(validity) is None
            assert db.scalar(text("SELECT COUNT(*) FROM transaction_outbox")) == 2
    finally:
        scoped.dispose()
        with root.begin() as db:
            db.execute(DropSchema(schema, cascade=True))
        root.dispose()


def _enqueue(sessions):
    event_id = f"evt_{uuid4().hex}"
    with sessions.begin() as db:
        row = TransactionOutbox(
            topic=PLATFORM_TOPIC,
            aggregate_id="run_a",
            payload_json={
                "schema_version": 1,
                "event_id": event_id,
                "type": "run.finalized",
                "tenant_id": "test",
                "account_id": 1,
                "occurred_at": "2026-12-31T08:00:00Z",
                "run_id": "run_a",
                "status": "completed",
            },
            next_attempt_at=utcnow() - timedelta(days=1),
        )
        db.add(row)
        db.flush()
        return row.id, event_id


def _expire(sessions, row_id):
    with sessions.begin() as db:
        db.execute(
            update(TransactionOutbox)
            .where(TransactionOutbox.id == row_id)
            .values(next_attempt_at=utcnow() - timedelta(days=1))
        )


def test_postgres_locker_and_two_publishers_never_share_a_live_lease(platform_sessions):
    outbox = PlatformOutbox(platform_sessions)
    row_ids = [_enqueue(platform_sessions)[0] for _ in range(3)]
    start = Barrier(2, timeout=5)

    def claim():
        start.wait()
        return outbox.claim()

    with platform_sessions.begin() as db:
        db.scalar(
            select(TransactionOutbox)
            .where(TransactionOutbox.id == row_ids[0])
            .with_for_update()
        )
        with ThreadPoolExecutor(max_workers=2) as pool:
            workers = [pool.submit(claim) for _ in range(2)]
            deliveries = [worker.result(timeout=8) for worker in workers]
        assert {delivery.row_id for delivery in deliveries} == set(row_ids[1:])
    abandoned = outbox.claim()
    assert abandoned.row_id == row_ids[0]
    assert outbox.claim() is None
    _expire(platform_sessions, abandoned.row_id)
    replacement = outbox.claim()
    assert replacement.attempt == 2
    assert not outbox.settle(abandoned, published=True)
    assert outbox.settle(replacement, published=True)
    assert not outbox.settle(abandoned, published=False)


async def test_rabbit_unroutable_then_rebind_and_replay_after_crash(platform_sessions):
    url = _test_url(
        "TEST_PLATFORM_AMQP_URL", {"amqp", "amqps"}, {"/engine", "/storeagent_test"}
    )
    row_id, event_id = _enqueue(platform_sessions)
    transport = RabbitTransport(url)
    outbox = PlatformOutbox(platform_sessions)
    publisher = PlatformPublisher(transport, outbox)
    try:
        async with await aio_pika.connect(url, timeout=3) as connection:
            channel = await connection.channel()
            exchange = await channel.declare_exchange(
                EXCHANGE, aio_pika.ExchangeType.TOPIC, durable=True, auto_delete=False
            )
            queue = await channel.declare_queue(exclusive=True, auto_delete=True)
            # No bound queue. RabbitMQ can confirm a publish and return its body.
            with pytest.raises(DeliveryFailure, match="AMQP_UNROUTABLE"):
                await publisher.publish_one()
            with platform_sessions() as db:
                row = db.get(TransactionOutbox, row_id)
                assert row.published_at is None
                assert row.attempts == 1
            await queue.bind(exchange, routing_key="run.finalized")
            _expire(platform_sessions, row_id)
            interrupted = outbox.claim()
            await transport.publish(interrupted.payload)
            # Simulate a successful publish followed by process death before settlement.
            _expire(platform_sessions, row_id)
            assert await publisher.publish_one()
            assert not await publisher.publish_one()
            for _ in range(2):
                message = await queue.get(timeout=3)
                assert message.message_id == event_id
                assert message.routing_key == "run.finalized"
                assert message.delivery_mode == aio_pika.DeliveryMode.PERSISTENT
                assert json.loads(message.body) == interrupted.payload
                await message.ack()
            with platform_sessions() as db:
                row = db.get(TransactionOutbox, row_id)
                assert row.attempts == 3 and row.published_at is not None
                assert row.next_attempt_at is None
    finally:
        await transport.close()


async def test_dead_letter_inspection_replays_only_the_verified_head(
    platform_database, monkeypatch, capsys
):
    url = _test_url(
        "TEST_PLATFORM_AMQP_URL", {"amqp", "amqps"}, {"/engine", "/storeagent_test"}
    )
    sessions, scoped_url = platform_database
    _, event_id = _enqueue(sessions)
    outbox = PlatformOutbox(sessions)
    claimed = outbox.claim()
    monkeypatch.setenv("PLATFORM_AMQP_URL", url)
    monkeypatch.setenv("DATABASE_URL", scoped_url)
    monkeypatch.setenv("DEFAULT_TENANT_ID", "test")
    destination_name = f"platform.test.{uuid4().hex}"
    monkeypatch.setattr(replay, "DESTINATION", destination_name)
    monkeypatch.setattr(replay, "DEAD_QUEUE", f"{destination_name}.dlq")

    async def verify_command(status, *, expected=None):
        args = [] if expected is None else ["--event-id", expected]
        exit_code = await asyncio.to_thread(replay.main, args)
        result = json.loads(capsys.readouterr().out)
        assert result["status"] == status
        if status in {"REPLAYED", "PENDING"}:
            assert exit_code == 0 and result == {"status": status, "event_id": event_id}
        else:
            assert exit_code == 1 and result == {"status": status}

    async with await aio_pika.connect(url, timeout=3) as connection:
        channel = await connection.channel()
        exchange = await channel.declare_exchange(
            EXCHANGE, aio_pika.ExchangeType.TOPIC, durable=True, auto_delete=False
        )
        destination = await channel.declare_queue(replay.DESTINATION)
        dead = await channel.declare_queue(replay.DEAD_QUEUE)
        try:
            await channel.default_exchange.publish(
                aio_pika.Message(json.dumps(claimed.payload).encode()),
                routing_key=dead.name,
            )
            await verify_command("PENDING")
            await verify_command("EVENT_ID_MISMATCH", expected=f"evt_{uuid4().hex}")
            await verify_command("SOURCE_NOT_VERIFIED", expected=event_id)
            assert outbox.settle(claimed, published=True)
            await verify_command("PUBLISH_NOT_CONFIRMED", expected=event_id)
            await destination.bind(exchange, routing_key="run.finalized")
            await verify_command("REPLAYED", expected=event_id)
            delivered = await destination.get(timeout=3)
            assert delivered.message_id == event_id
            assert json.loads(delivered.body) == claimed.payload
            await delivered.ack()
            assert await dead.get(fail=False, timeout=3) is None
            marker = b'{"error":"INVALID_PLATFORM_EVENT"}'
            await channel.default_exchange.publish(
                aio_pika.Message(marker), routing_key=dead.name
            )
            await verify_command("INVALID_PLATFORM_EVENT", expected=event_id)
            diagnostic = await dead.get(timeout=3)
            assert diagnostic.body == marker
            await diagnostic.ack()
        finally:
            await dead.delete(if_unused=False, if_empty=False)
            await destination.delete(if_unused=False, if_empty=False)


async def test_redis_two_instances_share_account_quota_and_keep_existing_counts():
    url = _test_url("TEST_PLATFORM_REDIS_URL", {"redis", "rediss"}, {"/2"})
    prefix = f"platform_test_{uuid4().hex}"
    probe = Redis.from_url(url, decode_responses=True)
    limiters = [
        RateLimiter(
            RedisRateLimitAdapter(url), identity_hmac_key=b"i" * 32, key_prefix=prefix
        )
        for _ in range(2)
    ]

    async def issue(index: int, runs: int = 3, uid: int = 17):
        return await limiters[index % 2].check(
            RateLimitCheck(
                method="POST",
                path="/v1/threads/a/runs/stream" if index % 2 else "/v1/threads/a/runs",
                client_identity=f"subject:{uid}",
                account_limits=AccountLimits(run_requests_per_minute=runs),
            )
        )

    try:
        results = await asyncio.gather(*(issue(i) for i in range(32)))
        # A real clock can cross a minute boundary during this concurrency test.
        totals = Counter(item.reset for item in results)
        accepted = Counter(item.reset for item in results if item.allowed)
        assert accepted == {reset: min(3, count) for reset, count in totals.items()}
        assert all(
            item.retry_after > 0 and item.remaining == 0
            for item in results
            if not item.allowed
        )
        other = await issue(0, uid=18)
        assert other.allowed and other.remaining == 2
        raised = await issue(1, runs=4)
        assert raised.allowed and raised.remaining == 3 - accepted[raised.reset]
        lowered = await issue(0, runs=1)
        if lowered.reset == raised.reset:
            assert not lowered.allowed and lowered.remaining == 0
        keys = [key async for key in probe.scan_iter(match=f"{prefix}:*")]
        assert len(keys) in {1, 2}
        assert all("subject" not in key and "thread-run" in key for key in keys)
    finally:
        for limiter in limiters:
            await limiter.close()
        keys = [key async for key in probe.scan_iter(match=f"{prefix}:*")]
        if keys:
            await probe.delete(*keys)
        await probe.aclose()
