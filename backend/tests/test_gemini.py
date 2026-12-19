"""GeminiClient against stubbed Gemini HTTP responses. Only test_live_gemini calls Google,
and only when SANTA_LIVE_TEST=1, SANTA_LLM_PROVIDER=gemini and GEMINI_API_KEY are set."""

import json
import os
from collections.abc import Callable
from typing import Any
from uuid import uuid4

import httpx
import pytest
from fastapi.testclient import TestClient
from pydantic import ValidationError

from santa.core.config import Settings
from santa.llm.base import ChatMessage, Completed, LLMError, TextDelta
from santa.llm.factory import create_llm
from santa.llm.gemini import API_REVISION, GeminiClient
from santa.main import create_app
from santa.protocol import ErrorCode, StopReason
from tests.conftest import bearer, make_settings, pair

TEST_KEY = "gemini-unit-test-key-not-real"
HISTORY = [ChatMessage("user", "hi"), ChatMessage("assistant", "yo"), ChatMessage("user", "ok")]


def gemini_settings(**overrides: Any) -> Settings:
    values: dict[str, Any] = {
        "llm_provider": "gemini",
        "llm_model": "gemini-4-hydrogen",
        "GEMINI_API_KEY": TEST_KEY,
        **overrides,
    }
    return make_settings(**values)


def frame(event: dict[str, Any]) -> str:
    return f"event: {event['event_type']}\ndata: {json.dumps(event)}\n\n"


def stream_body(texts: list[str], status: str = "completed", done: bool = True) -> str:
    """Shaped like the example in Google's "Streaming interactions" guide."""
    events: list[dict[str, Any]] = [
        {
            "event_type": "interaction.created",
            "interaction": {"id": "v1_x", "status": "in_progress", "model": "gemini-4-hydrogen"},
        },
        {"event_type": "interaction.status_update", "status": "in_progress"},
        {"event_type": "step.start", "index": 0, "step": {"type": "thought"}},
        {"event_type": "step.delta", "index": 0, "delta": {"type": "thought_signature"}},
        {
            "event_type": "step.delta",
            "index": 0,
            "delta": {"type": "thought_summary", "content": {"type": "text", "text": "hmm"}},
        },
        # A text delta in a thought step must not reach the user.
        {"event_type": "step.delta", "index": 0, "delta": {"type": "text", "text": "secret"}},
        {"event_type": "step.stop", "index": 0},
        {"event_type": "step.start", "index": 1, "step": {"type": "model_output"}},
        *(
            {"event_type": "step.delta", "index": 1, "delta": {"type": "text", "text": t}}
            for t in texts
        ),
        {"event_type": "step.stop", "index": 1},
        {
            "event_type": "interaction.completed",
            "interaction": {
                "id": "v1_x",
                "status": status,
                "usage": {"total_input_tokens": 11, "total_output_tokens": 90},
            },
        },
    ]
    return "".join(map(frame, events)) + ("event: done\ndata: [DONE]\n\n" if done else "")


Handler = Callable[[httpx.Request], httpx.Response]


def sse(body: str) -> Handler:
    def handler(_: httpx.Request) -> httpx.Response:
        return httpx.Response(200, text=body, headers={"content-type": "text/event-stream"})

    return handler


def client(handler: Handler, **settings: Any) -> GeminiClient:
    http = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    return GeminiClient(gemini_settings(**settings), http)


async def collect(gemini: GeminiClient) -> list[TextDelta | Completed]:
    return [event async for event in gemini.stream_reply("SYSTEM", HISTORY)]


async def test_request_follows_the_interactions_api() -> None:
    seen: list[httpx.Request] = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(request)
        return sse(stream_body(["ok"]))(request)

    await collect(client(handler, llm_effort="low", llm_max_tokens=900))
    request = seen[0]
    assert str(request.url) == "https://generativelanguage.googleapis.com/v1beta/interactions"
    assert request.headers["x-goog-api-key"] == TEST_KEY
    assert request.headers["api-revision"] == API_REVISION
    assert "authorization" not in request.headers
    assert TEST_KEY not in str(request.url)
    assert json.loads(request.content) == {
        "model": "gemini-4-hydrogen",
        "system_instruction": "SYSTEM",
        "input": [
            {"type": "user_input", "content": [{"type": "text", "text": "hi"}]},
            {"type": "model_output", "content": [{"type": "text", "text": "yo"}]},
            {"type": "user_input", "content": [{"type": "text", "text": "ok"}]},
        ],
        "stream": True,
        "store": False,
        "generation_config": {"max_output_tokens": 900, "thinking_level": "low"},
    }


