"""Scope knowledge base names and default libraries to immutable account IDs."""

from __future__ import annotations

import os
from uuid import uuid4

from alembic import op
import sqlalchemy as sa

revision = "0021_personal_knowledge_bases"
down_revision = "0020_mysql_identity"
branch_labels = None
depends_on = None


def upgrade() -> None:
    db = op.get_bind()
    mismatched = db.scalar(
        sa.text(
            "SELECT COUNT(*) FROM documents d JOIN knowledge_bases k ON k.id=d.knowledge_base_id "
            "WHERE d.owner_id <> k.owner_id OR d.tenant_id <> k.tenant_id"
        )
    )
    if mismatched:
        raise RuntimeError("Resolve document ownership mismatches before upgrading")
    with op.batch_alter_table("knowledge_bases") as batch:
        batch.drop_constraint("uq_knowledge_base_tenant_name", type_="unique")
        batch.create_unique_constraint(
            "uq_knowledge_base_owner_name", ["tenant_id", "owner_id", "name"]
        )
    tenant = os.getenv("DEFAULT_TENANT_ID", "default").strip() or "default"
    name = (
        os.getenv("DEFAULT_KNOWLEDGE_BASE_NAME", "默认知识库").strip() or "默认知识库"
    )
    missing = db.scalars(
        sa.text(
            "SELECT a.id FROM account_refs a WHERE NOT EXISTS "
            "(SELECT 1 FROM knowledge_bases k WHERE k.tenant_id=:tenant AND k.name=:name AND k.owner_id=a.id)"
        ),
        {"tenant": tenant, "name": name},
    ).all()
    for account in missing:
        db.execute(
            sa.text(
                "INSERT INTO knowledge_bases (id,tenant_id,owner_id,name,status,catalog_revision,created_at,updated_at) "
                "VALUES (:id,:tenant,:owner,:name,'active',0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)"
            ),
            {
                "id": "kb_" + uuid4().hex,
                "tenant": tenant,
                "owner": account,
                "name": name,
            },
        )


def downgrade() -> None:
    db = op.get_bind()
    if db.execute(
        sa.text(
            "SELECT 1 FROM knowledge_bases GROUP BY tenant_id,name HAVING count(*)>1 LIMIT 1"
        )
    ).first():
        raise RuntimeError(
            "Personal libraries share a name; reverting would lose account isolation"
        )
    with op.batch_alter_table("knowledge_bases") as batch:
        batch.drop_constraint("uq_knowledge_base_owner_name", type_="unique")
        batch.create_unique_constraint(
            "uq_knowledge_base_tenant_name", ["tenant_id", "name"]
        )
