"""XaiClient against stubbed xAI HTTP responses. Only test_live_xai calls xAI, and only
when SANTA_LIVE_TEST=1, SANTA_LLM_PROVIDER=xai and XAI_API_KEY are set."""

import json
import logging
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
from santa.llm.claude import ClaudeClient
from santa.llm.factory import create_llm
from santa.llm.xai import XaiClient
from santa.main import create_app
from santa.protocol import ErrorCode, StopReason
from tests.conftest import bearer, make_settings, pair

TEST_KEY = "xai-unit-test-key-not-real"
HISTORY = [ChatMessage("user", "hi"), ChatMessage("assistant", "yo"), ChatMessage("user", "ok")]


def xai_settings(**overrides: Any) -> Settings:
    values: dict[str, Any] = {
        "llm_provider": "xai",
        "llm_model": "grok-4.7",
        "XAI_API_KEY": TEST_KEY,
        **overrides,
    }
    return make_settings(**values)


def frame(event: dict[str, Any]) -> str:
    return f"event: {event['type']}\ndata: {json.dumps(event)}\n\n"


def stream_body(
    texts: list[str], status: str = "completed", end: str = "response.completed", done: bool = False
) -> str:
    """Shaped like the example in xAI's streaming guide."""
    events: list[dict[str, Any]] = [
        {"type": "response.created", "response": {"model": "grok-4.7", "status": "in_progress"}},
        {"type": "response.reasoning_summary_text.delta", "delta": "Thinking about it"},
        *({"type": "response.output_text.delta", "delta": t, "output_index": 1} for t in texts),
        {"type": "response.output_text.done", "text": "".join(texts)},
        {
            "type": end,
            "response": {
                "model": "grok-4.7-served",
                "status": status,
                "usage": {"input_tokens": 12, "output_tokens": 34},
            },
        },
    ]
    return "".join(map(frame, events)) + ("data: [DONE]\n\n" if done else "")


Handler = Callable[[httpx.Request], httpx.Response]


def sse(body: str) -> Handler:
    def handler(_: httpx.Request) -> httpx.Response:
        return httpx.Response(200, text=body, headers={"content-type": "text/event-stream"})

    return handler


def client(handler: Handler, **settings: Any) -> XaiClient:
    http = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    return XaiClient(xai_settings(**settings), http)


async def collect(xai: XaiClient) -> list[TextDelta | Completed]:
    return [event async for event in xai.stream_reply("SYSTEM", HISTORY)]


async def test_request_follows_the_responses_api() -> None:
    seen: list[httpx.Request] = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(request)
        return sse(stream_body(["ok"]))(request)

    await collect(client(handler, llm_effort="low", llm_max_tokens=900))
    request = seen[0]
    assert str(request.url) == "https://api.grok.com/v1/responses"
    assert request.headers["authorization"] == f"Bearer {TEST_KEY}"
    assert json.loads(request.content) == {
        "model": "grok-4.7",
        "instructions": "SYSTEM",
        "input": [
            {"role": "user", "content": "hi"},
            {"role": "assistant", "content": "yo"},
            {"role": "user", "content": "ok"},
        ],
        "stream": True,
        "store": False,
        "max_output_tokens": 900,
        "reasoning": {"effort": "low"},
    }


async def test_effort_is_omitted_when_unset_and_base_url_is_configurable() -> None:
    seen: list[httpx.Request] = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(request)
        return sse(stream_body(["ok"]))(request)

    await collect(client(handler, xai_base_url="https://api.x.ai/v1/"))
    assert str(seen[0].url) == "https://api.x.ai/v1/responses"
    assert "reasoning" not in json.loads(seen[0].content)


@pytest.mark.parametrize("done", [False, True], ids=["no-sentinel", "done-sentinel"])
async def test_answer_text_streams_and_reasoning_is_not_shown(done: bool) -> None:
    events = await collect(client(sse(stream_body(["నమ", "స్కారం"], done=done))))
    assert events == [
        TextDelta("నమ"),
        TextDelta("స్కారం"),
        Completed(StopReason.COMPLETE, "grok-4.7-served", 12, 34),
    ]


@pytest.mark.parametrize("end", ["response.completed", "response.incomplete"])
async def test_incomplete_response_is_truncated(end: str) -> None:
    events = await collect(client(sse(stream_body(["cut"], status="incomplete", end=end))))
    assert events[-1] == Completed(StopReason.TRUNCATED, "grok-4.7-served", 12, 34)


@pytest.mark.parametrize(
    "body",
    [
        frame({"type": "response.output_text.delta", "delta": "half"}),
        frame({"type": "response.output_text.delta", "delta": "half"}) + "data: [DONE]\n\n",
        frame({"type": "response.failed", "response": {"status": "failed"}}),
        frame({"type": "error", "message": "boom"}),
        "data: {not json\n\n",
    ],
    ids=["ends-early", "done-without-completed", "failed", "error-event", "bad-json"],
)
async def test_broken_streams_are_retryable_errors(body: str) -> None:
    with pytest.raises(LLMError) as raised:
        await collect(client(sse(body)))
    assert (raised.value.code, raised.value.retryable) == (ErrorCode.LLM_UNAVAILABLE, True)


