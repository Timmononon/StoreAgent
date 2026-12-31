"""Lease due platform events without changing the Redis Run Event publisher."""

from alembic import op
import sqlalchemy as sa

revision = "0023_platform_outbox"
down_revision = "0022_model_connections"
branch_labels = None
depends_on = None

_TABLE = "transaction_outbox"
_INDEX = "ix_transaction_outbox_due"
_DUE = sa.text("published_at IS NULL AND next_attempt_at IS NOT NULL")


def upgrade() -> None:
    db = op.get_bind()
    if db.dialect.name == "postgresql":
        # CONCURRENTLY commits the column addition before building the index.
        # A cancelled build may leave an invalid index; make this revision restartable.
        op.execute(
            "ALTER TABLE transaction_outbox "
            "ADD COLUMN IF NOT EXISTS next_attempt_at TIMESTAMP WITHOUT TIME ZONE"
        )
        with op.get_context().autocommit_block():
            if db.scalar(
                sa.text(
                    "SELECT NOT indisvalid FROM pg_index "
                    "WHERE indexrelid=to_regclass('ix_transaction_outbox_due') "
                    "AND indrelid='transaction_outbox'::regclass"
                )
            ):
                op.drop_index(_INDEX, table_name=_TABLE, postgresql_concurrently=True)
            op.create_index(
                _INDEX,
                _TABLE,
                ["topic", "next_attempt_at", "id"],
                postgresql_where=_DUE,
                postgresql_concurrently=True,
                if_not_exists=True,
            )
        return
    op.add_column(_TABLE, sa.Column("next_attempt_at", sa.DateTime(), nullable=True))
    op.create_index(
        _INDEX,
        _TABLE,
        ["topic", "next_attempt_at", "id"],
        sqlite_where=_DUE,
    )


def downgrade() -> None:
    db = op.get_bind()
    if db.dialect.name == "postgresql":
        op.execute("LOCK TABLE transaction_outbox IN SHARE ROW EXCLUSIVE MODE")
    if db.execute(
        sa.text(
            "SELECT 1 FROM transaction_outbox "
            "WHERE topic='platform_event.v1' AND published_at IS NULL LIMIT 1"
        )
    ).first():
        raise RuntimeError(
            "Drain pending platform events before dropping delivery leases"
        )
    op.drop_index(_INDEX, table_name=_TABLE)
    op.drop_column(_TABLE, "next_attempt_at")
