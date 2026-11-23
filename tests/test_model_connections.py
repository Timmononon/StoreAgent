from __future__ import annotations

import asyncio
import base64
from types import SimpleNamespace

import httpx
import pytest
from pydantic import SecretStr
from fastapi import FastAPI
from fastapi.testclient import TestClient
from sqlalchemy import create_engine, select
from sqlalchemy.orm import sessionmaker
from sqlalchemy.pool import StaticPool

from backend.agent.models import ModelRegistry
from backend.api.routes.models import get_model_control_service, router
from backend.auth.principal import Principal
from backend.core.errors import AppError, install_exception_handlers
from backend.core.settings import ModelSettings
from backend.db.models import Base, ModelConnectionVersion, User
from backend.infra.auth import get_current_user
from backend.model_control import ModelControlRepository, ModelControlService, ModelRole
from backend.model_control.connection_http import _pin
from backend.web_research.url_policy import SystemWebDnsResolver


@pytest.fixture
def setup_connections(monkeypatch):
    monkeypatch.setattr(
        SystemWebDnsResolver, "resolve", lambda *a, **kw: ("93.184.216.34",)
    )
    engine = create_engine(
        "sqlite://", connect_args={"check_same_thread": False}, poolclass=StaticPool
    )
    Base.metadata.create_all(engine)
    factory = sessionmaker(engine, expire_on_commit=False)
    with factory.begin() as db:
        db.add_all(
            [
                User(id=1, username="alice"),
                User(id=2, username="bob"),
                User(id=3, username="admin"),
            ]
        )
    settings = SimpleNamespace(
        models=ModelSettings(
            _env_file=None,
            MODEL_CREDENTIAL_KEY=base64.urlsafe_b64encode(b"k" * 32).decode(),
            ARK_API_KEY="platform-test-only",
            BASE_URL="https://platform.vendor.net/v1",
            MODEL="default",
            FAST_MODEL="fast",
            GRADE_MODEL="grade",
            EVALUATION_MODEL="judge",
        )
    )
    service = ModelControlService(ModelControlRepository(factory), settings=settings)
    service.ensure_environment_defaults()
    app = FastAPI()
    install_exception_handlers(app)
    app.include_router(router)
    actor = {"user": Principal(1, "alice", "user")}
    app.dependency_overrides[get_current_user] = lambda: actor["user"]
    app.dependency_overrides[get_model_control_service] = lambda: service
    with TestClient(app) as client:
        yield client, service, actor, factory
    engine.dispose()


def payload(name):
    return {
        "model_name": name,
        "base_url": f"https://{name}.vendor.net/v1",
        "api_key": f"fixture-{name}-key",
    }


def test_accounts_and_admin_judge_are_separate_and_frozen(setup_connections):
    client, service, actor, factory = setup_connections
    me = "/v1/models/me/connection"
    judge = "/v1/models/evaluation/connection"
    assert not client.get(me).json()["configured"]
    for method in ("get", "put", "delete"):
        args = {"json": payload("intruder")} if method == "put" else {}
        assert getattr(client, method)(judge, **args).status_code == 403
    for extra in (
        {"owner_id": 2},
        {"role": "evaluator"},
        {"evaluation_api_key": "private-marker"},
    ):
        rejected = client.put(me, json={**payload("alice"), **extra})
        assert rejected.status_code == 422 and "private-marker" not in rejected.text
    assert (
        client.put(
            "/v1/models/assignments/evaluator", json={"profile_id": "model_" + "a" * 32}
        ).status_code
        == 403
    )
    saved = client.put(me, json=payload("alice"))
    assert saved.status_code == 200 and set(saved.json()) == {
        "configured",
        "model_name",
        "base_url",
    }
    first = service.runtime_snapshot(owner_id=1)
    assert (
        service.runtime_snapshot(owner_id=2).catalog_hash
        == service.runtime_snapshot().catalog_hash
    )
    assert set(first.assignments) == {
        ModelRole.ANSWER,
        ModelRole.FAST,
        ModelRole.GRADER,
    }
    assert all(x.model_name == "alice" for x in first.assignments.values())
    assert (
        "vendor.net" not in first.model_dump_json()
        and "fixture-" not in first.model_dump_json()
    )
    vault = service.repository.connections
    key = service.settings.models.credential_key
    spec = first.require(ModelRole.ANSWER)

    def read_first():
        return vault.resolve(
            spec.profile_id, spec.profile_version, "personal", ModelRole.ANSWER, key
        )[1].get_secret_value()

    with factory() as db:
        sealed = db.scalars(select(ModelConnectionVersion.sealed_key)).one()
        assert b"fixture-alice-key" not in sealed
    assert client.put(me, json=payload("updated")).status_code == 200
    assert (
        read_first() == "fixture-alice-key"
        and service.runtime_snapshot(owner_id=1).require("answer").model_name
        == "updated"
    )
    actor["user"] = Principal(2, "bob", "user")
    assert client.get(me).json()["configured"] is False
    assert (
        service.runtime_snapshot(owner_id=2).require("answer").model_name == "default"
    )
    assert client.put(me, json=payload("bob")).status_code == 200
    actor["user"] = Principal(3, "admin", "admin")
    assert client.put(judge, json=payload("score")).status_code == 200
    es = service.runtime_snapshot(for_evaluation=True)
    assert (
        es.require("evaluator").model_name == "score"
        and es.require("answer").model_name == "default"
    )
    assert not client.get(me).json()["configured"]
    with pytest.raises(AppError):
        vault.resolve(
            spec.profile_id, spec.profile_version, "personal", ModelRole.EVALUATOR, key
        )
    actor["user"] = Principal(1, "alice", "user")
    assert client.delete(me).status_code == 200
    with pytest.raises(AppError):
        read_first()
    assert (
        service.runtime_snapshot(owner_id=1).require("answer").model_name == "default"
    )
    assert service.runtime_snapshot(owner_id=2).require("answer").model_name == "bob"
    assert (
        service.runtime_snapshot(for_evaluation=True).require("evaluator").model_name
        == "score"
    )


