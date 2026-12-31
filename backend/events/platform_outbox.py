"""Fenced PostgreSQL claims and at-least-once delivery of account projections."""

from __future__ import annotations

import asyncio
import logging
from collections.abc import Callable
from dataclasses import dataclass, field
from datetime import datetime, timedelta
from typing import Protocol

from sqlalchemy import func, select, update
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import Session

from backend.db.models import TransactionOutbox, utcnow
from backend.events.platform import PLATFORM_TOPIC
from backend.events.platform_wire import DeliveryFailure, PlatformEventContract
from backend.infra.database import SessionLocal


logger = logging.getLogger(__name__)
_LEASE = timedelta(seconds=30)


@dataclass(frozen=True, slots=True)
class Delivery:
    row_id: int
    attempt: int
    payload: dict[str, object] = field(repr=False)


class PlatformOutbox:
    """Never hold a database connection while waiting for RabbitMQ."""

    def __init__(self, session_factory: Callable[[], Session] = SessionLocal) -> None:
        self._session_factory = session_factory

    @staticmethod
    def _now(db: Session) -> datetime:
        if db.get_bind().dialect.name == "postgresql":
            return db.execute(
                select(func.timezone("UTC", func.clock_timestamp()))
            ).scalar_one()
        return utcnow()

    def claim(self) -> Delivery | None:
        with self._session_factory() as db, db.begin():
            now = self._now(db)
            row = db.scalar(
                select(TransactionOutbox)
                .where(
                    TransactionOutbox.topic == PLATFORM_TOPIC,
                    TransactionOutbox.published_at.is_(None),
                    TransactionOutbox.next_attempt_at <= now,
                )
                .order_by(TransactionOutbox.next_attempt_at, TransactionOutbox.id)
                .limit(1)
                .with_for_update(skip_locked=True)
            )
            if row is None:
                return None
            row.attempts += 1
            row.next_attempt_at = now + _LEASE
            return Delivery(row.id, row.attempts, row.payload_json)

    def settle(self, delivery: Delivery, published: bool) -> bool:
        # After a process crash the next claimant advances attempts. A delayed
        # ACK or failure from the prior owner must not change the new lease.
        with self._session_factory() as db, db.begin():
            now = self._now(db)
            retry = timedelta(seconds=min(60, 2 ** min(6, delivery.attempt - 1)))
            changed = db.execute(
                update(TransactionOutbox)
                .where(
                    TransactionOutbox.id == delivery.row_id,
                    TransactionOutbox.topic == PLATFORM_TOPIC,
                    TransactionOutbox.published_at.is_(None),
                    TransactionOutbox.attempts == delivery.attempt,
                )
                .values(
                    published_at=now if published else None,
                    next_attempt_at=None if published else now + retry,
                )
            )
            return changed.rowcount == 1


class PlatformTransport(Protocol):
    async def publish(self, payload: dict[str, object]) -> None: ...

    async def close(self) -> None: ...


class PlatformPublisher:
    def __init__(self, transport: PlatformTransport, outbox: PlatformOutbox) -> None:
        self._transport = transport
        self._outbox = outbox
        self._validator = PlatformEventContract()

    async def publish_one(self) -> bool:
        delivery = await asyncio.to_thread(self._outbox.claim)
        if delivery is None:
            return False
        if not self._validator.is_valid(delivery.payload):
            await asyncio.to_thread(self._outbox.settle, delivery, False)
            logger.error("platform events code=INVALID_PAYLOAD row=%d", delivery.row_id)
            # The bad row is rescheduled independently of valid rows.
            return True
        try:
            await self._transport.publish(delivery.payload)
        except DeliveryFailure:
            await asyncio.to_thread(self._outbox.settle, delivery, False)
            raise
        if not await asyncio.to_thread(self._outbox.settle, delivery, True):
            logger.warning("platform events code=STALE_CLAIM row=%d", delivery.row_id)
        return True

    async def run(self, stop_event: asyncio.Event) -> None:
        backoff = 1
        try:
            while not stop_event.is_set():
                try:
                    claimed = await self.publish_one()
                except (DeliveryFailure, SQLAlchemyError) as exc:
                    code = (
                        str(exc)
                        if isinstance(exc, DeliveryFailure)
                        else "OUTBOX_DATABASE"
                    )
                    logger.warning(
                        "platform events code=%s retry_seconds=%d", code, backoff
                    )
                    delay = backoff
                    backoff = min(60, backoff * 2)
                else:
                    backoff = 1
                    if claimed:
                        continue
                    delay = 1
                try:
                    await asyncio.wait_for(stop_event.wait(), timeout=delay)
                except TimeoutError:
                    pass
        finally:
            await self._transport.close()
