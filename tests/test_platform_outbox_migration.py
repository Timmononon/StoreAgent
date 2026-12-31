from alembic import command
import pytest
from sqlalchemy import create_engine, inspect, text

import backend.infra.database as database


def test_platform_outbox_preserves_redis_rows_and_prevents_undrained_downgrade(
    tmp_path, monkeypatch
):
    url = f"sqlite:///{tmp_path / 'outbox.db'}"
    config = database.alembic_config(url)
    command.upgrade(config, "0022_model_connections")
    engine = create_engine(url)
    monkeypatch.setattr(database, "engine", engine)
    try:
        with pytest.raises(RuntimeError, match="0023_platform_outbox"):
            database.assert_schema_current()
        with engine.begin() as db:
            db.execute(
                text(
                    "INSERT INTO transaction_outbox(topic,aggregate_id,payload_json,attempts,created_at) "
                    "VALUES('run_event','run_existing','{}',3,CURRENT_TIMESTAMP)"
                )
            )
        command.upgrade(config, "0023_platform_outbox")
        database.assert_schema_current()
        assert "ix_transaction_outbox_due" in {
            index["name"] for index in inspect(engine).get_indexes("transaction_outbox")
        }
        with engine.begin() as db:
            assert db.execute(
                text(
                    "SELECT topic,aggregate_id,attempts,next_attempt_at,published_at FROM transaction_outbox"
                )
            ).one() == ("run_event", "run_existing", 3, None, None)
            db.execute(
                text(
                    "INSERT INTO transaction_outbox(topic,aggregate_id,payload_json,attempts,created_at,next_attempt_at) "
                    "VALUES('platform_event.v1','run_a','{}',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)"
                )
            )
        with pytest.raises(RuntimeError, match="Drain pending"):
            command.downgrade(config, "0022_model_connections")
        with engine.begin() as db:
            db.execute(
                text(
                    "UPDATE transaction_outbox SET published_at=CURRENT_TIMESTAMP,next_attempt_at=NULL "
                    "WHERE topic='platform_event.v1'"
                )
            )
        command.downgrade(config, "0022_model_connections")
        assert "next_attempt_at" not in {
            column["name"]
            for column in inspect(engine).get_columns("transaction_outbox")
        }
        with engine.begin() as db:
            assert db.scalar(text("SELECT COUNT(*) FROM transaction_outbox")) == 2
    finally:
        engine.dispose()