def test_actual_sdk_only_sends_bound_key_over_pinned_sync_and_async_transport(
    setup_connections, monkeypatch
):
    client, service, actor, _ = setup_connections
    assert client.put("/v1/models/me/connection", json=payload("alpha")).is_success
    first = service.runtime_snapshot(owner_id=1)
    actor["user"] = Principal(2, "bob", "user")
    assert client.put("/v1/models/me/connection", json=payload("beta")).is_success
    second = service.runtime_snapshot(owner_id=2)
    calls = []

    monkeypatch.setenv(
        "OPENAI_CUSTOM_HEADERS",
        "X-Server-Only: private-fixture\nAuthorization: Bearer platform-header-fixture",
    )

    def reply(request):
        assert "x-server-only" not in request.headers
        calls.append(
            (
                request.url.host,
                request.headers["host"],
                request.extensions["sni_hostname"],
                request.headers["authorization"],
            )
        )
        return httpx.Response(
            200,
            request=request,
            json={
                "id": "test",
                "object": "chat.completion",
                "created": 1,
                "model": "fixture",
                "choices": [
                    {
                        "index": 0,
                        "message": {"role": "assistant", "content": "ok"},
                        "finish_reason": "stop",
                    }
                ],
            },
        )

    monkeypatch.setattr(
        httpx.HTTPTransport, "handle_request", lambda self, request: reply(request)
    )

    async def async_reply(self, request):
        return reply(request)

    monkeypatch.setattr(httpx.AsyncHTTPTransport, "handle_async_request", async_reply)
    registry = ModelRegistry(
        settings=service.settings, connections=service.repository.connections
    )
    assert registry.get("answer", snapshot=first).invoke("test").content == "ok"
    assert (
        asyncio.run(registry.get("fast", snapshot=second).ainvoke("test")).content
        == "ok"
    )
    assert calls == [
        (
            "93.184.216.34",
            name + ".vendor.net",
            name + ".vendor.net",
            "Bearer fixture-" + name + "-key",
        )
        for name in ("alpha", "beta")
    ]


def test_address_policy_rechecks_dns_and_rejects_cross_origin_or_private_targets(
    setup_connections, monkeypatch
):
    client, *_ = setup_connections
    for url in (
        "http://93.184.216.34/v1",
        "https://127.0.0.1",
        "https://[::1]",
        "https://api.vendor.net:8000",
        "https://alice:pass@api.vendor.net",
        "https://api.vendor.net/v1?token=private-marker",
    ):
        r = client.put(
            "/v1/models/me/connection", json={**payload("alice"), "base_url": url}
        )
        assert r.status_code == 422 and "private-marker" not in r.text
    with pytest.raises(httpx.ConnectError):
        _pin(
            httpx.Request("POST", "https://elsewhere.vendor.net/v1"),
            "a.vendor.net",
            SecretStr("fixture"),
        )
    monkeypatch.setattr(
        SystemWebDnsResolver, "resolve", lambda *a, **kw: ("127.0.0.1",)
    )
    with pytest.raises(httpx.ConnectError):
        _pin(
            httpx.Request("POST", "https://a.vendor.net/v1"),
            "a.vendor.net",
            SecretStr("fixture"),
        )
