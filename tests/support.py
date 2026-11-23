from __future__ import annotations

from contextlib import contextmanager

from backend.model_control import (
    ModelRole,
    ModelRuntimeSpec,
    build_model_catalog_snapshot,
)


TEST_MODEL_SNAPSHOT = build_model_catalog_snapshot(
    {
        role: ModelRuntimeSpec(
            profile_id=f"model_{index:032x}",
            profile_version=1,
            display_name=f"测试模型 · {role.value}",
            provider="openai",
            model_name=f"{role.value}-model",
            base_url="https://models.test/v1",
            timeout_seconds=15,
            supports_stream=True,
            supports_structured_output=True,
        )
        for index, role in enumerate(ModelRole, 1)
    }
)


class StaticModelControl:
    def runtime_snapshot(
        self,
        *,
        required_roles: frozenset[ModelRole] = frozenset(),
        owner_id: int | None = None,
        for_evaluation: bool = False,
    ):
        missing = required_roles.difference(TEST_MODEL_SNAPSHOT.assignments)
        if missing:
            raise AssertionError(f"测试模型快照缺少角色: {sorted(missing)}")
        return TEST_MODEL_SNAPSHOT


static_model_control = StaticModelControl()


def account_roles(case):
    """A request-independent directory double for durable execution tests."""
    from unittest.mock import patch

    roles = {1: "user", 2: "user"}
    for module in (
        "backend.threads.repository",
        "backend.runs.repository",
        "backend.rag.checkpoint_runner",
    ):
        hook = patch(module + ".current_role", side_effect=roles.__getitem__)
        hook.start()
        case.addCleanup(hook.stop)
    return roles


@contextmanager
def personal_rag_request():
    """A bound request for graph tests that invoke individual production nodes."""
    from backend.rag.runtime_context import bind_rag_runtime_context
    from backend.runs.request_context import RunRequestContext

    context = RunRequestContext.for_sync(
        user_id="reader", thread_id="fixture", owner_id=7, tenant_id="tenant-a"
    )
    try:
        with bind_rag_runtime_context(context) as context_id:
            yield context_id
    finally:
        context.close()
