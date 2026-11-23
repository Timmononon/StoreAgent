from datetime import UTC, datetime, timedelta
from uuid import uuid4

import jwt
import pytest
from fastapi.security import HTTPAuthorizationCredentials
from sqlalchemy import create_engine
from sqlalchemy.orm import Session

from backend.auth.principal import verify_delegation
from backend.core.errors import AppError
from backend.db.models import KnowledgeBase, User
from backend.infra.auth import get_current_user


def fixture_token(key, **fields):
    now = datetime.now(UTC)
    claims = dict(
        iss="storeagent-identity",
        aud="storeagent-engine",
        sub="old-owner",
        uid=17,
        role="user",
        jti=uuid4().hex,
        iat=now,
        exp=now + timedelta(seconds=30),
    )
    return jwt.encode({**claims, **fields}, key, algorithm="HS256")


def test_engine_binds_only_the_signed_account_id(monkeypatch):
    key = "isolated-engine-test-key-" * 2
    monkeypatch.setenv("ENGINE_SIGNING_KEY", key)
    engine = create_engine("sqlite://")
    User.__table__.create(engine)
    KnowledgeBase.__table__.create(engine)
    with Session(engine) as db:
        token = fixture_token(key)
        bearer = HTTPAuthorizationCredentials(scheme="Bearer", credentials=token)
        assert get_current_user(bearer, db).id == 17
        assert db.get(User, 17).username == "old-owner"
        assert db.query(KnowledgeBase).filter_by(owner_id=17).count() == 1
        assert get_current_user(bearer, db).id == 17
        mismatch = HTTPAuthorizationCredentials(
            scheme="Bearer", credentials=fixture_token(key, sub="different")
        )
        with pytest.raises(AppError) as denied:
            get_current_user(mismatch, db)
        assert denied.value.status_code == 403


@pytest.mark.parametrize(
    "override",
    [{"aud": "storeagent-web"}, {"uid": "17"}, {"role": "invalid"}, {"iss": "other"}],
)
def test_engine_rejects_unauthorized_delegations(monkeypatch, override):
    key = "separate-engine-test-key-" * 2
    monkeypatch.setenv("ENGINE_SIGNING_KEY", key)
    with pytest.raises(AppError) as denied:
        verify_delegation(fixture_token(key, **override))
    assert denied.value.status_code == 401
