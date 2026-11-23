"""Move credentials out of the business database after a verified account import."""

from alembic import op
import sqlalchemy as sa

revision = "0020_mysql_identity"
down_revision = "0019_rag_experiments"
branch_labels = None
depends_on = None


def upgrade() -> None:
    connection = op.get_bind()
    users = connection.scalar(sa.text("SELECT count(*) FROM users"))
    tokens = connection.scalar(sa.text("SELECT count(*) FROM refresh_tokens"))
    verified = "identity_import_receipt" in sa.inspect(connection).get_table_names()
    if users or tokens:
        row = (
            connection.execute(
                sa.text(
                    "SELECT accounts,sessions FROM identity_import_receipt WHERE id=1"
                )
            ).first()
            if verified
            else None
        )
        if row is None or tuple(row) != (users, tokens):
            raise RuntimeError(
                "Import and verify credentials from the detached database before migration"
            )
    op.drop_table("refresh_tokens")
    with op.batch_alter_table("users") as batch:
        batch.drop_column("password_hash")
        batch.drop_column("role")
    op.rename_table("users", "account_refs")
    if verified:
        op.drop_table("identity_import_receipt")


def downgrade() -> None:
    raise RuntimeError(
        "Credentials are owned by MySQL. Restore a paired pre-cutover backup instead."
    )