async def test_thinking_level_is_omitted_when_unset() -> None:
    seen: list[httpx.Request] = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(request)
        return sse(stream_body(["ok"]))(request)

    await collect(client(handler))
    assert json.loads(seen[0].content)["generation_config"] == {"max_output_tokens": 16000}


@pytest.mark.parametrize("done", [True, False], ids=["done-sentinel", "no-sentinel"])
async def test_answer_text_streams_and_thinking_is_not_shown(done: bool) -> None:
    events = await collect(client(sse(stream_body(["నమ", "స్కారం"], done=done))))
    assert events == [
        TextDelta("నమ"),
        TextDelta("స్కారం"),
        Completed(StopReason.COMPLETE, "gemini-4-hydrogen", 11, 90),
    ]


async def test_incomplete_interaction_is_truncated() -> None:
    events = await collect(client(sse(stream_body(["cut"], status="incomplete"))))
    assert events[-1] == Completed(StopReason.TRUNCATED, "gemini-4-hydrogen", 11, 90)


@pytest.mark.parametrize(
    "body",
    [
        stream_body(["half"], status="failed"),
        stream_body(["half"], status="cancelled"),
        stream_body(["half"], status="requires_action"),
        frame({"event_type": "step.start", "index": 0, "step": {"type": "model_output"}})
        + frame({"event_type": "step.delta", "index": 0, "delta": {"type": "text", "text": "h"}}),
        "data: [DONE]\n\n",
        frame({"event_type": "error", "error": {"message": "x", "code": "gateway_timeout"}}),
        "data: {not json\n\n",
    ],
    ids=["failed", "cancelled", "requires-action", "ends-early", "done-only", "error", "bad-json"],
)
async def test_broken_streams_are_retryable_errors(body: str) -> None:
    with pytest.raises(LLMError) as raised:
        await collect(client(sse(body)))
    assert (raised.value.code, raised.value.retryable) == (ErrorCode.LLM_UNAVAILABLE, True)


def google_error(code: int, status: str, reason: str) -> list[dict[str, Any]]:
    """Shaped like the body Google returned to an unauthenticated probe on 2026-12-18."""
    detail = {"@type": "type.googleapis.com/google.rpc.ErrorInfo", "reason": reason}
    return [{"error": {"code": code, "message": "upstream detail", "status": status,
                       "details": [detail]}}]  # fmt: skip


@pytest.mark.parametrize(
    ("status", "reason", "code", "retryable"),
    [
        (400, "API_KEY_INVALID", ErrorCode.LLM_AUTH_FAILED, False),
        (400, "BAD_FIELD", ErrorCode.LLM_BAD_REQUEST, False),
        (403, "ACCESS_DENIED", ErrorCode.LLM_AUTH_FAILED, False),
        (404, "NOT_FOUND", ErrorCode.LLM_BAD_REQUEST, False),
        (429, "RATE_LIMIT_EXCEEDED", ErrorCode.LLM_RATE_LIMITED, True),
        (500, "INTERNAL", ErrorCode.LLM_UNAVAILABLE, True),
        (503, "UNAVAILABLE", ErrorCode.LLM_UNAVAILABLE, True),
    ],
)
async def test_http_errors_are_translated(
    status: int, reason: str, code: ErrorCode, retryable: bool
) -> None:
    def handler(_: httpx.Request) -> httpx.Response:
        return httpx.Response(status, json=google_error(status, "X", reason))

    with pytest.raises(LLMError) as raised:
        await collect(client(handler))
    assert (raised.value.code, raised.value.retryable) == (code, retryable)
    assert raised.value.busy is (status in (429, 503))
    assert "upstream detail" not in raised.value.message
    assert TEST_KEY not in raised.value.message
    assert str(raised.value.__cause__) == f"Gemini HTTP {status} {reason}"


async def test_unreadable_error_body_still_maps_by_status() -> None:
    def handler(_: httpx.Request) -> httpx.Response:
        return httpx.Response(400, text="<html>nope</html>")

    with pytest.raises(LLMError) as raised:
        await collect(client(handler))
    assert raised.value.code is ErrorCode.LLM_BAD_REQUEST


async def test_network_failure_is_retryable() -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        raise httpx.ConnectError("no route", request=request)

    with pytest.raises(LLMError) as raised:
        await collect(client(handler))
    assert raised.value.code is ErrorCode.LLM_UNAVAILABLE


