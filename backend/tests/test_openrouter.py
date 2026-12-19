"""OpenRouterClient against stubbed HTTP responses. Only test_live_openrouter calls
OpenRouter, and only when SANTA_LIVE_TEST=1, SANTA_LLM_PROVIDER=openrouter and
OPENROUTER_API_KEY are set."""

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
from santa.llm.openrouter import OpenRouterClient
from santa.main import create_app
from santa.protocol import ErrorCode, StopReason
from tests.conftest import bearer, make_settings, pair

TEST_KEY = "sk-or-unit-test-key-not-real"
HISTORY = [ChatMessage("user", "hi"), ChatMessage("assistant", "yo"), ChatMessage("user", "ok")]


def or_settings(**overrides: Any) -> Settings:
    values: dict[str, Any] = {
        "llm_provider": "openrouter",
        "llm_model": "x-ai/grok-4.7",
        "OPENROUTER_API_KEY": TEST_KEY,
        **overrides,
    }
    return make_settings(**values)


def frame(event: dict[str, Any]) -> str:
    return f"data: {json.dumps(event)}\n\n"


def stream_body(texts: list[str], end: str = "response.completed", done: bool = True) -> str:
    """Shaped like OpenRouter's streaming guide, keep-alive comment included."""
    status = "incomplete" if end == "response.incomplete" else "completed"
    events = [
        {"type": "response.created", "response": {"status": "in_progress"}},
        {"type": "response.reasoning_text.delta", "delta": "thinking"},
        *({"type": "response.output_text.delta", "delta": t} for t in texts),
        {
            "type": end,
            "response": {
                "model": "x-ai/grok-4.7-routed",
                "status": status,
                "usage": {"input_tokens": 5, "output_tokens": 7},
            },
        },
    ]
    body = ": OPENROUTER PROCESSING\n\n" + "".join(map(frame, events))
    return body + ("data: [DONE]\n\n" if done else "")


Handler = Callable[[httpx.Request], httpx.Response]


def sse(body: str) -> Handler:
    def handler(_: httpx.Request) -> httpx.Response:
        return httpx.Response(200, text=body, headers={"content-type": "text/event-stream"})

    return handler


def client(handler: Handler, **settings: Any) -> OpenRouterClient:
    http = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    return OpenRouterClient(or_settings(**settings), http)


async def collect(router: OpenRouterClient) -> list[TextDelta | Completed]:
    return [event async for event in router.stream_reply("SYSTEM", HISTORY)]


def capture(seen: list[httpx.Request]) -> Handler:
    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(request)
        return sse(stream_body(["ok"]))(request)

    return handler


async def test_request_follows_the_responses_api_and_denies_data_collection() -> None:
    seen: list[httpx.Request] = []
    await collect(client(capture(seen), llm_effort="low", llm_max_tokens=900))
    request = seen[0]
    assert str(request.url) == "https://openrouter.ai/api/v1/responses"
    assert request.headers["authorization"] == f"Bearer {TEST_KEY}"
    assert json.loads(request.content) == {
        "model": "x-ai/grok-4.7",
        "instructions": "SYSTEM",
        "input": [
            {"role": "user", "content": "hi"},
            {"role": "assistant", "content": "yo"},
            {"role": "user", "content": "ok"},
        ],
        "stream": True,
        "max_output_tokens": 900,
        "provider": {"data_collection": "deny"},
        "reasoning": {"effort": "low"},
    }


async def test_zdr_can_be_required_and_effort_is_optional() -> None:
    seen: list[httpx.Request] = []
    await collect(client(capture(seen), openrouter_zdr=True))
    body = json.loads(seen[0].content)
    assert body["provider"] == {"data_collection": "deny", "zdr": True}
    assert "reasoning" not in body


