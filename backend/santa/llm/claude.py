"""Claude implementation of LLMClient, using the official Anthropic SDK."""

from collections.abc import AsyncGenerator, Sequence
from typing import Any

import anthropic
from anthropic.types.beta import BetaMessageParam

from santa.core.config import Settings
from santa.llm.base import ChatMessage, Completed, LLMError, TextDelta
from santa.protocol import ErrorCode, StopReason

_FALLBACK_BETA = "server-side-fallback-2026-07-01"


class ClaudeClient:
    def __init__(self, settings: Settings, client: anthropic.AsyncAnthropic | None = None) -> None:
        self._model = settings.llm_model
        key = settings.anthropic_api_key
        if client is None and key is not None:
            client = anthropic.AsyncAnthropic(api_key=key.get_secret_value())
        self._client = client
        self._options: dict[str, Any] = {"max_tokens": settings.llm_max_tokens}
        if settings.llm_effort:
            self._options["output_config"] = {"effort": settings.llm_effort}
        if settings.llm_refusal_fallback:
            self._options["betas"] = [_FALLBACK_BETA]
            self._options["fallbacks"] = "default"

    @property
    def configured(self) -> bool:
        return self._client is not None

    async def stream_reply(
        self, system: str, messages: Sequence[ChatMessage]
    ) -> AsyncGenerator[TextDelta | Completed, None]:
        if self._client is None:
            raise LLMError(
                ErrorCode.LLM_NOT_CONFIGURED,
                "The SANTA server has no Claude API key. "
                "Set ANTHROPIC_API_KEY in backend/.env and restart it.",
                retryable=False,
            )
        params = [_to_param(m) for m in messages]
        try:
            async with self._client.beta.messages.stream(
                model=self._model,
                system=system,
                messages=params,
                cache_control={"type": "ephemeral"},
                **self._options,
            ) as stream:
                async for text in stream.text_stream:
                    if text:
                        yield TextDelta(text)
                final = await stream.get_final_message()
        except anthropic.APIError as error:
            raise _translate(error) from error

        if final.stop_reason == "refusal":
            raise LLMError(
                ErrorCode.LLM_REFUSED,
                "Claude declined to answer this message. Try rephrasing it.",
                retryable=False,
            )
        truncated = final.stop_reason in ("max_tokens", "model_context_window_exceeded")
        usage = final.usage
        yield Completed(
            stop_reason=StopReason.TRUNCATED if truncated else StopReason.COMPLETE,
            model=final.model,
            input_tokens=usage.input_tokens
            + (usage.cache_read_input_tokens or 0)
            + (usage.cache_creation_input_tokens or 0),
            output_tokens=usage.output_tokens,
        )

    async def close(self) -> None:
        if self._client is not None:
            await self._client.close()


def _to_param(message: ChatMessage) -> BetaMessageParam:
    if message.role == "user":
        return {"role": "user", "content": message.text}
    return {"role": "assistant", "content": message.text}


def _translate(error: anthropic.APIError) -> LLMError:
    match error:
        case anthropic.AuthenticationError() | anthropic.PermissionDeniedError():
            return LLMError(
                ErrorCode.LLM_AUTH_FAILED,
                "Claude rejected the server's API key. Check ANTHROPIC_API_KEY in backend/.env.",
                retryable=False,
            )
        case anthropic.BadRequestError() | anthropic.NotFoundError():
            return LLMError(
                ErrorCode.LLM_BAD_REQUEST,
                "Claude rejected the request. Check SANTA_LLM_MODEL, the other SANTA_LLM_ "
                "settings and the account's credit balance; the server log has details.",
                retryable=False,
            )
        case anthropic.RateLimitError():
            return LLMError(
                ErrorCode.LLM_RATE_LIMITED,
                "Claude is rate-limiting this server. Wait a moment and try again.",
                retryable=True,
            )
        case _:
            return LLMError(
                ErrorCode.LLM_UNAVAILABLE,
                "The server could not get a reply from Claude. Try again.",
                retryable=True,
            )
