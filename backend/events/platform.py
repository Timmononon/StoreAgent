"""Transaction-local, owner-scoped projections. Never copy arbitrary journal data."""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import UTC, datetime
from typing import TYPE_CHECKING, Literal
from uuid import uuid4

from sqlalchemy.orm import Session

from backend.core.settings import get_settings

if TYPE_CHECKING:
    from backend.db.models import Document, Run


PLATFORM_TOPIC = "platform_event.v1"


@dataclass(frozen=True, slots=True)
class PlatformEventWriter:
    """Only add rows to an existing terminal transaction. No broker I/O here."""

    enabled: bool = field(
        default_factory=lambda: get_settings().platform_events.enabled
    )

    def document(
        self,
        db: Session,
        document: Document,
        version_id: str,
        event_type: Literal["document.published", "document.failed"],
        occurred_at: datetime,
    ) -> None:
        if not self.enabled:
            return
        self._append(
            db,
            tenant_id=document.tenant_id,
            account_id=document.owner_id,
            aggregate_id=document.id,
            occurred_at=occurred_at,
            event_id=f"evt_{uuid4().hex}",
            projection={
                "type": event_type,
                "document_id": document.id,
                "version_id": version_id,
            },
        )

    def finalized_run(
        self, db: Session, run: Run, *, event_id: str, occurred_at: datetime
    ) -> None:
        if not self.enabled:
            return
        self._append(
            db,
            tenant_id=run.tenant_id,
            account_id=run.user_id,
            aggregate_id=run.id,
            occurred_at=occurred_at,
            event_id=event_id,
            projection={
                "type": "run.finalized",
                "run_id": run.id,
                "status": "completed" if run.status == "succeeded" else run.status,
            },
        )

    @staticmethod
    def _append(
        db: Session,
        *,
        tenant_id: str,
        account_id: int,
        aggregate_id: str,
        occurred_at: datetime,
        event_id: str,
        projection: dict[str, str],
    ) -> None:
        from backend.db.models import TransactionOutbox

        # Both ledgers record UTC as naive SQL timestamps.
        db.add(
            TransactionOutbox(
                topic=PLATFORM_TOPIC,
                aggregate_id=aggregate_id,
                created_at=occurred_at,
                next_attempt_at=occurred_at,
                payload_json={
                    "schema_version": 1,
                    "event_id": event_id,
                    "tenant_id": tenant_id,
                    "account_id": account_id,
                    "occurred_at": occurred_at.replace(tzinfo=UTC)
                    .isoformat()
                    .replace("+00:00", "Z"),
                    **projection,
                },
            )
        )
