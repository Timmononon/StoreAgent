"""Bind Spring's immutable account ID to the PostgreSQL business-owner reference."""

from __future__ import annotations

from collections.abc import Generator
from fastapi import Depends
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.orm import Session

from backend.core.settings import get_settings
from backend.documents.ownership import default_library_name, ensure_library
from backend.auth.principal import Principal, verify_delegation
from backend.core.errors import AppError, ErrorCode
from backend.db.models import User
from backend.infra.database import SessionLocal

bearer = HTTPBearer(auto_error=False)


def get_db() -> Generator[Session, None, None]:
    with SessionLocal() as db:
        yield db


def get_current_user(
    credential: HTTPAuthorizationCredentials | None = Depends(bearer),
    db: Session = Depends(get_db),
) -> Principal:
    if credential is None:
        raise AppError(ErrorCode.AUTHENTICATION_REQUIRED, "请先登录", status_code=401)
    actor = verify_delegation(credential.credentials)
    stored = db.get(User, actor.id)
    if stored is None:
        db.execute(
            insert(User)
            .values(id=actor.id, username=actor.username)
            .on_conflict_do_nothing()
        )
        stored = db.get(User, actor.id)
        if stored is not None and stored.username == actor.username:
            ensure_library(
                db,
                tenant_id=get_settings().app.default_tenant_id,
                owner_id=actor.id,
                name=default_library_name(),
            )
            db.commit()
    if stored is None or stored.username != actor.username:
        raise AppError(ErrorCode.PERMISSION_DENIED, "账号归属校验失败", status_code=403)
    return actor


def require_admin(current_user: Principal = Depends(get_current_user)) -> Principal:
    if current_user.role != "admin":
        raise AppError(ErrorCode.PERMISSION_DENIED, "管理员权限不足", status_code=403)
    return current_user
