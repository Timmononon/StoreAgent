"""Authentication of calls delegated by the Spring entry point."""

from __future__ import annotations

from dataclasses import dataclass
import os
from typing import Any

import httpx
import jwt

from backend.core.errors import AppError, ErrorCode


@dataclass(frozen=True, slots=True)
class Principal:
    id: int
    username: str
    role: str


def _signing_key() -> str:
    key = os.environ.get("ENGINE_SIGNING_KEY", "")
    if len(key.encode()) < 32:
        raise RuntimeError("ENGINE_SIGNING_KEY is required")
    return key


def _principal(subject: dict[str, Any]) -> Principal:
    uid, name, role = subject.get("id"), subject.get("username"), subject.get("role")
    if (
        type(uid) is not int
        or uid <= 0
        or not isinstance(name, str)
        or not 1 <= len(name) <= 100
        or role not in ("user", "admin")
    ):
        raise ValueError("Invalid account identity")
    return Principal(uid, name, role)


def verify_delegation(token: str) -> Principal:
    try:
        claims = jwt.decode(
            token,
            _signing_key(),
            algorithms=["HS256"],
            issuer="storeagent-identity",
            audience="storeagent-engine",
            options={"require": ["exp", "iat", "jti", "sub", "uid", "role"]},
        )
        if claims["exp"] - claims["iat"] > 35:
            raise ValueError("Delegation lifetime exceeded")
        return _principal(
            {"id": claims["uid"], "username": claims["sub"], "role": claims["role"]}
        )
    except (jwt.InvalidTokenError, ValueError, TypeError) as exc:
        raise AppError(
            ErrorCode.AUTHENTICATION_REQUIRED, "登录已失效", status_code=401
        ) from exc


def resolve_access_token_subject(token: str) -> str | None:
    try:
        return str(verify_delegation(token).id)
    except AppError:
        return None


def current_role(user_id: int) -> str:
    """Durable execution and HITL must recheck the live account before granting tools."""
    port = int(os.environ["DIRECTORY_PORT"])
    if not 0 < port < 65536 or user_id < 1:
        raise ValueError("Invalid account directory settings")
    try:
        with httpx.Client(timeout=3, trust_env=False, follow_redirects=False) as client:
            r = client.get(
                f"http://127.0.0.1:{port}/internal/actors/{user_id}",
                headers={"X-Directory-Key": os.environ["DIRECTORY_KEY"]},
            )
            if r.status_code in (401, 403, 404):
                raise AppError(
                    ErrorCode.PERMISSION_DENIED, "账号已停用或无权访问", status_code=403
                )
            r.raise_for_status()
            actor = _principal(r.json())
            if actor.id != user_id:
                raise ValueError("Directory subject mismatch")
            return actor.role
    except (httpx.HTTPError, ValueError, TypeError) as exc:
        raise AppError(
            ErrorCode.STORAGE_UNAVAILABLE,
            "账号服务不可用",
            status_code=503,
            retryable=True,
        ) from exc
