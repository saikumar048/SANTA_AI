from collections.abc import Iterator
from typing import Any
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient

from santa.core.config import Settings
from santa.main import create_app
from tests.fakes import FakeLLM

PAIRING_CODE = "test-pairing-code"


def make_settings(**overrides: Any) -> Settings:
    values: dict[str, Any] = {
        "ANTHROPIC_API_KEY": None,
        "XAI_API_KEY": None,
        "GEMINI_API_KEY": None,
        "OPENROUTER_API_KEY": None,
        "llm_model": "claude-test-model",
        "jwt_secret": "unit-test-signing-value-0123456789abcdef",
        "pairing_code": PAIRING_CODE,
        **overrides,
    }
    return Settings(_env_file=None, **values)


@pytest.fixture(autouse=True)
def _clean_env(request: pytest.FixtureRequest, monkeypatch: pytest.MonkeyPatch) -> None:
    """Tests must never pick up a developer's real key or settings. Live tests may."""
    import os

    if request.node.get_closest_marker("live"):
        return
    for name in list(os.environ):
        if (
            name.startswith(("SANTA_", "ANTHROPIC_", "XAI_", "GEMINI_", "GOOGLE_", "OPENROUTER_"))
            and name != "SANTA_LIVE_TEST"
        ):
            monkeypatch.delenv(name)


@pytest.fixture
def llm() -> FakeLLM:
    return FakeLLM()


@pytest.fixture
def client(llm: FakeLLM) -> Iterator[TestClient]:
    with TestClient(create_app(make_settings(), llm)) as test_client:
        yield test_client


def pair(client: TestClient, device_id: str | None = None) -> dict[str, Any]:
    response = client.post(
        "/v1/auth/device",
        json={
            "grant": "register",
            "device_id": device_id or str(uuid4()),
            "pairing_code": PAIRING_CODE,
        },
    )
    assert response.status_code == 200, response.text
    return response.json()


def bearer(token: str) -> dict[str, str]:
    return {"Authorization": f"Bearer {token}"}
