"""Inspect the head of the platform DLQ or replay exactly one verified event.

Uses only process environment variables. No implicit project .env or API startup.
"""

from __future__ import annotations

import argparse
import asyncio
import json
import logging
import os
import re
from dataclasses import dataclass

import aio_pika
import psycopg
from aio_pika.abc import AbstractIncomingMessage
from sqlalchemy.engine import make_url
from sqlalchemy.exc import ArgumentError

from backend.core.settings import PlatformEventSettings
from backend.events.platform import PLATFORM_TOPIC
from backend.events.platform_wire import (
    EXCHANGE,
    DeliveryFailure,
    PlatformEventContract,
    RabbitTransport,
)


DESTINATION = f"{EXCHANGE}.identity"
DEAD_QUEUE = f"{DESTINATION}.dlq"


@dataclass(frozen=True)
class Report:
    status: str
    event_id: str | None = None


def _recorded(
    dsn: str, event: dict[str, object], contract: PlatformEventContract
) -> bool:
    """Require an unambiguous, confirmed source event, including its original owner."""
    try:
        parsed = make_url(dsn)
    except ArgumentError:
        raise ValueError("DATABASE_URL") from None
    if not parsed.database or parsed.drivername not in {
        "postgresql",
        "postgresql+psycopg",
        "postgresql+psycopg2",
    }:
        raise ValueError("DATABASE_URL")
    # DATABASE_URL follows SQLAlchemy escaping. Passing its raw query string
    # to libpq would interpret '+' in e.g. search_path options as a literal.
    options = parsed.translate_connect_args(username="user", database="dbname")
    options.update(parsed.query)
    options["connect_timeout"] = 4
    with psycopg.connect(**options) as db:
        db.read_only = True
        db.execute("SET LOCAL statement_timeout = '4s'")
        rows = db.execute(
            """
            SELECT payload_json::text, published_at IS NOT NULL
            FROM transaction_outbox
            WHERE topic = %s AND aggregate_id = %s AND payload_json->>'event_id' = %s
            LIMIT 2
            """,
            (
                PLATFORM_TOPIC,
                event.get("document_id") or event["run_id"],
                event["event_id"],
            ),
        ).fetchall()
    return (
        len(rows) == 1
        and rows[0][1]
        and contract.decode(rows[0][0].encode("utf-8")) == event
    )


async def handle_head(
    message: AbstractIncomingMessage,
    *,
    expected: str | None,
    tenant: str,
    database_url: str,
    contract: PlatformEventContract,
    publisher: RabbitTransport,
) -> Report:
    try:
        event = contract.decode(message.body)
        if event is None:
            return Report("INVALID_PLATFORM_EVENT")
        if event["tenant_id"] != tenant:
            return Report("TENANT_MISMATCH")
        event_id = str(event["event_id"])
        if expected is None:
            return Report("PENDING", event_id)
        if expected != event_id:
            return Report("EVENT_ID_MISMATCH")
        if not await asyncio.to_thread(_recorded, database_url, event, contract):
            return Report("SOURCE_NOT_VERIFIED")
        await publisher.publish(event)
        await message.ack()
        return Report("REPLAYED", event_id)
    finally:
        if not message.processed:
            # In particular, leave the sanitized INVALID_PLATFORM_EVENT marker
            # untouched. There is no payload from which to reconstruct an event.
            await message.nack(multiple=False, requeue=True)


async def _once(expected: str | None) -> Report:
    url = PlatformEventSettings(_env_file=None).publisher_url()
    tenant = os.environ.get("DEFAULT_TENANT_ID", "default")
    dsn = os.environ.get("DATABASE_URL", "")
    if expected is not None and not dsn:
        return Report("DATABASE_URL_REQUIRED")
    contract = await asyncio.to_thread(PlatformEventContract)
    async with await aio_pika.connect(url, timeout=3) as connection:
        channel = await connection.channel()
        queue = await channel.get_queue(DEAD_QUEUE, ensure=True)
        if expected is not None:
            # Passive queue checks never recreate a missing consumer group.
            await channel.get_queue(DESTINATION, ensure=True)
        message = await queue.get(no_ack=False, fail=False, timeout=3)
        if message is None:
            return Report("EMPTY" if expected is None else "EVENT_NOT_FOUND")
        publisher = RabbitTransport(url)
        try:
            return await handle_head(
                message,
                expected=expected,
                tenant=tenant,
                database_url=dsn,
                contract=contract,
                publisher=publisher,
            )
        finally:
            await publisher.close()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument(
        "--event-id", help="replay only if this exact event is at the queue head"
    )
    args = parser.parse_args(argv)
    if args.event_id is not None and not re.fullmatch(
        r"evt_[a-f0-9]{32}", args.event_id
    ):
        parser.error(
            "--event-id must be evt_ followed by 32 lowercase hexadecimal digits"
        )
    # Broker logs can contain endpoints and application headers. Only report
    # explicit states from this one-shot operator command.
    previous = logging.root.manager.disable
    logging.disable(logging.CRITICAL)
    try:
        report = asyncio.run(asyncio.wait_for(_once(args.event_id), 16))
    except ValueError:
        report = Report("INVALID_CONFIGURATION")
    except psycopg.Error:
        report = Report("DATABASE_UNAVAILABLE")
    except DeliveryFailure:
        report = Report("PUBLISH_NOT_CONFIRMED")
    except TimeoutError:
        report = Report("DEAD_LETTER_TIMEOUT")
    except Exception:
        report = Report("DEAD_LETTER_UNAVAILABLE")
    finally:
        logging.disable(previous)

    result = {"status": report.status}
    if report.event_id:
        result["event_id"] = report.event_id
    print(json.dumps(result, separators=(",", ":")))
    return 0 if report.status in {"EMPTY", "PENDING", "REPLAYED"} else 1


if __name__ == "__main__":
    raise SystemExit(main())
