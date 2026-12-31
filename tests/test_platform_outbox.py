import asyncio
import json
import logging
from datetime import timedelta
from types import SimpleNamespace
from unittest.mock import AsyncMock
from uuid import uuid4

import aio_pika
import pytest
from aio_pika.exceptions import DeliveryError
from pamqp.commands import Basic
from sqlalchemy import create_engine
from sqlalchemy.orm import sessionmaker

from backend.core.settings import PlatformEventSettings
from backend.db.models import TransactionOutbox, utcnow
from backend.events.platform import PLATFORM_TOPIC
from backend.events.platform_outbox import PlatformOutbox, PlatformPublisher
from backend.events.platform_wire import EXCHANGE, DeliveryFailure, RabbitTransport


@pytest.fixture
def sessions(tmp_path):
    engine = create_engine(f"sqlite:///{tmp_path / 'outbox.db'}")
    TransactionOutbox.__table__.create(engine)
    try:
        yield sessionmaker(bind=engine)
    finally:
        engine.dispose()


def event():
    return {
        "schema_version": 1,
        "event_id": f"evt_{uuid4().hex}",
        "type": "document.published",
        "account_id": 9,
        "tenant_id": "owner-test",
        "document_id": "doc_a",
        "version_id": "docver_a",
        "occurred_at": "2026-12-30T16:22:31.123456Z",
    }


def enqueue(sessions, payload, *, topic=PLATFORM_TOPIC):
    with sessions.begin() as db:
        row = TransactionOutbox(
            topic=topic,
            payload_json=payload,
            aggregate_id="doc_a",
            next_attempt_at=utcnow() - timedelta(seconds=2),
        )
        db.add(row)
        db.flush()
        return row.id


def expire(sessions, row_id):
    with sessions.begin() as db:
        db.get(TransactionOutbox, row_id).next_attempt_at = utcnow() - timedelta(
            seconds=1
        )


def test_claim_expiry_fences_late_acks_and_late_failures(sessions):
    payload = event()
    enqueue(sessions, payload, topic="run_event")
    row_id = enqueue(sessions, payload)
    outbox = PlatformOutbox(sessions)
    first = outbox.claim()
    assert first.attempt == 1 and first.row_id == row_id
    assert outbox.claim() is None
    expire(sessions, row_id)
    second = outbox.claim()
    assert second.attempt == 2 and second.payload == first.payload
    assert not outbox.settle(first, published=True)
    assert not outbox.settle(first, published=False)
    assert outbox.claim() is None
    assert outbox.settle(second, published=True)
    assert not outbox.settle(second, published=False)
    with sessions() as db:
        row = db.get(TransactionOutbox, row_id)
        assert row.published_at is not None and row.next_attempt_at is None
        assert (
            db.query(TransactionOutbox).filter_by(topic="run_event").one().attempts == 0
        )


async def test_no_ack_schedules_retry_and_restart_reuses_original_event_id(sessions):
    payload = event()
    row_id = enqueue(sessions, payload)
    failed = AsyncMock()
    failed.publish.side_effect = DeliveryFailure("AMQP_UNAVAILABLE")
    publisher = PlatformPublisher(failed, PlatformOutbox(sessions))
    before = utcnow()
    with pytest.raises(DeliveryFailure):
        await publisher.publish_one()
    failed.publish.assert_awaited_once_with(payload)
    with sessions() as db:
        pending = db.get(TransactionOutbox, row_id)
        assert pending.published_at is None and pending.attempts == 1
        assert pending.next_attempt_at >= before + timedelta(seconds=1)
    expire(sessions, row_id)
    recovered = AsyncMock()
    restarted = PlatformPublisher(recovered, PlatformOutbox(sessions))
    assert await restarted.publish_one()
    assert not await restarted.publish_one()
    recovered.publish.assert_awaited_once_with(payload)
    with sessions() as db:
        sent = db.get(TransactionOutbox, row_id)
        assert sent.published_at is not None and sent.attempts == 2
        assert sent.next_attempt_at is None


