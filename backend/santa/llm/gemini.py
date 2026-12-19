"""Google Gemini implementation of LLMClient, over the Gemini Interactions API (REST).

Per ai.google.dev / aistudio.google.com docs, 2026-12-18:
- POST {base}/interactions with header `x-goog-api-key`. Google names Interactions the
  default API; `generateContent` is "considered a legacy API".
- `stream: true` returns server-sent events. Answer text is `step.delta` with
  `delta.type == "text"` inside a `model_output` step; thinking runs in separate `thought`
  steps. `interaction.completed` carries the final status and usage, then `data: [DONE]`.
- `store: false` makes the call stateless, so Google keeps no conversation for later
  retrieval. Whether Google may use the content for training depends on the project's
  billing tier, not on any request field (see docs/ARCHITECTURE.md).
"""

import json
from collections.abc import AsyncGenerator, Sequence
from typing import Any

import httpx

from santa.core.config import Settings
from santa.llm.base import ChatMessage, Completed, LLMError, TextDelta
from santa.llm.sse import TIMEOUT, json_events
from santa.protocol import ErrorCode, StopReason

# The revision Google's REST examples send; it fixes the response shape we parse.
API_REVISION = "2026-05-20"
_STEP_TYPE = {"user": "user_input", "assistant": "model_output"}


class GeminiClient:
    def __init__(self, settings: Settings, http: httpx.AsyncClient | None = None) -> None:
        self._model = settings.llm_model
        self._url = settings.gemini_base_url.rstrip("/") + "/interactions"
        key = settings.gemini_api_key
        self._key = key.get_secret_value() if key is not None else None
        self._http = http or httpx.AsyncClient(timeout=TIMEOUT)
        self._config: dict[str, Any] = {"max_output_tokens": settings.llm_max_tokens}
        if settings.llm_effort:
            self._config["thinking_level"] = settings.llm_effort

    @property
    def configured(self) -> bool:
        return self._key is not None

    async def stream_reply(
        self, system: str, messages: Sequence[ChatMessage]
    ) -> AsyncGenerator[TextDelta | Completed, None]:
        if self._key is None:
            raise LLMError(
                ErrorCode.LLM_NOT_CONFIGURED,
                "The SANTA server has no Gemini API key. "
                "Set GEMINI_API_KEY in backend/.env and restart it.",
                retryable=False,
            )
        body = {
            "model": self._model,
            "system_instruction": system,
            "input": [
                {"type": _STEP_TYPE[m.role], "content": [{"type": "text", "text": m.text}]}
                for m in messages
            ],
            "stream": True,
            "store": False,
            "generation_config": self._config,
        }
        headers = {
            "x-goog-api-key": self._key,
            "Api-Revision": API_REVISION,
            "Accept": "text/event-stream",
        }
        answer_steps: set[int] = set()
        model = self._model
        final: dict[str, Any] | None = None
        try:
            async with self._http.stream("POST", self._url, json=body, headers=headers) as response:
                if response.status_code != 200:
                    raise _http_error(response.status_code, await response.aread())
                async for event in json_events(response, "Gemini"):
                    kind = event.get("event_type")
                    if kind == "interaction.created":
                        model = str((event.get("interaction") or {}).get("model") or model)
                    elif kind == "step.start":
                        if (event.get("step") or {}).get("type") == "model_output":
                            answer_steps.add(event.get("index", -1))
                    elif kind == "step.delta":
                        delta = event.get("delta") or {}
                        text = delta.get("text")
                        if (
                            event.get("index") in answer_steps
                            and delta.get("type") == "text"
                            and isinstance(text, str)
                            and text
                        ):
                            yield TextDelta(text)
                    elif kind == "interaction.completed":
                        final = event.get("interaction") or {}
                        break
                    elif kind == "error":
                        raise LLMError(
                            ErrorCode.LLM_UNAVAILABLE,
                            "Gemini could not finish the reply. Try again.",
                            retryable=True,
                            busy=True,  # Seen in practice when the model is overloaded.
                        ) from RuntimeError("Gemini stream error event")
        except httpx.HTTPError as error:
            raise LLMError(
                ErrorCode.LLM_UNAVAILABLE,
                "The server could not get a reply from Gemini. Try again.",
                retryable=True,
            ) from error
        if final is None:
            raise LLMError(
                ErrorCode.LLM_UNAVAILABLE,
                "The reply from Gemini ended early. Try again.",
                retryable=True,
            ) from RuntimeError("Gemini stream ended without interaction.completed")

        status = final.get("status")
        if status not in ("completed", "incomplete"):
            raise LLMError(
                ErrorCode.LLM_UNAVAILABLE,
                "Gemini could not finish the reply. Try again.",
                retryable=True,
            ) from RuntimeError(f"Gemini interaction status {status}")
        usage = final.get("usage") or {}
        yield Completed(
            stop_reason=StopReason.TRUNCATED if status == "incomplete" else StopReason.COMPLETE,
            model=str(final.get("model") or model),
            input_tokens=int(usage.get("total_input_tokens") or 0),
            output_tokens=int(usage.get("total_output_tokens") or 0),
        )

    async def close(self) -> None:
        await self._http.aclose()


def _reasons(body: bytes) -> set[str]:
    """The ErrorInfo reasons in a Google error body. Nothing else from it is kept."""
    try:
        data = json.loads(body)
    except ValueError:
        return set()
    items = data if isinstance(data, list) else [data]
    reasons: set[str] = set()
    for item in items:
        error = item.get("error") if isinstance(item, dict) else None
        for detail in (error or {}).get("details") or []:
            if isinstance(detail, dict) and isinstance(detail.get("reason"), str):
                reasons.add(detail["reason"])
    return reasons


def _http_error(status: int, body: bytes) -> LLMError:
    reasons = _reasons(body)
    cause = RuntimeError(f"Gemini HTTP {status} {','.join(sorted(reasons))}".strip())
    if status in (401, 403) or "API_KEY_INVALID" in reasons:
        error = LLMError(
            ErrorCode.LLM_AUTH_FAILED,
            "Google rejected the server's Gemini API key. Check GEMINI_API_KEY in backend/.env.",
            retryable=False,
        )
    elif status in (400, 404, 422):
        error = LLMError(
            ErrorCode.LLM_BAD_REQUEST,
            "Gemini rejected the request. Check SANTA_LLM_MODEL and the other SANTA_LLM_ "
            "settings; the server log has the status code.",
            retryable=False,
        )
    elif status == 429:
        error = LLMError(
            ErrorCode.LLM_RATE_LIMITED,
            "Gemini is rate-limiting this server, or its quota is used up. Try again later.",
            retryable=True,
            busy=True,
        )
    else:
        error = LLMError(
            ErrorCode.LLM_UNAVAILABLE,
            "The server could not get a reply from Gemini. Try again.",
            retryable=True,
            busy=status == 503,
        )
    error.__cause__ = cause
    return error
