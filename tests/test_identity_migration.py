from alembic import command
import pytest
from sqlalchemy import create_engine, inspect, text

from backend.infra.database import alembic_config


def test_model_connection_upgrade_preserves_accounts_and_protects_frozen_history(
    tmp_path,
):
    url = f"sqlite:///{tmp_path / 'connections.db'}"
    config = alembic_config(url)
    command.upgrade(config, "0021_personal_knowledge_bases")
    engine = create_engine(url)
    with engine.begin() as db:
        db.execute(
            text(
                "INSERT INTO account_refs (id,username,created_at) VALUES (17,'existing',CURRENT_TIMESTAMP)"
            )
        )
    command.upgrade(config, "0022_model_connections")
    with engine.begin() as db:
        assert db.scalar(text("SELECT COUNT(*) FROM model_connection_versions")) == 0
        assert (
            db.scalar(text("SELECT username FROM account_refs WHERE id=17"))
            == "existing"
        )
        db.execute(
            text(
                "INSERT INTO model_connection_versions(profile_id,owner_id,model_name,base_url) VALUES ('fixture',17,'chat','https://model.vendor.net/v1')"
            )
        )
    with pytest.raises(RuntimeError, match="frozen snapshots"):
        command.downgrade(config, "0021_personal_knowledge_bases")
    engine.dispose()


def test_account_cutover_requires_verified_import_and_keeps_foreign_keys(tmp_path):
    url = f"sqlite:///{tmp_path / 'detached.db'}"
    config = alembic_config(url)
    command.upgrade(config, "0019_rag_experiments")
    engine = create_engine(url)
    with engine.begin() as db:
        db.execute(
            text(
                "INSERT INTO users(id,username,password_hash,role,created_at) VALUES(41,'owner','fixture','user',CURRENT_TIMESTAMP)"
            )
        )
    with pytest.raises(RuntimeError, match="Import and verify"):
        command.upgrade(config, "head")
    with engine.begin() as db:
        assert db.scalar(text("SELECT username FROM users WHERE id=41")) == "owner"
        db.execute(
            text(
                "CREATE TABLE identity_import_receipt(id integer primary key, accounts bigint, sessions bigint)"
            )
        )
        db.execute(text("INSERT INTO identity_import_receipt VALUES(1,1,0)"))
    command.upgrade(config, "head")
    with engine.connect() as db:
        assert (
            db.scalar(text("SELECT username FROM account_refs WHERE id=41")) == "owner"
        )
    schema = inspect(engine)
    assert "refresh_tokens" not in schema.get_table_names()
    assert {c["name"] for c in schema.get_columns("account_refs")} == {
        "id",
        "username",
        "created_at",
    }
    assert "account_refs" in {
        fk["referred_table"] for fk in schema.get_foreign_keys("threads")
    }
    engine.dispose()


def test_personal_library_migration_preserves_owner_and_backfills_existing_accounts(
    tmp_path, monkeypatch
):
    monkeypatch.setenv("DEFAULT_TENANT_ID", "tenant-a")
    monkeypatch.setenv("DEFAULT_KNOWLEDGE_BASE_NAME", "home")
    url = f"sqlite:///{tmp_path / 'personal.db'}"
    config = alembic_config(url)
    command.upgrade(config, "0020_mysql_identity")
    engine = create_engine(url)
    with engine.begin() as db:
        db.execute(
            text(
                "INSERT INTO account_refs(id,username,created_at) VALUES (3,'old',CURRENT_TIMESTAMP),(9,'reader',CURRENT_TIMESTAMP)"
            )
        )
        db.execute(
            text(
                "INSERT INTO knowledge_bases(id,tenant_id,name,owner_id,status,catalog_revision,created_at,updated_at) VALUES ('original','tenant-a','home',3,'active',5,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)"
            )
        )
    command.upgrade(config, "head")
    with engine.connect() as db:
        rows = db.execute(
            text(
                "SELECT id,owner_id,catalog_revision FROM knowledge_bases WHERE tenant_id='tenant-a' AND name='home' ORDER BY owner_id"
            )
        ).all()
        assert rows[0] == ("original", 3, 5)
        assert len(rows) == 2 and rows[1][1:] == (9, 0)
        assert rows[1][0] != rows[0][0]
    with pytest.raises(RuntimeError, match="isolation"):
        command.downgrade(config, "0020_mysql_identity")
    engine.dispose()