@pytest.mark.parametrize(
    "invalid",
    [
        {"document_id": "../private/file"},
        {"version_id": None},
        {"account_id": True},
        {"type": "run.finalized"},
        {"schema_version": 2},
        {"raw_error": "private details"},
        {"status": "failed", "run_id": "run_a"},
    ],
)
async def test_malformed_rows_never_reach_the_broker_or_block_other_rows(
    sessions, invalid, caplog, monkeypatch
):
    # Alembic's logging configuration can disable pre-existing module loggers.
    # Isolate this assertion from test ordering and root handlers.
    audit = logging.Logger("test-platform-events")
    audit.addHandler(caplog.handler)
    monkeypatch.setattr("backend.events.platform_outbox.logger", audit)
    bad = enqueue(sessions, {**event(), **invalid})
    valid = event()
    enqueue(sessions, valid)
    transport = AsyncMock()
    publisher = PlatformPublisher(transport, PlatformOutbox(sessions))
    await publisher.publish_one()
    await publisher.publish_one()
    transport.publish.assert_awaited_once_with(valid)
    assert "INVALID_PAYLOAD" in caplog.text
    assert "private details" not in caplog.text
    with sessions() as db:
        assert db.get(TransactionOutbox, bad).published_at is None


async def test_shutdown_interrupts_backoff_and_closes_connection(sessions):
    enqueue(sessions, event())
    stopping = asyncio.Event()
    attempted = asyncio.Event()
    transport = AsyncMock()

    async def unavailable(payload):
        attempted.set()
        raise DeliveryFailure("AMQP_TIMEOUT")

    transport.publish.side_effect = unavailable
    publisher = PlatformPublisher(transport, PlatformOutbox(sessions))
    task = asyncio.create_task(publisher.run(stopping))
    await asyncio.wait_for(attempted.wait(), 3)
    stopping.set()
    await asyncio.wait_for(task, 3)
    transport.close.assert_awaited_once()
    transport.publish.assert_awaited_once()


@pytest.mark.parametrize(
    ("receipt", "error"),
    [
        (Basic.Ack(), None),
        (None, "AMQP_UNCONFIRMED"),
        (DeliveryError(None, Basic.Nack()), "AMQP_UNCONFIRMED"),
        (TimeoutError(), "AMQP_TIMEOUT"),
        (OSError("private endpoint"), "AMQP_UNAVAILABLE"),
    ],
)
async def test_persistent_mandatory_messages_require_positive_confirmation(
    monkeypatch, receipt, error, caplog
):
    publish = AsyncMock()
    if isinstance(receipt, Exception):
        publish.side_effect = receipt
    else:
        publish.return_value = receipt
    channel = SimpleNamespace(
        declare_exchange=AsyncMock(return_value=SimpleNamespace(publish=publish))
    )
    connection = SimpleNamespace(
        channel=AsyncMock(return_value=channel), close=AsyncMock(), is_closed=False
    )
    connect = AsyncMock(return_value=connection)
    monkeypatch.setattr(aio_pika, "connect", connect)
    payload = event()
    transport = RabbitTransport("amqp://fixture:redacted@localhost/test")
    if error:
        with pytest.raises(DeliveryFailure, match=error):
            await transport.publish(payload)
    else:
        await transport.publish(payload)
    await transport.close()
    assert "private endpoint" not in caplog.text
    connection.channel.assert_awaited_once_with(
        publisher_confirms=True, on_return_raises=True
    )
    channel.declare_exchange.assert_awaited_once_with(
        EXCHANGE, aio_pika.ExchangeType.TOPIC, durable=True, auto_delete=False
    )
    assert publish.await_args.kwargs == {
        "routing_key": "document.published",
        "mandatory": True,
    }
    message = publish.await_args.args[0]
    assert message.delivery_mode == aio_pika.DeliveryMode.PERSISTENT
    assert message.message_id == payload["event_id"]
    assert message.content_type == "application/json"
    assert json.loads(message.body) == payload
    connection.close.assert_awaited_once()


def test_only_api_requires_broker_credentials():
    settings = PlatformEventSettings(_env_file=None, enabled=True, amqp_url="")
    with pytest.raises(ValueError, match="PLATFORM_AMQP_URL"):
        settings.publisher_url()
    bad = PlatformEventSettings(
        _env_file=None, enabled=True, amqp_url="http://test:hidden@localhost"
    )
    with pytest.raises(ValueError, match="PLATFORM_AMQP_URL") as denied:
        bad.publisher_url()
    assert "hidden" not in str(denied.value)
    assert "hidden" not in repr(bad)


def test_broker_driver_cannot_log_connection_details_or_raw_frames(caplog, monkeypatch):
    RabbitTransport("amqp://fixture:redacted@localhost/test")
    for name in ("aiormq.connection", "aio_pika.exchange"):
        driver = logging.getLogger(name)
        monkeypatch.setattr(driver, "disabled", False)
        monkeypatch.setattr(driver, "handlers", [caplog.handler])
        try:
            raise ConnectionError("private endpoint")
        except ConnectionError:
            driver.exception("error when creating transport: %r", "private frame")
    assert "private" not in caplog.text
    assert "AMQP_DRIVER_ERROR" in caplog.text
