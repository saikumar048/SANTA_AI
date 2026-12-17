import time
from uuid import uuid4

import jwt
import pytest
from fastapi.testclient import TestClient
from pydantic import ValidationError

from santa.auth.tokens import InvalidTokenError, TokenService
from santa.main import create_app
from tests.conftest import bearer, make_settings, pair
from tests.fakes import FakeLLM


def register(client: TestClient, code: str) -> int:
    body = {"grant": "register", "device_id": str(uuid4()), "pairing_code": code}
    return client.post("/v1/auth/device", json=body).status_code


def test_pairing_issues_working_tokens(client: TestClient) -> None:
    tokens = pair(client)
    assert tokens["expires_in"] == 900
    response = client.get("/v1/config", headers=bearer(tokens["access_token"]))
    assert response.status_code == 200
    assert response.json()["protocol_version"] == "1"


def test_wrong_code_is_rejected_then_throttled(client: TestClient) -> None:
    assert [register(client, "wrong") for _ in range(6)] == [401] * 5 + [429]
    assert register(client, "test-pairing-code") == 429


def test_refresh_returns_new_tokens_for_same_device(client: TestClient) -> None:
    device = str(uuid4())
    body = {"grant": "refresh", "refresh_token": pair(client, device)["refresh_token"]}
    refreshed = client.post("/v1/auth/device", json=body)
    assert refreshed.status_code == 200
    claims = jwt.decode(refreshed.json()["access_token"], options={"verify_signature": False})
    assert claims["sub"] == device


def test_access_token_cannot_refresh(client: TestClient) -> None:
    body = {"grant": "refresh", "refresh_token": pair(client)["access_token"]}
    assert client.post("/v1/auth/device", json=body).status_code == 401


def test_refresh_token_is_not_an_access_token(client: TestClient) -> None:
    headers = bearer(pair(client)["refresh_token"])
    assert client.get("/v1/config", headers=headers).status_code == 401


def test_config_requires_token(client: TestClient) -> None:
    assert client.get("/v1/config").status_code == 401


def test_expired_forged_and_unsigned_tokens_are_rejected() -> None:
    service = TokenService(make_settings())
    device = uuid4()
    now = int(time.time())
    claims = {"iss": "santa-backend", "sub": str(device), "use": "access", "iat": now - 9}
    expired = jwt.encode(
        {**claims, "exp": now - 1}, make_settings().jwt_secret.get_secret_value(), "HS256"
    )
    forged = jwt.encode({**claims, "exp": now + 99}, "another-secret-" + "x" * 32, "HS256")
    unsigned = jwt.encode({**claims, "exp": now + 99}, None, "none")
    for token in (expired, forged, unsigned, "garbage", ""):
        with pytest.raises(InvalidTokenError):
            service.verify(token, "access")


def test_weak_or_missing_secrets_stop_startup() -> None:
    with pytest.raises(ValidationError) as error:
        make_settings(jwt_secret="short-secret")
    assert "short-secret" not in str(error.value)
    with pytest.raises(ValidationError):
        make_settings(pairing_code="")


def test_health_reports_missing_key_without_auth() -> None:
    with TestClient(create_app(make_settings())) as client:
        body = client.get("/health").json()
    assert body["status"] == "ok"
    assert body["llm_configured"] is False


def test_secrets_never_reach_logs(capsys: pytest.CaptureFixture[str]) -> None:
    with TestClient(create_app(make_settings(), FakeLLM())) as client:
        register(client, "guess-attempt-value")
        tokens = pair(client)
    logs = capsys.readouterr().out
    assert "device_paired" in logs
    for secret in ("guess-attempt-value", "test-pairing-code", *map(str, tokens.values())):
        if secret != "900":
            assert secret not in logs
