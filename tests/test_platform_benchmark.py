import sys

import pytest

from scripts import benchmark_platform_outbox as benchmark


@pytest.mark.parametrize(
    "bad",
    [
        "",
        "postgresql://127.0.0.1:5432/live",
        "postgresql://other.invalid:5432/storeagent_test",
        "postgresql://127.0.0.1:5432/storeagent_test?host=remote",
        "postgresql://127.0.0.1/storeagent_test",
        "postgresql://127.0.0.1:99999/storeagent_test",
        "mysql://127.0.0.1:5432/storeagent_test",
    ],
)
def test_outbox_benchmark_rejects_unsafe_targets_before_connect(bad, monkeypatch):
    monkeypatch.setenv("TEST_PLATFORM_DATABASE_URL", bad)
    monkeypatch.setattr(sys, "argv", ["benchmark", "--run"])
    monkeypatch.setattr(
        benchmark.psycopg,
        "connect",
        lambda *args, **kwargs: pytest.fail("unexpected database connection"),
    )
    with pytest.raises(SystemExit) as ex:
        benchmark.main()
    assert ex.value.code == 2


def test_outbox_benchmark_percentiles_and_dialect_normalization():
    assert benchmark._percentile(list(range(1, 101)), 0.95) == 95
    assert (
        benchmark._isolated_dsn("postgresql+psycopg2://127.0.0.1:5432/supermew_ci")
        == "postgresql://127.0.0.1:5432/supermew_ci"
    )


def test_outbox_benchmark_requires_explicit_opt_in(monkeypatch):
    monkeypatch.setenv(
        "TEST_PLATFORM_DATABASE_URL", "postgresql://127.0.0.1:5432/storeagent_test"
    )
    monkeypatch.setattr(sys, "argv", ["benchmark"])
    monkeypatch.setattr(
        benchmark.psycopg,
        "connect",
        lambda *args, **kwargs: pytest.fail("unexpected database connection"),
    )
    with pytest.raises(SystemExit):
        benchmark.main()
