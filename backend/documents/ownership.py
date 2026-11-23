"""Account-bound knowledge base identity in the business database."""

from __future__ import annotations

import os
from uuid import uuid4

from sqlalchemy import select
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.orm import Session

from backend.db.models import KnowledgeBase


def default_library_name() -> str:
    return (
        os.getenv("DEFAULT_KNOWLEDGE_BASE_NAME", "默认知识库").strip() or "默认知识库"
    )


def ensure_library(
    db: Session,
    *,
    tenant_id: str,
    owner_id: int,
    name: str,
    knowledge_base_id: str | None = None,
) -> KnowledgeBase:
    """Resolve one owner's named library, also when two first requests race."""
    lookup = select(KnowledgeBase).where(
        KnowledgeBase.tenant_id == tenant_id,
        KnowledgeBase.owner_id == owner_id,
        KnowledgeBase.name == name,
    )
    existing = db.scalar(lookup)
    if existing is not None:
        return existing
    db.execute(
        insert(KnowledgeBase)
        .values(
            id=knowledge_base_id or f"kb_{uuid4().hex}",
            tenant_id=tenant_id,
            owner_id=owner_id,
            name=name,
            status="active",
            catalog_revision=0,
        )
        .on_conflict_do_nothing(index_elements=["tenant_id", "owner_id", "name"])
    )
    return db.execute(lookup).scalar_one()
