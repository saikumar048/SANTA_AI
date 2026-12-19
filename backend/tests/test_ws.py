"""WebSocket flow, against a FAKE LLM client. No Claude call is made here."""

import asyncio
import time
from typing import Any
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
from starlette.testclient import WebSocketDenialResponse, WebSocketTestSession
from starlette.websockets import WebSocketDisconnect

from santa.llm.base import LLMError
from santa.main import create_app
from santa.protocol import ErrorCode
from tests.conftest import bearer, make_settings, pair
from tests.fakes import FakeLLM


def user_text(text: str = "hello", session: str | None = None, **payload: Any) -> dict[str, Any]:
    return {
        "protocol_version": "1",
        "message_id": str(uuid4()),
        "session_id": session or str(uuid4()),
        "type": "user_text",
        "timestamp": "2026-01-01T00:00:00Z",
        "payload": {"text": text, "language_preference": "auto", "prior_turns": 0, **payload},
    }


def connect(client: TestClient, token: str | None = None) -> WebSocketTestSession:
    token = token or pair(client)["access_token"]
    return client.websocket_connect("/v1/ws", headers=bearer(token))


def receive(ws: WebSocketTestSession) -> dict[str, Any]:
    """The next message other than language_info, which test_language_info_comes_first covers."""
    while (message := ws.receive_json())["type"] == "language_info":
        pass
    return message


def read_reply(ws: WebSocketTestSession) -> tuple[list[dict[str, Any]], dict[str, Any]]:
    deltas = []
    while (message := receive(ws))["type"] == "assistant_text_delta":
        deltas.append(message)
    return deltas, message


def wait_until(condition: Any) -> None:
    deadline = time.monotonic() + 5
    while not condition():
        assert time.monotonic() < deadline, "timed out"
        time.sleep(0.01)


@pytest.mark.parametrize("headers", [{}, bearer("garbage"), {"Authorization": "Basic abc"}])
def test_handshake_without_valid_token_is_401(client: TestClient, headers: dict[str, str]) -> None:
    with (
        pytest.raises(WebSocketDenialResponse) as denied,
        client.websocket_connect("/v1/ws", headers=headers),
    ):
        pass
    assert denied.value.status_code == 401


def test_token_in_query_string_is_not_accepted(client: TestClient) -> None:
    token = pair(client)["access_token"]
    with (
        pytest.raises(WebSocketDenialResponse),
        client.websocket_connect(f"/v1/ws?token={token}"),
    ):
        pass


def test_reply_streams_in_order_then_completes(client: TestClient) -> None:
    sent = user_text()
    with connect(client) as ws:
        ws.send_json(sent)
        deltas, done = read_reply(ws)
    assert [d["payload"]["text"] for d in deltas] == ["Hel", "lo ", "there"]
    assert [d["payload"]["index"] for d in deltas] == [0, 1, 2]
    assert done["type"] == "assistant_done"
    assert done["payload"] == {
        "reply_to": sent["message_id"],
        "text": "Hello there",
        "stop_reason": "complete",
        "context_reset": False,
        "reply_language": "en",
    }
    assert done["session_id"] == sent["session_id"]


def test_telugu_survives_the_round_trip(client: TestClient, llm: FakeLLM) -> None:
    llm.chunks = ["నమ", "స్కారం"]
    with connect(client) as ws:
        ws.send_json(user_text("నువ్వు ఎలా ఉన్నావు?"))
        _, done = read_reply(ws)
    assert llm.calls[0][1][-1].text == "నువ్వు ఎలా ఉన్నావు?"
    assert done["payload"]["text"] == "నమస్కారం"


def test_history_is_kept_per_session_across_reconnects(client: TestClient, llm: FakeLLM) -> None:
    token = pair(client)["access_token"]
    session = str(uuid4())
    with connect(client, token) as ws:
        ws.send_json(user_text("first", session))
        read_reply(ws)
    with connect(client, token) as ws:
        ws.send_json(user_text("second", session, prior_turns=1))
        _, done = read_reply(ws)
        ws.send_json(user_text("other"))
        read_reply(ws)
    assert [m.text for m in llm.calls[1][1]] == ["first", "Hello there", "second"]
    assert [m.text for m in llm.calls[2][1]] == ["other"]
    assert done["payload"]["context_reset"] is False


def test_another_device_cannot_read_a_session(client: TestClient, llm: FakeLLM) -> None:
    session = str(uuid4())
    for text in ("private", "spying"):
        with connect(client) as ws:  # pairs a new device each time
            ws.send_json(user_text(text, session))
            read_reply(ws)
    assert [m.text for m in llm.calls[1][1]] == ["spying"]


def test_lost_context_is_reported_once(client: TestClient) -> None:
    session = str(uuid4())
    with connect(client) as ws:
        ws.send_json(user_text("a", session, prior_turns=3))
        first = read_reply(ws)[1]
        ws.send_json(user_text("b", session, prior_turns=4))
        second = read_reply(ws)[1]
    assert first["payload"]["context_reset"] is True
    assert second["payload"]["context_reset"] is False


