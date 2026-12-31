import json
from unittest.mock import AsyncMock, MagicMock

import psycopg
import pytest

from backend.events.platform_wire import DeliveryFailure, PlatformEventContract
import scripts.replay_platform_dead_letter as replay


_EVENT = {
    "schema_version": 1,
    "event_id": "evt_" + "a" * 32,
    "tenant_id": "test",
    "account_id": 17,
    "type": "document.failed",
    "occurred_at": "2026-12-28T12:00:00Z",
    "document_id": "doc_private",
    "version_id": "docver_private",
}
_BODY = json.dumps(_EVENT).encode()


class Message:
    def __init__(self, body):
        self.body = body
        self.processed = False
        self.actions = []

    async def ack(self):
        assert not self.processed
        self.actions.append("ack")
        self.processed = True

    async def nack(self, *, multiple, requeue):
        assert not self.processed and not multiple and requeue
        self.actions.append("requeue")
        self.processed = True


@pytest.fixture(scope="module")
def contract():
    return PlatformEventContract()


@pytest.mark.parametrize(
    ("body", "expected", "status"),
    [
        (_BODY, None, "PENDING"),
        (_BODY, "evt_" + "b" * 32, "EVENT_ID_MISMATCH"),
        (b'{"error":"INVALID_PLATFORM_EVENT"}', None, "INVALID_PLATFORM_EVENT"),
        (_BODY.replace(b'"test"', b'"foreign"'), None, "TENANT_MISMATCH"),
        (_BODY.replace(b"2026-12-28", b"2026-02-31"), None, "INVALID_PLATFORM_EVENT"),
        (_BODY.replace(b"17", b"17.0"), None, "INVALID_PLATFORM_EVENT"),
        (b'{"schema_version":1,' + _BODY[1:], None, "INVALID_PLATFORM_EVENT"),
        (b"x" * 2049, None, "INVALID_PLATFORM_EVENT"),
    ],
)
async def test_inspection_and_refusals_never_publish_or_discard(
    body, expected, status, contract, monkeypatch
):
    message = Message(body)
    publisher = AsyncMock()
    monkeypatch.setattr(
        replay, "_recorded", lambda *_: pytest.fail("unexpected database access")
    )
    result = await replay.handle_head(
        message,
        expected=expected,
        tenant="test",
        database_url="",
        contract=contract,
        publisher=publisher,
    )
    assert result.status == status
    assert result.event_id == (_EVENT["event_id"] if status == "PENDING" else None)
    assert message.actions == ["requeue"]
    publisher.publish.assert_not_awaited()


@pytest.mark.parametrize(
    "mode", ["verified", "mismatch", "database_error", "unconfirmed"]
)
async def test_replay_checks_original_before_publish_and_waits_for_confirmation(
    mode, contract, monkeypatch
):
    message = Message(_BODY)
    publisher = AsyncMock()

    def verify(dsn, event, codec):
        assert codec is contract and event == _EVENT
        message.actions.append("verified")
        if mode == "database_error":
            raise psycopg.OperationalError("database detail")
        return mode != "mismatch"

    async def publish(event):
        assert event == _EVENT and message.actions == ["verified"]
        message.actions.append("publish")
        if mode == "unconfirmed":
            raise DeliveryFailure("AMQP_UNROUTABLE")

    monkeypatch.setattr(replay, "_recorded", verify)
    publisher.publish.side_effect = publish
    task = replay.handle_head(
        message,
        expected=_EVENT["event_id"],
        tenant="test",
        database_url="fixture",
        contract=contract,
        publisher=publisher,
    )
    if mode in {"database_error", "unconfirmed"}:
        with pytest.raises(
            psycopg.OperationalError if mode == "database_error" else DeliveryFailure
        ):
            await task
    else:
        result = await task
        assert result.status == (
            "REPLAYED" if mode == "verified" else "SOURCE_NOT_VERIFIED"
        )
    assert (
        message.actions
        == {
            "verified": ["verified", "publish", "ack"],
            "mismatch": ["verified", "requeue"],
            "database_error": ["verified", "requeue"],
            "unconfirmed": ["verified", "publish", "requeue"],
        }[mode]
    )


@pytest.mark.parametrize(
    "rows",
    [
        [],
        [(_BODY.decode(), False)],
        [(_BODY.decode(), True), (_BODY.decode(), True)],
        [(json.dumps({**_EVENT, "account_id": 42}), True)],
    ],
)
def test_source_requires_one_exact_confirmed_outbox_record(rows, contract, monkeypatch):
    connection = MagicMock()
    database = connection.return_value.__enter__.return_value
    database.execute.return_value.fetchall.return_value = rows
    monkeypatch.setattr(psycopg, "connect", connection)
    assert not replay._recorded(
        "postgresql://localhost/storeagent_test", _EVENT, contract
    )
    assert database.read_only is True
    assert database.execute.call_args.args[1] == (
        "platform_event.v1",
        _EVENT["document_id"],
        _EVENT["event_id"],
    )


def test_cli_never_echoes_errors_headers_or_owner_data(monkeypatch, capsys):
    monkeypatch.setattr(
        replay,
        "_once",
        AsyncMock(side_effect=psycopg.OperationalError("private connection")),
    )
    assert replay.main([]) == 1
    output = capsys.readouterr()
    assert output.err == ""
    assert json.loads(output.out) == {"status": "DATABASE_UNAVAILABLE"}
    with pytest.raises(SystemExit):
        replay.main(["--event-id", "not-a-valid-id"])
    monkeypatch.setattr(
        replay,
        "_once",
        AsyncMock(return_value=replay.Report("PENDING", _EVENT["event_id"])),
    )
    assert replay.main([]) == 0
    assert json.loads(capsys.readouterr().out) == {
        "status": "PENDING",
        "event_id": _EVENT["event_id"],
    }
