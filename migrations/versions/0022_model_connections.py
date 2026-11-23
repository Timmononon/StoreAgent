"""Version account-owned model connections and the administrator's evaluation connection."""

from alembic import op
import sqlalchemy as sa

revision = "0022_model_connections"
down_revision = "0021_personal_knowledge_bases"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.create_table(
        "model_connection_versions",
        sa.Column("id", sa.Integer(), primary_key=True),
        sa.Column("profile_id", sa.String(38), nullable=False, unique=True),
        sa.Column("owner_id", sa.Integer(), sa.ForeignKey("account_refs.id")),
        sa.Column("model_name", sa.String(160), nullable=False),
        sa.Column("base_url", sa.String(512), nullable=False),
        sa.Column("sealed_key", sa.LargeBinary()),
    )
    op.create_index(
        "ix_model_connection_owner_revision",
        "model_connection_versions",
        ["owner_id", "id"],
    )


def downgrade() -> None:
    if (
        op.get_bind()
        .execute(sa.text("SELECT 1 FROM model_connection_versions LIMIT 1"))
        .first()
    ):
        raise RuntimeError("Model connection history is referenced by frozen snapshots")
    op.drop_table("model_connection_versions")