def test_resending_a_finished_message_replays_without_a_second_llm_call(
    client: TestClient, llm: FakeLLM
) -> None:
    token = pair(client)["access_token"]
    message = user_text()
    with connect(client, token) as ws:
        ws.send_json(message)
        original = read_reply(ws)[1]
    with connect(client, token) as ws:
        ws.send_json(message)
        deltas, replay = read_reply(ws)
    assert deltas == []
    assert replay["payload"] == original["payload"]
    assert len(llm.calls) == 1


def test_disconnect_mid_reply_cancels_and_resend_restarts(client: TestClient, llm: FakeLLM) -> None:
    token = pair(client)["access_token"]
    message = user_text()
    llm.gate = asyncio.Event()
    with connect(client, token) as ws:
        ws.send_json(message)
        assert receive(ws)["type"] == "assistant_text_delta"
    wait_until(lambda: llm.cancelled == 1)
    llm.gate = None
    with connect(client, token) as ws:
        ws.send_json(message)
        deltas, done = read_reply(ws)
    assert deltas[0]["payload"]["index"] == 0
    assert done["payload"]["text"] == "Hello there"
    assert len(llm.calls[1][1]) == 1, "the cancelled turn must leave no history behind"


def test_resend_on_new_connection_takes_over_a_stuck_one(client: TestClient, llm: FakeLLM) -> None:
    token = pair(client)["access_token"]
    message = user_text()
    llm.gate = asyncio.Event()
    with connect(client, token) as old:
        old.send_json(message)
        receive(old)
        llm.gate = None
        with connect(client, token) as new:
            new.send_json(message)
            assert read_reply(new)[1]["payload"]["text"] == "Hello there"
    assert llm.cancelled == 1


def test_ping_is_answered_and_second_message_is_busy_mid_reply(
    client: TestClient, llm: FakeLLM
) -> None:
    llm.gate = asyncio.Event()
    session = str(uuid4())
    ping = {**user_text(session=session), "type": "ping", "payload": {}}
    with connect(client) as ws:
        ws.send_json(user_text(session=session))
        receive(ws)
        ws.send_json(ping)
        pong = ws.receive_json()
        ws.send_json(user_text("impatient", session))
        busy = ws.receive_json()
    assert pong["type"] == "pong"
    assert pong["payload"]["reply_to"] == ping["message_id"]
    assert busy["payload"]["code"] == "busy"


def test_back_to_back_turns_are_never_busy(client: TestClient) -> None:
    session = str(uuid4())
    with connect(client) as ws:
        for turn in range(50):
            ws.send_json(user_text(session=session, prior_turns=turn))
            assert read_reply(ws)[1]["type"] == "assistant_done"


def test_missing_api_key_gives_an_error_and_no_reply() -> None:
    with TestClient(create_app(make_settings())) as client, connect(client) as ws:
        ws.send_json(user_text())
        error = receive(ws)
    assert error["type"] == "error"
    assert error["payload"]["code"] == "llm_not_configured"
    assert "ANTHROPIC_API_KEY" in error["payload"]["message"]


def test_llm_failure_mid_stream_is_reported_and_not_remembered(
    client: TestClient, llm: FakeLLM
) -> None:
    session = str(uuid4())
    llm.error = LLMError(ErrorCode.LLM_UNAVAILABLE, "down", retryable=True)
    with connect(client) as ws:
        ws.send_json(user_text("one", session))
        deltas, error = read_reply(ws)
        llm.error = None
        ws.send_json(user_text("two", session))
        done = read_reply(ws)[1]
    assert len(deltas) == 1
    assert (error["payload"]["code"], error["payload"]["retryable"]) == ("llm_unavailable", True)
    assert done["type"] == "assistant_done"
    assert [m.text for m in llm.calls[1][1]] == ["two"]


@pytest.mark.parametrize(
    ("change", "code"),
    [
        ({"protocol_version": "2"}, "unsupported_protocol_version"),
        ({"type": "tool_result"}, "unsupported_type"),
        ({"type": "nonsense"}, "invalid_message"),
        ({"type": "assistant_done"}, "invalid_message"),
        ({"payload": {"text": ""}}, "invalid_message"),
        ({"surprise": 1}, "invalid_message"),
    ],
)
def test_bad_messages_get_an_error_and_keep_the_connection(
    client: TestClient, change: dict[str, Any], code: str
) -> None:
    bad = {**user_text(), **change}
    with connect(client) as ws:
        ws.send_json(bad)
        error = ws.receive_json()
        assert error["payload"]["code"] == code
        assert error["payload"]["reply_to"] == bad["message_id"]
        ws.send_text("not json")
        assert ws.receive_json()["payload"]["code"] == "invalid_message"
        ws.send_json(user_text())
        assert read_reply(ws)[1]["type"] == "assistant_done"


def test_too_long_message_is_rejected(llm: FakeLLM) -> None:
    app = create_app(make_settings(max_message_chars=5), llm)
    with TestClient(app) as client, connect(client) as ws:
        ws.send_json(user_text("123456"))
        assert ws.receive_json()["payload"]["code"] == "message_too_long"
    assert llm.calls == []


