from __future__ import annotations

import base64
import binascii
from collections.abc import Callable
import json
import os
from uuid import uuid4

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from pydantic import SecretStr
from sqlalchemy import select, text, update
from sqlalchemy.orm import Session

from backend.core.errors import AppError, ErrorCode
from backend.db.models import ModelConnectionVersion
from backend.infra.database import SessionLocal
from backend.model_control.connection_http import connection_base_url
from backend.model_control.contracts import ModelRole, ModelRuntimeSpec


def _unavailable() -> AppError:
    return AppError(
        ErrorCode.MODEL_UNAVAILABLE,
        "模型凭据已移除或暂时不可用。",
        status_code=503,
        category="model",
        stage="credential",
    )


def _cipher(key: SecretStr) -> AESGCM:
    try:
        raw = base64.b64decode(key.get_secret_value(), altchars=b"-_", validate=True)
        if len(raw) != 32:
            raise ValueError
        return AESGCM(raw)
    except (ValueError, binascii.Error):
        raise _unavailable() from None


def _binding(row: ModelConnectionVersion) -> bytes:
    return json.dumps(
        [row.profile_id, row.owner_id, row.base_url, row.model_name],
        ensure_ascii=True,
        separators=(",", ":"),
    ).encode()


class ModelConnections:
    def __init__(self, session_factory: Callable[[], Session] = SessionLocal):
        self._session = session_factory

    @staticmethod
    def _lock(db: Session, owner_id: int | None) -> None:
        # Order save and revocation even when a scope has no rows yet.
        if db.get_bind().dialect.name == "postgresql":
            db.execute(
                text("SELECT pg_advisory_xact_lock(740922, :owner)"),
                {"owner": owner_id or 0},
            )

    @staticmethod
    def _current(db: Session, owner_id: int | None) -> ModelConnectionVersion | None:
        return db.scalar(
            select(ModelConnectionVersion)
            .where(ModelConnectionVersion.owner_id == owner_id)
            .order_by(ModelConnectionVersion.id.desc())
            .limit(1)
        )

    def describe(self, owner_id: int | None) -> dict:
        with self._session() as db:
            row = self._current(db, owner_id)
            if row is None or row.sealed_key is None:
                return {"configured": False, "model_name": "", "base_url": ""}
            return {
                "configured": True,
                "model_name": row.model_name,
                "base_url": row.base_url,
            }

    def save(
        self,
        owner_id: int | None,
        model_name: str,
        base_url: str,
        api_key: SecretStr,
        master_key: SecretStr,
    ) -> dict:
        raw = api_key.get_secret_value().strip()
        name = model_name.strip()
        if (
            not raw
            or len(raw) > 4096
            or not raw.isascii()
            or not all(33 <= ord(c) <= 126 for c in raw)
        ):
            raise AppError(
                ErrorCode.INVALID_REQUEST, "请输入有效的 API Key。", status_code=422
            )
        if not name or len(name) > 160 or not name.isprintable():
            raise AppError(
                ErrorCode.INVALID_REQUEST, "请输入有效的模型名称。", status_code=422
            )
        try:
            endpoint = connection_base_url(base_url)
        except ValueError:
            raise AppError(
                ErrorCode.INVALID_REQUEST,
                "模型地址必须是可解析的公网 HTTPS 地址（443），且不含凭据、查询参数或片段。",
                status_code=422,
            ) from None
        row = ModelConnectionVersion(
            profile_id="model_" + uuid4().hex,
            owner_id=owner_id,
            base_url=endpoint,
            model_name=name,
        )
        nonce = os.urandom(12)
        row.sealed_key = nonce + _cipher(master_key).encrypt(
            nonce, raw.encode(), _binding(row)
        )
        with self._session() as db, db.begin():
            self._lock(db, owner_id)
            db.add(row)
        return {"configured": True, "model_name": name, "base_url": endpoint}

    def clear(self, owner_id: int | None) -> dict:
        with self._session() as db, db.begin():
            self._lock(db, owner_id)
            db.execute(
                update(ModelConnectionVersion)
                .where(
                    ModelConnectionVersion.owner_id == owner_id,
                    ModelConnectionVersion.sealed_key.is_not(None),
                )
                .values(sealed_key=None)
            )
        return {"configured": False, "model_name": "", "base_url": ""}

    def runtime_spec(
        self, owner_id: int | None, timeout: float
    ) -> ModelRuntimeSpec | None:
        with self._session() as db:
            row = self._current(db, owner_id)
            if row is None or row.sealed_key is None:
                return None
            return ModelRuntimeSpec(
                profile_id=row.profile_id,
                profile_version=row.id,
                credential_scope="evaluation" if owner_id is None else "personal",
                display_name=row.model_name,
                model_name=row.model_name,
                timeout_seconds=timeout,
                supports_stream=True,
                supports_structured_output=True,
            )

    def resolve(
        self,
        profile_id: str,
        version: int,
        scope: str,
        role: ModelRole,
        master_key: SecretStr,
    ) -> tuple[str, SecretStr]:
        with self._session() as db:
            row = db.get(ModelConnectionVersion, version)
            if row is None or row.profile_id != profile_id or not row.sealed_key:
                raise _unavailable()
            expected_scope = "evaluation" if row.owner_id is None else "personal"
            if scope != expected_scope or (role == ModelRole.EVALUATOR) != (
                scope == "evaluation"
            ):
                raise _unavailable()
            try:
                sealed = row.sealed_key
                raw = _cipher(master_key).decrypt(
                    sealed[:12], sealed[12:], _binding(row)
                )
            except (ValueError, InvalidTag):
                raise _unavailable() from None
            return row.base_url, SecretStr(raw.decode("ascii"))