@pytest.mark.parametrize("done", [True, False], ids=["done-sentinel", "no-sentinel"])
async def test_answer_text_streams_and_reasoning_is_not_shown(done: bool) -> None:
    events = await collect(client(sse(stream_body(["నమ", "స్కారం"], done=done))))
    assert events == [
        TextDelta("నమ"),
        TextDelta("స్కారం"),
        Completed(StopReason.COMPLETE, "x-ai/grok-4.7-routed", 5, 7),
    ]


async def test_incomplete_response_is_truncated() -> None:
    events = await collect(client(sse(stream_body(["cut"], end="response.incomplete"))))
    assert events[-1] == Completed(StopReason.TRUNCATED, "x-ai/grok-4.7-routed", 5, 7)


def failed(error_type: str) -> str:
    """Abridged from the mid-stream error example in OpenRouter's streaming guide."""
    return frame(
        {
            "type": "response.failed",
            "response": {
                "status": "failed",
                "error": {"code": "server_error", "message": "upstream detail"},
                "error_type": error_type,
            },
        }
    )


DOWN, RATE, BAD = ErrorCode.LLM_UNAVAILABLE, ErrorCode.LLM_RATE_LIMITED, ErrorCode.LLM_BAD_REQUEST


@pytest.mark.parametrize(
    ("body", "code", "retryable"),
    [
        (failed("provider_unavailable"), DOWN, True),
        (failed("rate_limit_exceeded"), RATE, True),
        (failed("payment_required"), BAD, False),
        (frame({"type": "error", "code": "server", "message": "x"}), DOWN, True),
        (frame({"type": "response.output_text.delta", "delta": "half"}), DOWN, True),
        ("data: [DONE]\n\n", DOWN, True),
        ("data: {not json\n\n", DOWN, True),
    ],
    ids=["down", "rate-limit", "no-credit", "error-event", "ends-early", "done-only", "bad-json"],
)  # fmt: skip
async def test_mid_stream_failures(body: str, code: ErrorCode, retryable: bool) -> None:
    with pytest.raises(LLMError) as raised:
        await collect(client(sse(body)))
    assert (raised.value.code, raised.value.retryable) == (code, retryable)
    assert "upstream detail" not in raised.value.message


@pytest.mark.parametrize(
    ("status", "metadata", "code", "retryable", "words"),
    [
        (401, {"error_type": "authentication"}, ErrorCode.LLM_AUTH_FAILED, False, "API key"),
        (402, {"error_type": "payment_required"}, ErrorCode.LLM_BAD_REQUEST, False, "credit"),
        (403, {"limit_source": "openrouter_key_limit"}, ErrorCode.LLM_BAD_REQUEST, False, "credit"),
        (403, {"error_type": "permission_denied"}, ErrorCode.LLM_BAD_REQUEST, False, "blocked"),
        (404, {}, ErrorCode.LLM_BAD_REQUEST, False, "model ID"),
        (400, {"error_type": "invalid_request"}, ErrorCode.LLM_BAD_REQUEST, False, "rejected"),
        (408, {}, ErrorCode.LLM_UNAVAILABLE, True, "Try again"),
        (429, {"error_type": "rate_limit_exceeded"}, ErrorCode.LLM_RATE_LIMITED, True, "rate"),
        (502, {"error_type": "provider_unavailable"}, DOWN, True, "unavailable"),
        (503, {}, ErrorCode.LLM_UNAVAILABLE, True, "unavailable"),
    ],
)  # fmt: skip
async def test_http_errors_are_translated(
    status: int, metadata: dict[str, str], code: ErrorCode, retryable: bool, words: str
) -> None:
    def handler(_: httpx.Request) -> httpx.Response:
        error = {"code": status, "message": "upstream detail", "metadata": metadata}
        return httpx.Response(status, json={"error": error})

    with pytest.raises(LLMError) as raised:
        await collect(client(handler))
    assert (raised.value.code, raised.value.retryable) == (code, retryable)
    assert words in raised.value.message
    assert "upstream detail" not in raised.value.message
    assert "upstream detail" not in str(raised.value.__cause__)
    assert TEST_KEY not in raised.value.message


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

    router = client(handler, OPENROUTER_API_KEY=None)
    assert not router.configured
    with pytest.raises(LLMError) as raised:
        await collect(router)
    assert raised.value.code is ErrorCode.LLM_NOT_CONFIGURED
    assert "OPENROUTER_API_KEY" in raised.value.message
    assert calls == []


