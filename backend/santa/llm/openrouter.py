"""OpenRouter implementation of LLMClient, over OpenRouter's Responses API (REST).

Per openrouter.ai/docs, 2026-12-18:
- POST {base}/responses with `Authorization: Bearer <OPENROUTER_API_KEY>`. The streaming
  guide uses Responses; Chat Completions is also offered.
- `stream: true` returns server-sent events, with `: OPENROUTER PROCESSING` comment lines
  as keep-alives. Answer text is `response.output_text.delta`; `response.completed` carries
  usage; `response.incomplete` means the reply was cut short. A failure after the
  `200 OK` arrives as `response.failed`, with a typed `error_type` on the response.
- `provider.data_collection: "deny"` keeps requests away from upstream providers that may
  store or train on prompts; `provider.zdr: true` allows only Zero Data Retention ones.
"""

import json
from collections.abc import AsyncGenerator, Sequence
from typing import Any

import httpx

from santa.core.config import Settings
from santa.llm.base import ChatMessage, Completed, LLMError, TextDelta
from santa.llm.sse import TIMEOUT, json_events
from santa.protocol import ErrorCode, StopReason

_NO_CREDIT = (
    "OpenRouter has no credit left for this server, or the key's spending limit is "
    "reached. Add credits or raise the limit at openrouter.ai, then try again."
)


class OpenRouterClient:
    def __init__(self, settings: Settings, http: httpx.AsyncClient | None = None) -> None:
        self._model = settings.llm_model
        self._url = settings.openrouter_base_url.rstrip("/") + "/responses"
        key = settings.openrouter_api_key
        self._key = key.get_secret_value() if key is not None else None
        self._http = http or httpx.AsyncClient(timeout=TIMEOUT)
        routing: dict[str, Any] = {"data_collection": "deny"}
        if settings.openrouter_zdr:
            routing["zdr"] = True
        self._options: dict[str, Any] = {
            "max_output_tokens": settings.llm_max_tokens,
            "provider": routing,
        }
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
                "The SANTA server has no OpenRouter API key. "
                "Set OPENROUTER_API_KEY in backend/.env and restart it.",
                retryable=False,
            )
        body = {
            "model": self._model,
            "instructions": system,
            "input": [{"role": m.role, "content": m.text} for m in messages],
            "stream": True,
            **self._options,
        }
        headers = {"Authorization": f"Bearer {self._key}", "Accept": "text/event-stream"}
        final: dict[str, Any] | None = None
        try:
            async with self._http.stream("POST", self._url, json=body, headers=headers) as response:
                if response.status_code != 200:
                    raise _http_error(response.status_code, await response.aread())
                async for event in json_events(response, "OpenRouter"):
                    kind = event.get("type")
                    if kind == "response.output_text.delta":
                        delta = event.get("delta")
                        if isinstance(delta, str) and delta:
                            yield TextDelta(delta)
                    elif kind in ("response.completed", "response.incomplete"):
                        final = event.get("response") or {}
                        break
                    elif kind == "response.failed":
                        failed = event.get("response") or {}
                        raise _stream_error(str(failed.get("error_type") or ""))
                    elif kind == "error":
                        raise _stream_error(str(event.get("code") or ""))
        except httpx.HTTPError as error:
            raise LLMError(
                ErrorCode.LLM_UNAVAILABLE,
                "The server could not reach OpenRouter. Try again.",
                retryable=True,
            ) from error
        if final is None:
            raise LLMError(
                ErrorCode.LLM_UNAVAILABLE,
                "The reply from OpenRouter ended early. Try again.",
                retryable=True,
            ) from RuntimeError("OpenRouter stream ended without response.completed")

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


def _metadata(body: bytes) -> dict[str, str]:
    """error_type and limit_source from an error body. The message is never kept: it can
    quote the request or upstream detail."""
    try:
        data = json.loads(body)
    except ValueError:
        return {}
    error = data.get("error") if isinstance(data, dict) else None
    metadata = error.get("metadata") if isinstance(error, dict) else None
    if not isinstance(metadata, dict):
        return {}
    return {
        k: metadata[k] for k in ("error_type", "limit_source") if isinstance(metadata.get(k), str)
    }


def _http_error(status: int, body: bytes) -> LLMError:
    meta = _metadata(body)
    cause = RuntimeError(
        " ".join(["OpenRouter HTTP", str(status), *(f"{k}={v}" for k, v in sorted(meta.items()))])
    )
    if status == 401:
        error = LLMError(
            ErrorCode.LLM_AUTH_FAILED,
            "OpenRouter rejected the server's API key. Check OPENROUTER_API_KEY in backend/.env.",
            retryable=False,
        )
    elif status == 402 or meta.get("limit_source", "").endswith(("_budget", "_key_limit")):
        error = LLMError(ErrorCode.LLM_BAD_REQUEST, _NO_CREDIT, retryable=False)
    elif status == 403:
        error = LLMError(
            ErrorCode.LLM_BAD_REQUEST,
            "OpenRouter blocked this request (a guardrail, moderation or key permission).",
            retryable=False,
        )
    elif status == 404:
        error = LLMError(
            ErrorCode.LLM_BAD_REQUEST,
            "OpenRouter has no available endpoint for SANTA_LLM_MODEL that meets this "
            "server's privacy settings. Check the model ID, or choose another model.",
            retryable=False,
        )
    elif status == 429:
        error = LLMError(
            ErrorCode.LLM_RATE_LIMITED,
            "OpenRouter is rate-limiting this server. Wait a moment and try again.",
            retryable=True,
            busy=True,
        )
    elif status in (502, 503):
        # Not marked busy: it can be permanent, and the message below says why.
        error = LLMError(
            ErrorCode.LLM_UNAVAILABLE,
            "The model is unavailable on OpenRouter right now: its providers are down, or "
            "none meets this server's privacy settings. Try again, or choose another model.",
            retryable=True,
        )
    elif status in (400, 413, 422):
        error = LLMError(
            ErrorCode.LLM_BAD_REQUEST,
            "OpenRouter rejected the request. Check SANTA_LLM_MODEL and the other "
            "SANTA_LLM_ settings; the server log has the status code.",
            retryable=False,
        )
    else:
        error = LLMError(
            ErrorCode.LLM_UNAVAILABLE,
            "The server could not get a reply from OpenRouter. Try again.",
            retryable=True,
        )
    error.__cause__ = cause
    return error


def _stream_error(error_type: str) -> LLMError:
    cause = RuntimeError(f"OpenRouter stream failed error_type={error_type or 'unknown'}")
    if error_type == "payment_required":
        error = LLMError(ErrorCode.LLM_BAD_REQUEST, _NO_CREDIT, retryable=False)
    elif error_type == "rate_limit_exceeded":
        error = LLMError(
            ErrorCode.LLM_RATE_LIMITED,
            "The model's provider is rate-limiting OpenRouter. Wait a moment and try again.",
            retryable=True,
            busy=True,
        )
    else:
        error = LLMError(
            ErrorCode.LLM_UNAVAILABLE,
            "OpenRouter could not finish the reply. Try again.",
            retryable=True,
        )
    error.__cause__ = cause
    return error
