from datetime import UTC, datetime, timedelta
from uuid import uuid4

import httpx
import jwt
import pytest
from fastapi import FastAPI
from fastapi.security import HTTPAuthorizationCredentials
from sqlalchemy import create_engine
from sqlalchemy.orm import Session

from backend.auth.principal import resolve_access_token_subject, verify_delegation
from backend.core.errors import AppError
from backend.db.models import KnowledgeBase, User
from backend.infra.auth import get_current_user
from backend.rate_limits.adapters import InMemoryRateLimitAdapter
from backend.rate_limits.http import RateLimitMiddleware
from backend.rate_limits.limiter import RateLimiter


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
    [
        {"aud": "storeagent-web"},
        {"uid": "17"},
        {"role": "invalid"},
        {"iss": "other"},
        {"run_requests_per_minute": None},
        {"run_requests_per_minute": True},
        {"run_requests_per_minute": 1.0},
        {"run_requests_per_minute": 601},
        {"uploads_per_hour": "5"},
        {"uploads_per_hour": 0},
        {"uploads_per_hour": 1001},
    ],
)
def test_engine_rejects_unauthorized_delegations(monkeypatch, override):
    key = "separate-engine-test-key-" * 2
    monkeypatch.setenv("ENGINE_SIGNING_KEY", key)
    with pytest.raises(AppError) as denied:
        verify_delegation(fixture_token(key, **override))
    assert denied.value.status_code == 401


def test_invalid_signature_never_confers_account_or_limit(monkeypatch):
    monkeypatch.setenv("ENGINE_SIGNING_KEY", "expected-key-" * 3)
    forged = fixture_token("wrong-signing-key-" * 3, run_requests_per_minute=600)
    assert resolve_access_token_subject(forged) is None
    with pytest.raises(AppError) as denied:
        verify_delegation(forged)
    assert denied.value.status_code == 401


async def test_signed_limits_share_usage_across_refresh_but_not_accounts_or_actions(
    monkeypatch,
):
    key = "isolated-test-engine-" * 2
    monkeypatch.setenv("ENGINE_SIGNING_KEY", key)
    now = 3605
    limiter = RateLimiter(
        InMemoryRateLimitAdapter(clock=lambda: now), identity_hmac_key=b"a" * 32
    )
    app = FastAPI()
    app.add_middleware(
        RateLimitMiddleware,
        limiter=limiter,
        bearer_subject_resolver=resolve_access_token_subject,
    )

    @app.api_route("/{path:path}", methods=["GET", "POST"])
    def endpoint():
        return {"ok": True}

    def headers(uid=17, runs=3):
        token = fixture_token(
            key, uid=uid, run_requests_per_minute=runs, uploads_per_hour=1
        )
        return {"Authorization": f"Bearer {token}", "X-Run-Requests-Per-Minute": "600"}

    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app), base_url="http://local.test"
    ) as client:
        create = "/v1/threads/thread_1/runs"
        upload = "/documents/upload/async"
        for path, remaining in [(create, "2"), (create + "/stream", "1")]:
            result = await client.post(path, headers=headers())
            assert result.status_code == 200
            assert result.headers["RateLimit-Limit"] == "3"
            assert result.headers["RateLimit-Remaining"] == remaining
            assert result.headers["RateLimit-Reset"] == "3660"
        replay = await client.get("/v1/runs/run_a/stream", headers=headers())
        assert replay.headers["RateLimit-Limit"] == "120"
        assert (await client.post(upload, headers=headers())).status_code == 200
        blocked_upload = await client.post(upload, headers=headers())
        assert blocked_upload.status_code == 429
        assert blocked_upload.headers["Retry-After"] == "3595"
        assert (await client.post(create, headers=headers())).status_code == 200
        fourth = await client.post(create, headers=headers())
        assert fourth.status_code == 429
        assert fourth.headers["RateLimit-Remaining"] == "0"
        assert fourth.headers["Retry-After"] == "55"
        assert (await client.post(create, headers=headers(uid=18))).status_code == 200
        assert (await client.post(create, headers=headers(runs=1))).status_code == 429
        raised = await client.post(create, headers=headers(runs=4))
        assert raised.status_code == 200
        assert raised.headers["RateLimit-Remaining"] == "0"
        restored = await client.post(
            create, headers={"Authorization": f"Bearer {fixture_token(key)}"}
        )
        assert restored.headers["RateLimit-Limit"] == "30"
        assert restored.headers["RateLimit-Remaining"] == "25"
        now = 3660
        after_reset = await client.post(create, headers=headers())
        assert after_reset.headers["RateLimit-Remaining"] == "2"
        assert (await client.post(upload, headers=headers())).status_code == 429
    await limiter.close()