def test_factory_picks_openrouter() -> None:
    assert isinstance(create_llm(or_settings()), OpenRouterClient)


@pytest.mark.parametrize(
    "model",
    [
        "x-ai/grok-4.7",
        "anthropic/claude-fable-5.2",
        "google/gemini-3-flash-preview",
        "openrouter/auto",
        "~google/gemini-hydrogen-latest",
        "~z-ai/glm-latest:free",
        "deepseek/deepseek-flash-latest:tee",
    ],
)
def test_model_ids_in_openrouters_format_are_accepted(model: str) -> None:
    """Every example is an ID OpenRouter's /api/v1/models listed on 2026-12-18."""
    assert or_settings(llm_model=model).llm_model == model


@pytest.mark.parametrize(
    "model", ["grok-4.7", "claude-opus-5-5", "x-ai/", "/grok", "x-ai/grok/4", "X AI/grok", "a/b:"]
)
def test_malformed_model_ids_stop_startup(model: str) -> None:
    with pytest.raises(ValidationError):
        or_settings(llm_model=model)


def test_openrouter_ids_are_refused_for_direct_providers() -> None:
    with pytest.raises(ValidationError):
        make_settings(llm_provider="xai", llm_model="x-ai/grok-4.7")


def test_startup_log_names_provider_and_model_but_never_the_key(
    capsys: pytest.CaptureFixture[str],
) -> None:
    with TestClient(create_app(or_settings())):
        pass
    logs = capsys.readouterr().out
    started = json.loads(next(line for line in logs.splitlines() if "server_started" in line))
    assert (started["provider"], started["model"]) == ("openrouter", "x-ai/grok-4.7")
    assert (started["llm"], started["llm_configured"]) == ("OpenRouterClient", True)
    assert TEST_KEY not in logs


def test_missing_openrouter_key_is_logged_at_startup(capsys: pytest.CaptureFixture[str]) -> None:
    with TestClient(create_app(or_settings(OPENROUTER_API_KEY=None))):
        pass
    assert "OPENROUTER_API_KEY" in capsys.readouterr().out


def test_websocket_protocol_is_unchanged_with_openrouter() -> None:
    http = httpx.AsyncClient(transport=httpx.MockTransport(sse(stream_body(["Hel", "lo"]))))
    settings = or_settings()
    app = create_app(settings, OpenRouterClient(settings, http))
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
    assert received[2]["payload"]["text"] == "Hello"


@pytest.mark.live
@pytest.mark.skipif(
    os.environ.get("SANTA_LIVE_TEST") != "1", reason="real OpenRouter call not enabled"
)
async def test_live_openrouter() -> None:
    settings = Settings()
    if settings.llm_provider != "openrouter":
        pytest.skip(f"SANTA_LLM_PROVIDER is {settings.llm_provider}, not openrouter")
    client = OpenRouterClient(settings)
    assert client.configured, "OPENROUTER_API_KEY is missing from backend/.env"
    question = [ChatMessage("user", "నమస్కారం! ఒక్క వాక్యంలో నీ పేరు చెప్పు.")]
    try:
        events = [event async for event in client.stream_reply("You are SANTA.", question)]
    finally:
        await client.close()
    text = "".join(e.text for e in events if isinstance(e, TextDelta))
    final = events[-1]
    assert isinstance(final, Completed)
    print(f"\nprovider=openrouter model={final.model} output_tokens={final.output_tokens}\n{text}")
    assert any("\u0c00" <= c <= "\u0c7f" for c in text), "expected Telugu script"
