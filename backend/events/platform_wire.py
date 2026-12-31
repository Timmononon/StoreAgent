"""Shared AMQP wire protocol for the API outbox and single-event DLQ replay."""

from __future__ import annotations

import asyncio
import json
import logging
from datetime import datetime
from typing import TypeGuard

import aio_pika
from aio_pika.abc import AbstractConnection, AbstractExchange
from aio_pika.exceptions import DeliveryError, PublishError
from jsonschema import Draft202012Validator
from pamqp.commands import Basic

from backend.core.settings import PROJECT_ROOT


logger = logging.getLogger(__name__)
EXCHANGE = "storeagent.platform.v1"
_ACK_TIMEOUT = 2.0
_MAX_BYTES = 2048


def _unique_fields(pairs: list[tuple[str, object]]) -> dict[str, object]:
    fields = dict(pairs)
    if len(fields) != len(pairs):
        raise ValueError("duplicate field")
    return fields


class PlatformEventContract:
    def __init__(self) -> None:
        path = PROJECT_ROOT / "contracts" / "platform_event_v1.json"
        schema = json.loads(path.read_text(encoding="utf-8"))
        Draft202012Validator.check_schema(schema)
        self._validator = Draft202012Validator(schema)

    def is_valid(self, payload: object) -> TypeGuard[dict[str, object]]:
        # JSON Schema accepts 1.0 as an integer. The Java consumer requires
        # integer JSON tokens, real calendar dates and printable ASCII IDs.
        if (
            not isinstance(payload, dict)
            or type(payload.get("account_id")) is not int
            or type(payload.get("schema_version")) is not int
            or any(
                isinstance(v, str) and (not v.isascii() or not v.isprintable())
                for v in payload.values()
            )
            or not self._validator.is_valid(payload)
        ):
            return False
        try:
            datetime.fromisoformat(payload["occurred_at"])
        except ValueError:
            return False
        return True

    def decode(self, body: bytes) -> dict[str, object] | None:
        if len(body) > _MAX_BYTES:
            return None
        try:
            payload = json.loads(body.decode("utf-8"), object_pairs_hook=_unique_fields)
        except (ValueError, RecursionError):
            return None
        return payload if self.is_valid(payload) else None


class DeliveryFailure(RuntimeError):
    """Only stable classifications may cross the broker boundary."""


def _redact_driver_message(record: logging.LogRecord) -> bool:
    if record.levelno < logging.WARNING:
        return False
    record.msg = "platform events code=AMQP_DRIVER_ERROR"
    record.args = ()
    record.exc_info = None
    record.exc_text = None
    record.stack_info = None
    return True


class RabbitTransport:
    """One connection per API lifespan. The outbox owns all reconnect attempts."""

    def __init__(self, url: str) -> None:
        # aiormq logs raw connection exceptions before publish() can classify
        # them. Logger filters are idempotent and apply at the emitting logger,
        # not its ancestors. Leave unrelated application loggers untouched.
        for package in ("aiormq", "aio_pika"):
            for driver in logging.getLogger(package).getChildren():
                driver.addFilter(_redact_driver_message)
        self._url = url
        self._connection: AbstractConnection | None = None
        self._exchange: AbstractExchange | None = None

    async def _get_exchange(self) -> AbstractExchange:
        if self._exchange is None:
            self._connection = await aio_pika.connect(self._url)
            channel = await self._connection.channel(
                publisher_confirms=True, on_return_raises=True
            )
            self._exchange = await channel.declare_exchange(
                EXCHANGE, aio_pika.ExchangeType.TOPIC, durable=True, auto_delete=False
            )
        return self._exchange

    async def publish(self, payload: dict[str, object]) -> None:
        try:
            async with asyncio.timeout(_ACK_TIMEOUT):
                exchange = await self._get_exchange()
                receipt = await exchange.publish(
                    aio_pika.Message(
                        json.dumps(payload, separators=(",", ":")).encode(),
                        message_id=str(payload["event_id"]),
                        delivery_mode=aio_pika.DeliveryMode.PERSISTENT,
                        content_type="application/json",
                    ),
                    routing_key=str(payload["type"]),
                    mandatory=True,
                )
                if isinstance(receipt, Basic.Ack):
                    return
                failure = "AMQP_UNCONFIRMED"
        except PublishError:
            failure = "AMQP_UNROUTABLE"
        except DeliveryError:
            # aiormq delivers a negative confirmation as DeliveryError, not as a return value.
            failure = "AMQP_UNCONFIRMED"
        except TimeoutError:
            failure = "AMQP_TIMEOUT"
        except Exception:
            # Broker/client errors can include addresses and frame bodies.
            failure = "AMQP_UNAVAILABLE"
        await self.close()
        raise DeliveryFailure(failure)

    async def close(self) -> None:
        connection, self._connection = self._connection, None
        self._exchange = None
        if connection is not None and not connection.is_closed:
            try:
                async with asyncio.timeout(0.5):
                    await connection.close()
            except Exception:
                logger.warning("platform events code=AMQP_CLOSE_FAILED")
