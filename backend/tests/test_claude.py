"""ClaudeClient against a local stub of the Messages API (real SDK, fake HTTP server side).

Only test_live_claude talks to Claude, and only when SANTA_LIVE_TEST=1.
"""

import json
import os
from typing import Any

import anthropic
import httpx2
import pytest

from santa.core.config import Settings
from santa.llm.base import ChatMessage, Completed, LLMError, TextDelta
from santa.llm.claude import ClaudeClient
from santa.protocol import ErrorCode, StopReason
from tests.conftest import make_settings

HELLO = [ChatMessage("user", "hi"), ChatMessage("assistant", "yo"), ChatMessage("user", "ok")]


def sse(stop_reason: str, texts: list[str]) -> str:
    usage = {"input_tokens": 7, "output_tokens": 1}
    events: list[dict[str, Any]] = [
        {
            "type": "message_start",
            "message": {
                "id": "msg_1", "type": "message", "role": "assistant", "model": "served-model",
                "content": [], "stop_reason": None, "stop_sequence": None, "usage": usage,
            },
        },
        {"type": "content_block_start", "index": 0, "content_block": {"type": "text", "text": ""}},
        *(
            {"type": "content_block_delta", "index": 0, "delta": {"type": "text_delta", "text": t}}
            for t in texts
        ),
        {"type": "content_block_stop", "index": 0},
        {
            "type": "message_delta",
            "delta": {"stop_reason": stop_reason, "stop_sequence": None},
            "usage": {"output_tokens": 5},
        },
        {"type": "message_stop"},
    ]  # fmt: skip
    return "".join(f"event: {e['type']}\ndata: {json.dumps(e)}\n\n" for e in events)


def claude(handler: Any, **settings: Any) -> ClaudeClient:
    http = anthropic.DefaultAsyncHttpxClient(transport=httpx2.MockTransport(handler))
    sdk = anthropic.AsyncAnthropic(api_key="unit-test", http_client=http, max_retries=0)
    return ClaudeClient(make_settings(**settings), sdk)


async def collect(client: ClaudeClient) -> list[TextDelta | Completed]:
    return [event async for event in client.stream_reply("SYSTEM", HELLO)]


async def test_request_and_stream_mapping() -> None:
    seen: list[httpx2.Request] = []

    def handler(request: httpx2.Request) -> httpx2.Response:
        seen.append(request)
        body = sse("end_turn", ["నమ", "స్కారం"])
        return httpx2.Response(200, text=body, headers={"content-type": "text/event-stream"})

    events = await collect(claude(handler, llm_effort="low", llm_refusal_fallback=True))
    assert events == [
        TextDelta("నమ"),
        TextDelta("స్కారం"),
        Completed(StopReason.COMPLETE, "served-model", 7, 5),
    ]
    body = json.loads(seen[0].content)
    assert body["model"] == "claude-test-model"
    assert body["system"] == "SYSTEM"
    assert body["messages"][1] == {"role": "assistant", "content": "yo"}
    assert body["output_config"] == {"effort": "low"}
    assert body["fallbacks"] == "default"
    assert body["stream"] is True
    assert "server-side-fallback-2026-07-01" in seen[0].headers["anthropic-beta"]


async def test_optional_parameters_are_omitted_when_unset() -> None:
    seen: list[httpx2.Request] = []

    def handler(request: httpx2.Request) -> httpx2.Response:
        seen.append(request)
        body = sse("max_tokens", ["cut"])
        return httpx2.Response(200, text=body, headers={"content-type": "text/event-stream"})

    events = await collect(claude(handler))
    assert events[-1] == Completed(StopReason.TRUNCATED, "served-model", 7, 5)
    assert not {"output_config", "fallbacks"} & json.loads(seen[0].content).keys()


async def test_refusal_is_an_error() -> None:
    def handler(_: httpx2.Request) -> httpx2.Response:
        headers = {"content-type": "text/event-stream"}
        return httpx2.Response(200, text=sse("refusal", []), headers=headers)

    with pytest.raises(LLMError) as raised:
        await collect(claude(handler))
    assert raised.value.code is ErrorCode.LLM_REFUSED


@pytest.mark.parametrize(
    ("status", "code", "retryable"),
    [
        (400, ErrorCode.LLM_BAD_REQUEST, False),
        (401, ErrorCode.LLM_AUTH_FAILED, False),
        (403, ErrorCode.LLM_AUTH_FAILED, False),
        (404, ErrorCode.LLM_BAD_REQUEST, False),
        (429, ErrorCode.LLM_RATE_LIMITED, True),
        (529, ErrorCode.LLM_UNAVAILABLE, True),
    ],
)
async def test_http_errors_are_translated(status: int, code: ErrorCode, retryable: bool) -> None:
    def handler(_: httpx2.Request) -> httpx2.Response:
        error = {"type": "error", "error": {"type": "x", "message": "upstream detail"}}
        return httpx2.Response(status, json=error)

    with pytest.raises(LLMError) as raised:
        await collect(claude(handler))
    assert (raised.value.code, raised.value.retryable) == (code, retryable)
    assert "upstream detail" not in raised.value.message


async def test_network_failure_is_retryable() -> None:
    def handler(request: httpx2.Request) -> httpx2.Response:
        raise httpx2.ConnectError("no route", request=request)

    with pytest.raises(LLMError) as raised:
        await collect(claude(handler))
    assert raised.value.code is ErrorCode.LLM_UNAVAILABLE


@pytest.mark.live
@pytest.mark.skipif(os.environ.get("SANTA_LIVE_TEST") != "1", reason="real Claude call not enabled")
async def test_live_claude() -> None:
    settings = Settings()
    if settings.llm_provider != "anthropic":
        pytest.skip(f"SANTA_LLM_PROVIDER is {settings.llm_provider}, not anthropic")
    client = ClaudeClient(settings)
    assert client.configured, "ANTHROPIC_API_KEY is missing from backend/.env"
    question = [ChatMessage("user", "నమస్కారం! ఒక్క వాక్యంలో నీ పేరు చెప్పు.")]
    events = [event async for event in client.stream_reply("You are SANTA.", question)]
    text = "".join(e.text for e in events if isinstance(e, TextDelta))
    print(text)
    assert any("\u0c00" <= c <= "\u0c7f" for c in text), "expected Telugu script"
    assert isinstance(events[-1], Completed)
