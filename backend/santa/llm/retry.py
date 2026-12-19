"""Retries a busy provider before any of the reply has been shown."""

import asyncio
import random
from collections.abc import AsyncGenerator, Awaitable, Callable, Sequence
from contextlib import aclosing

from santa.core.logging import log
from santa.llm.base import ChatMessage, Completed, LLMClient, LLMError, TextDelta
from santa.protocol import ErrorCode

ATTEMPTS = 3
_FIRST_DELAY_SECONDS = 1.0


class RetryingClient:
    """Wraps any LLMClient.

    Only errors marked `busy` (HTTP 429 and 503) are retried, and only until the first text
    arrives: a retry after that would repeat or contradict what the user already sees. The
    Anthropic SDK retries by itself, so ClaudeClient never sets `busy`.
    """

    def __init__(
        self,
        inner: LLMClient,
        first_text_seconds: float,
        sleep: Callable[[float], Awaitable[None]] = asyncio.sleep,
    ) -> None:
        self._inner = inner
        self._first_text_seconds = first_text_seconds
        self._sleep = sleep

    @property
    def configured(self) -> bool:
        return self._inner.configured

    async def stream_reply(
        self, system: str, messages: Sequence[ChatMessage]
    ) -> AsyncGenerator[TextDelta | Completed, None]:
        for attempt in range(1, ATTEMPTS + 1):
            started = False
            try:
                async with aclosing(self._inner.stream_reply(system, messages)) as events:
                    try:
                        async with asyncio.timeout(self._first_text_seconds):
                            first = await anext(events, None)
                    except TimeoutError as error:
                        raise LLMError(
                            ErrorCode.LLM_UNAVAILABLE,
                            "The AI model took too long to answer. Try again.",
                            retryable=True,
                        ) from error
                    if first is None:
                        return
                    started = True
                    yield first
                    async for event in events:
                        yield event
                return
            except LLMError as error:
                if started or not error.busy:
                    raise
                cause = str(error.__cause__ or error.code)
                if attempt == ATTEMPTS:
                    raise LLMError(error.code, _busy_message(error.code), retryable=True) from (
                        error.__cause__ or error
                    )
                log("llm_busy_retrying", attempt=attempt, detail=cause)
            # Up to 25% extra, so that several waiting turns do not all return at once.
            jitter = random.uniform(1.0, 1.25)  # noqa: S311 - not used for security
            await self._sleep(_FIRST_DELAY_SECONDS * 2 ** (attempt - 1) * jitter)

    async def close(self) -> None:
        await self._inner.close()


def _busy_message(code: ErrorCode) -> str:
    reason = (
        "is busy, or its usage limit is reached"
        if code is ErrorCode.LLM_RATE_LIMITED
        else "is busy right now"
    )
    return f"The AI model {reason}. SANTA tried {ATTEMPTS} times. Try again in a minute."
