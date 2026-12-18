"""xAI (Grok) implementation of LLMClient, over xAI's REST Responses API.

Per docs.x.ai (now served from docs.grok.com), 2026-12-18:
- POST {base}/responses with `Authorization: Bearer <XAI_API_KEY>`; Responses is the API
  xAI recommends for new integrations (Chat Completions is marked legacy).
- `stream: true` returns server-sent events. Answer text arrives in
  `response.output_text.delta` events; `response.completed` carries status and usage.
  The streaming guide says there is no `[DONE]` sentinel, the reference says there is:
  either is accepted.
- `store: false`, because xAI otherwise keeps the conversation for later retrieval.
"""

import json
from collections.abc import AsyncGenerator, Sequence
from typing import Any

import httpx

from santa.core.config import Settings
from santa.llm.base import ChatMessage, Completed, LLMError, TextDelta
from santa.protocol import ErrorCode, StopReason

# Reasoning can keep the stream silent for a while before the first answer token.
_TIMEOUT = httpx.Timeout(connect=10.0, read=300.0, write=30.0, pool=10.0)


class XaiClient:
    def __init__(self, settings: Settings, http: httpx.AsyncClient | None = None) -> None:
        self._model = settings.llm_model
        self._url = settings.xai_base_url.rstrip("/") + "/responses"
        key = settings.xai_api_key
        self._key = key.get_secret_value() if key is not None else None
        self._http = http or httpx.AsyncClient(timeout=_TIMEOUT)
        self._options: dict[str, Any] = {"max_output_tokens": settings.llm_max_tokens}
        if settings.llm_effort:
            self._options["reasoning"] = {"effort": settings.llm_effort}

    @property
    def configured(self) -> bool:
        return self._key is not None

    async def stream_reply(
        self, system: str, messages: Sequence[ChatMessage]
    ) -> AsyncGenerator[TextDelta | Completed, None]:
        if self._key is None:
            raise LLMError(
                ErrorCode.LLM_NOT_CONFIGURED,
                "The SANTA server has no xAI API key. "
                "Set XAI_API_KEY in backend/.env and restart it.",
                retryable=False,
            )
        body = {
            "model": self._model,
            "instructions": system,
            "input": [{"role": m.role, "content": m.text} for m in messages],
            "stream": True,
            "store": False,
            **self._options,
        }
        headers = {"Authorization": f"Bearer {self._key}", "Accept": "text/event-stream"}
        final: dict[str, Any] | None = None
        try:
            async with self._http.stream("POST", self._url, json=body, headers=headers) as response:
                if response.status_code != 200:
                    raise _http_error(response.status_code)
                async for event in _events(response):
                    kind = event.get("type")
                    if kind == "response.output_text.delta":
                        delta = event.get("delta")
                        if isinstance(delta, str) and delta:
                            yield TextDelta(delta)
                    elif kind in ("response.completed", "response.incomplete"):
                        final = event.get("response") or {}
                        break
                    elif kind in ("response.failed", "error"):
                        raise LLMError(
                            ErrorCode.LLM_UNAVAILABLE,
                            "xAI could not finish the reply. Try again.",
                            retryable=True,
                        ) from RuntimeError(f"xAI stream event {kind}")
        except httpx.HTTPError as error:
            raise LLMError(
                ErrorCode.LLM_UNAVAILABLE,
                "The server could not get a reply from xAI. Try again.",
                retryable=True,
            ) from error
        if final is None:
            raise LLMError(
                ErrorCode.LLM_UNAVAILABLE,
                "The reply from xAI ended early. Try again.",
                retryable=True,
            ) from RuntimeError("xAI stream ended without response.completed")

        usage = final.get("usage") or {}
        truncated = final.get("status") == "incomplete"
        yield Completed(
            stop_reason=StopReason.TRUNCATED if truncated else StopReason.COMPLETE,
            model=str(final.get("model") or self._model),
            input_tokens=int(usage.get("input_tokens") or 0),
            output_tokens=int(usage.get("output_tokens") or 0),
        )

    async def close(self) -> None:
        await self._http.aclose()


async def _events(response: httpx.Response) -> AsyncGenerator[dict[str, Any], None]:
    """Yield the JSON object of each SSE `data:` line. Other lines are ignored."""
    async for line in response.aiter_lines():
        if not line.startswith("data:"):
            continue
        data = line[5:].strip()
        if data == "[DONE]":
            return
        try:
            event = json.loads(data)
        except json.JSONDecodeError as error:
            raise LLMError(
                ErrorCode.LLM_UNAVAILABLE,
                "xAI sent a reply SANTA could not read. Try again.",
                retryable=True,
            ) from error
        if isinstance(event, dict):
            yield event


def _http_error(status: int) -> LLMError:
    # The body is not logged or shown: it is undocumented and could echo the request.
    cause = RuntimeError(f"xAI HTTP {status}")
    if status in (401, 403):
        error = LLMError(
            ErrorCode.LLM_AUTH_FAILED,
            "xAI rejected the server's API key. Check XAI_API_KEY in backend/.env.",
            retryable=False,
        )
    elif status in (400, 404, 422):
        # xAI documents 400 for an incorrect API key as well as for bad requests.
        error = LLMError(
            ErrorCode.LLM_BAD_REQUEST,
            "xAI rejected the request. Check XAI_API_KEY, SANTA_LLM_MODEL and the other "
            "SANTA_LLM_ settings; the server log has the status code.",
            retryable=False,
        )
    elif status == 429:
        error = LLMError(
            ErrorCode.LLM_RATE_LIMITED,
            "xAI is rate-limiting this server. Wait a moment and try again.",
            retryable=True,
        )
    else:
        error = LLMError(
            ErrorCode.LLM_UNAVAILABLE,
            "The server could not get a reply from xAI. Try again.",
            retryable=True,
        )
    error.__cause__ = cause
    return error