async def test_missing_key_is_a_clear_error_without_any_request() -> None:
    calls: list[httpx.Request] = []

    def handler(request: httpx.Request) -> httpx.Response:
        calls.append(request)
        return httpx.Response(500)

    gemini = client(handler, GEMINI_API_KEY=None)
    assert not gemini.configured
    with pytest.raises(LLMError) as raised:
        await collect(gemini)
    assert raised.value.code is ErrorCode.LLM_NOT_CONFIGURED
    assert "GEMINI_API_KEY" in raised.value.message
    assert calls == []


def test_factory_picks_gemini() -> None:
    assert isinstance(create_llm(gemini_settings()), GeminiClient)


@pytest.mark.parametrize(
    "overrides",
    [
        {"llm_model": "claude-opus-5-5"},
        {"llm_model": "grok-4.7"},
        {"llm_model": "gpt-5"},
        {"llm_effort": "max"},
        {"llm_effort": "none"},
    ],
)
def test_mismatched_settings_stop_startup(overrides: dict[str, Any]) -> None:
    with pytest.raises(ValidationError):
        gemini_settings(**overrides)


@pytest.mark.parametrize(
    "overrides",
    [
        {"llm_provider": "anthropic", "llm_model": "gemini-4-hydrogen"},
        {"llm_provider": "xai", "llm_model": "gemini-4-hydrogen"},
        {"llm_provider": "xai", "llm_model": "grok-4.7", "llm_effort": "minimal"},
    ],
)
def test_gemini_settings_are_refused_for_other_providers(overrides: dict[str, Any]) -> None:
    with pytest.raises(ValidationError):
        make_settings(**overrides)


def test_startup_log_names_provider_and_model_but_never_the_key(
    capsys: pytest.CaptureFixture[str],
) -> None:
    with TestClient(create_app(gemini_settings())):
        pass
    logs = capsys.readouterr().out
    started = json.loads(next(line for line in logs.splitlines() if "server_started" in line))
    assert (started["provider"], started["model"]) == ("gemini", "gemini-4-hydrogen")
    assert (started["llm"], started["llm_configured"]) == ("GeminiClient", True)
    assert TEST_KEY not in logs


def test_missing_gemini_key_is_logged_at_startup(capsys: pytest.CaptureFixture[str]) -> None:
    with TestClient(create_app(gemini_settings(GEMINI_API_KEY=None))):
        pass
    logs = capsys.readouterr().out
    assert '"llm_not_configured"' in logs
    assert "GEMINI_API_KEY" in logs


def test_websocket_protocol_is_unchanged_with_gemini() -> None:
    """Deltas then assistant_done, exactly as with the other providers."""
    http = httpx.AsyncClient(transport=httpx.MockTransport(sse(stream_body(["Hel", "lo"]))))
    settings = gemini_settings()
    app = create_app(settings, GeminiClient(settings, http))
    message_id = str(uuid4())
    with TestClient(app) as test_client:
        headers = bearer(pair(test_client)["access_token"])
        with test_client.websocket_connect("/v1/ws", headers=headers) as ws:
            ws.send_json(
                {
                    "protocol_version": "1",
                    "message_id": message_id,
                    "session_id": str(uuid4()),
                    "type": "user_text",
                    "timestamp": "2026-01-01T00:00:00Z",
                    "payload": {"text": "hi", "language_preference": "auto", "prior_turns": 0},
                }
            )
            assert ws.receive_json()["type"] == "language_info"
            received = [ws.receive_json() for _ in range(3)]
    assert [m["type"] for m in received] == [
        "assistant_text_delta",
        "assistant_text_delta",
        "assistant_done",
    ]
    assert received[2]["payload"] == {
        "reply_to": message_id,
        "text": "Hello",
        "stop_reason": "complete",
        "context_reset": False,
        "reply_language": "en",
    }


@pytest.mark.live
@pytest.mark.skipif(os.environ.get("SANTA_LIVE_TEST") != "1", reason="real Gemini call not enabled")
async def test_live_gemini() -> None:
    settings = Settings()
    if settings.llm_provider != "gemini":
        pytest.skip(f"SANTA_LLM_PROVIDER is {settings.llm_provider}, not gemini")
    client = GeminiClient(settings)
    assert client.configured, "GEMINI_API_KEY is missing from backend/.env"
    question = [ChatMessage("user", "నమస్కారం! ఒక్క వాక్యంలో నీ పేరు చెప్పు.")]
    try:
        events = [event async for event in client.stream_reply("You are SANTA.", question)]
    finally:
        await client.close()
    text = "".join(e.text for e in events if isinstance(e, TextDelta))
    final = events[-1]
    assert isinstance(final, Completed)
    print(f"\nprovider=gemini model={final.model} output_tokens={final.output_tokens}\n{text}")
    assert any("\u0c00" <= c <= "\u0c7f" for c in text), "expected Telugu script"