def test_expired_token_closes_an_open_connection(llm: FakeLLM) -> None:
    app = create_app(make_settings(access_token_seconds=1), llm)
    with TestClient(app) as client, connect(client) as ws:
        time.sleep(1.1)
        ws.send_json(user_text())
        assert ws.receive_json()["payload"]["code"] == "auth_expired"
        with pytest.raises(WebSocketDisconnect) as closed:
            ws.receive_json()
    assert closed.value.code == 4401
    assert llm.calls == []


def test_message_text_is_never_logged(llm: FakeLLM, capsys: pytest.CaptureFixture[str]) -> None:
    # The app is built here, not in a fixture, so its log handler writes to this capture.
    with TestClient(create_app(make_settings(), llm)) as client, connect(client) as ws:
        ws.send_json(user_text("my-private-sentence"))
        read_reply(ws)
        ws.send_json({**user_text("my-private-sentence"), "surprise": 1})
        ws.receive_json()
    logs = capsys.readouterr().out
    assert "turn_completed" in logs
    assert "my-private-sentence" not in logs
    assert "Hello there" not in logs


def test_language_preference_changes_the_instructions(client: TestClient, llm: FakeLLM) -> None:
    with connect(client) as ws:
        for preference in ("auto", "te"):
            ws.send_json(user_text(language_preference=preference))
            read_reply(ws)
    auto, telugu = (system for system, _ in llm.calls)
    assert "# Language preference" not in auto
    assert "Reply in Telugu whatever language" in telugu


def test_history_is_trimmed_to_the_limit(llm: FakeLLM) -> None:
    session = str(uuid4())
    app = create_app(make_settings(max_history_turns=2), llm)
    with TestClient(app) as client, connect(client) as ws:
        for turn in range(5):
            ws.send_json(user_text(f"m{turn}", session, prior_turns=turn))
            assert read_reply(ws)[1]["payload"]["context_reset"] is False
    assert [m.text for m in llm.calls[-1][1] if m.role == "user"] == ["m2", "m3", "m4"]


@pytest.mark.parametrize(
    ("text", "language", "script", "mixed"),
    [
        ("naaku oka alarm set cheyyi", "te", "Latn", True),
        ("నువ్వు ఎలా ఉన్నావు?", "te", "Telu", False),
        ("what is the time", "en", "Latn", False),
    ],
)
def test_language_info_comes_first(
    client: TestClient, text: str, language: str, script: str, mixed: bool
) -> None:
    sent = user_text(text)
    with connect(client) as ws:
        ws.send_json(sent)
        info = ws.receive_json()
        assert ws.receive_json()["type"] == "assistant_text_delta"
    assert info["type"] == "language_info"
    confidence = info["payload"].pop("confidence")
    assert 0.6 <= confidence <= 1
    assert info["payload"] == {
        "reply_to": sent["message_id"],
        "language": language,
        "script": script,
        "code_mixed": mixed,
    }


@pytest.mark.parametrize(
    ("reply", "tag"),
    [
        ("నమస్కారం", "te"),
        ("Sare, nenu cheppanu", "te-Latn"),
        ("Hello there", "en"),
        ("Zzyzx", "te-Latn"),  # Unrecognizable, so the user's language decides.
        ("👍", None),
    ],
)
def test_reply_language_tag(client: TestClient, llm: FakeLLM, reply: str, tag: str | None) -> None:
    llm.chunks = [reply]
    with connect(client) as ws:
        ws.send_json(user_text("naaku oka joke cheppu"))
        assert read_reply(ws)[1]["payload"]["reply_language"] == tag


def test_romanized_input_and_script_setting_change_the_instructions(
    client: TestClient, llm: FakeLLM
) -> None:
    with connect(client) as ws:
        for payload in (
            {},
            {"reply_script": "native"},
            {"reply_script": "native", "language_preference": "en"},
        ):
            ws.send_json(user_text("naaku oka joke cheppu please", **payload))
            read_reply(ws)
    match, native, english = (system for system, _ in llm.calls)
    assert "looks like Telugu mixed with English, written in Latin letters" in match
    assert "# Script preference" not in match
    assert "in their own scripts" in native
    assert "# Script preference" not in english


def test_phase_1_app_without_reply_script_still_works(client: TestClient) -> None:
    sent = user_text()
    assert "reply_script" not in sent["payload"]
    with connect(client) as ws:
        ws.send_json(sent)
        assert read_reply(ws)[1]["type"] == "assistant_done"


def test_busy_provider_is_retried_then_explained(
    client: TestClient, llm: FakeLLM, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr("santa.llm.retry._FIRST_DELAY_SECONDS", 0)
    llm.busy_times = 2
    with connect(client) as ws:
        ws.send_json(user_text())
        assert read_reply(ws)[1]["payload"]["text"] == "Hello there"
        assert len(llm.calls) == 3
        llm.busy_times = 3
        ws.send_json(user_text())
        error = read_reply(ws)[1]
    assert error["type"] == "error"
    assert error["payload"]["code"] == "llm_unavailable"
    assert "busy right now" in error["payload"]["message"]
    assert error["payload"]["retryable"] is True
