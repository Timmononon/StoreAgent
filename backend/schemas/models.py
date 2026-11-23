from __future__ import annotations

from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, SecretStr

from backend.model_control.contracts import (
    ModelProfileRecord,
    ModelRoleRequirement,
)


class ModelSchema(BaseModel):
    model_config = ConfigDict(extra="forbid")


class ModelProfileCreateRequest(ModelSchema):
    display_name: str = Field(min_length=1, max_length=120)
    provider: Literal["openai"] = "openai"
    model_name: str = Field(min_length=1, max_length=160)
    base_url: str = Field(default="", max_length=512)
    timeout_seconds: float = Field(default=30.0, gt=0, le=600)
    supports_stream: bool = True
    supports_structured_output: bool = True
    enabled: bool = True


class ModelConnectionRequest(ModelSchema):
    model_name: str = Field(min_length=1, max_length=160)
    base_url: str = Field(min_length=1, max_length=512)
    api_key: SecretStr = Field(min_length=1, max_length=4096, repr=False)


class ModelConnectionResponse(ModelSchema):
    configured: bool
    model_name: str
    base_url: str


class ModelProfileUpdateRequest(ModelProfileCreateRequest):
    pass


class ModelAssignmentRequest(ModelSchema):
    profile_id: str = Field(pattern=r"^model_[a-f0-9]{32}$")


class ModelDeleteResponse(ModelSchema):
    profile_id: str
    deleted: bool


class ModelControlPlaneResponse(ModelSchema):
    evaluation_connection_model: str | None = None
    schema_version: Literal[1] = 1
    catalog_hash: str
    # 公开配置状态不包含 API Key 原值，管理员界面也只接收此布尔标志。
    api_key_configured: bool
    profiles: tuple[ModelProfileRecord, ...]
    assignments: dict[str, ModelProfileRecord | None]
    requirements: dict[str, ModelRoleRequirement]