@pytest.mark.parametrize(
    ("status", "code", "retryable"),
    [
        (400, ErrorCode.LLM_BAD_REQUEST, False),
        (401, ErrorCode.LLM_AUTH_FAILED, False),
        (403, ErrorCode.LLM_AUTH_FAILED, False),
        (404, ErrorCode.LLM_BAD_REQUEST, False),
        (422, ErrorCode.LLM_BAD_REQUEST, False),
        (429, ErrorCode.LLM_RATE_LIMITED, True),
        (500, ErrorCode.LLM_UNAVAILABLE, True),
        (503, ErrorCode.LLM_UNAVAILABLE, True),
    ],
)
async def test_http_errors_are_translated(status: int, code: ErrorCode, retryable: bool) -> None:
    def handler(_: httpx.Request) -> httpx.Response:
        return httpx.Response(status, json={"error": "upstream detail", "code": "slow_down"})

    with pytest.raises(LLMError) as raised:
        await collect(client(handler))
    assert (raised.value.code, raised.value.retryable) == (code, retryable)
    assert "upstream detail" not in raised.value.message
    assert TEST_KEY not in raised.value.message
    assert str(raised.value.__cause__) == f"xAI HTTP {status}"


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

    xai = client(handler, XAI_API_KEY=None)
    assert not xai.configured
    with pytest.raises(LLMError) as raised:
        await collect(xai)
    assert raised.value.code is ErrorCode.LLM_NOT_CONFIGURED
    assert "XAI_API_KEY" in raised.value.message
    assert calls == []


def test_factory_follows_the_provider_setting() -> None:
    assert isinstance(create_llm(xai_settings()), XaiClient)
    assert isinstance(create_llm(make_settings()), ClaudeClient)
    assert make_settings().llm_provider == "anthropic"


@pytest.mark.parametrize(
    "overrides",
    [
        {"llm_provider": "xai", "llm_model": "claude-opus-5-5"},
        {"llm_provider": "anthropic", "llm_model": "grok-4.7"},
        {"llm_provider": "anthropic", "llm_effort": "none"},
        {"llm_provider": "xai", "llm_model": "grok-4.7", "llm_effort": "max"},
        {"llm_provider": "openai"},
    ],
)
def test_mismatched_settings_stop_startup(overrides: dict[str, Any]) -> None:
    with pytest.raises(ValidationError):
        make_settings(**overrides)


def test_startup_log_names_provider_and_model_but_never_the_key(
    capsys: pytest.CaptureFixture[str],
) -> None:
    with TestClient(create_app(xai_settings())):
        pass
    logs = capsys.readouterr().out
    started = json.loads(next(line for line in logs.splitlines() if "server_started" in line))
    assert started["provider"] == "xai"
    assert started["model"] == "grok-4.7"
    assert started["llm"] == "XaiClient"
    assert started["llm_configured"] is True
    assert TEST_KEY not in logs


def test_missing_xai_key_is_logged_at_startup(capsys: pytest.CaptureFixture[str]) -> None:
    with TestClient(create_app(xai_settings(XAI_API_KEY=None))):
        pass
    logs = capsys.readouterr().out
    assert '"llm_not_configured"' in logs
    assert "XAI_API_KEY" in logs


def test_websocket_protocol_is_unchanged_with_xai(capsys: pytest.CaptureFixture[str]) -> None:
    """Deltas then assistant_done, exactly as with Claude, so the app needs no change."""
    http = httpx.AsyncClient(transport=httpx.MockTransport(sse(stream_body(["Hel", "lo"]))))
    settings = xai_settings()
    app = create_app(settings, XaiClient(settings, http))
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
    assert [m["payload"].get("index") for m in received[:2]] == [0, 1]
    assert received[2]["payload"] == {
        "reply_to": message_id,
        "text": "Hello",
        "stop_reason": "complete",
        "context_reset": False,
        "reply_language": "en",
    }
    assert '"model": "grok-4.7-served"' in capsys.readouterr().out


@pytest.mark.live
@pytest.mark.skipif(os.environ.get("SANTA_LIVE_TEST") != "1", reason="real xAI call not enabled")
async def test_live_xai() -> None:
    settings = Settings()
    if settings.llm_provider != "xai":
        pytest.skip(f"SANTA_LLM_PROVIDER is {settings.llm_provider}, not xai")
    client = XaiClient(settings)
    assert client.configured, "XAI_API_KEY is missing from backend/.env"
    logging.getLogger("httpx").setLevel(logging.WARNING)
    question = [ChatMessage("user", "నమస్కారం! ఒక్క వాక్యంలో నీ పేరు చెప్పు.")]
    try:
        events = [event async for event in client.stream_reply("You are SANTA.", question)]
    finally:
        await client.close()
    text = "".join(e.text for e in events if isinstance(e, TextDelta))
    final = events[-1]
    assert isinstance(final, Completed)
    print(f"\nprovider=xai model={final.model} output_tokens={final.output_tokens}\n{text}")
    assert any("\u0c00" <= c <= "\u0c7f" for c in text), "expected Telugu script"
