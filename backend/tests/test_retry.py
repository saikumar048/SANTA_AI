"""RetryingClient around scripted clients. No provider is called."""

import asyncio
from collections.abc import AsyncGenerator, Sequence

import pytest

from santa.llm.base import ChatMessage, Completed, LLMError, TextDelta
from santa.llm.retry import RetryingClient
from santa.protocol import ErrorCode, StopReason

DONE = Completed(StopReason.COMPLETE, "m", 1, 1)
HISTORY = [ChatMessage("user", "hi")]


def failure(code: ErrorCode = ErrorCode.LLM_UNAVAILABLE, *, busy: bool) -> LLMError:
    error = LLMError(code, "original message", retryable=True, busy=busy)
    error.__cause__ = RuntimeError("HTTP 503")
    return error


class Scripted:
    """Each call plays the next script: events to yield, exceptions to raise, or a hang."""

    configured = True

    def __init__(self, *scripts: list[TextDelta | Completed | LLMError | None]) -> None:
        self.scripts = list(scripts)
        self.calls = 0

    async def stream_reply(
        self, system: str, messages: Sequence[ChatMessage]
    ) -> AsyncGenerator[TextDelta | Completed, None]:
        self.calls += 1
        for step in self.scripts.pop(0):
            if step is None:
                await asyncio.sleep(60)
            elif isinstance(step, LLMError):
                raise step
            else:
                yield step

    async def close(self) -> None:
        pass


async def run(
    inner: Scripted, seconds: float = 5
) -> tuple[list[TextDelta | Completed], list[float]]:
    delays: list[float] = []

    async def sleep(delay: float) -> None:
        delays.append(delay)

    client = RetryingClient(inner, seconds, sleep)
    return [e async for e in client.stream_reply("S", HISTORY)], delays


async def test_backs_off_then_succeeds() -> None:
    inner = Scripted([failure(busy=True)], [failure(busy=True)], [TextDelta("ok"), DONE])
    events, delays = await run(inner)
    assert events == [TextDelta("ok"), DONE]
    assert 1 <= delays[0] <= 1.25
    assert 2 <= delays[1] <= 2.5


@pytest.mark.parametrize(
    ("code", "words"),
    [(ErrorCode.LLM_UNAVAILABLE, "busy right now"), (ErrorCode.LLM_RATE_LIMITED, "usage limit")],
)
async def test_gives_up_after_three_tries_with_a_clear_message(code: ErrorCode, words: str) -> None:
    inner = Scripted(*([failure(code, busy=True)] for _ in range(3)))
    with pytest.raises(LLMError) as raised:
        await run(inner)
    assert inner.calls == 3
    assert (raised.value.code, raised.value.retryable) == (code, True)
    assert words in raised.value.message
    assert str(raised.value.__cause__) == "HTTP 503"


async def test_other_errors_are_not_retried() -> None:
    inner = Scripted([failure(busy=False)])
    with pytest.raises(LLMError, match="original message"):
        await run(inner)
    assert inner.calls == 1


async def test_never_retries_after_text_was_shown() -> None:
    inner = Scripted([TextDelta("half"), failure(busy=True)])
    with pytest.raises(LLMError, match="original message"):
        await run(inner)
    assert inner.calls == 1


async def test_a_silent_provider_is_given_up_on() -> None:
    inner = Scripted([None])
    with pytest.raises(LLMError, match="too long"):
        await run(inner, seconds=0.01)
    assert inner.calls == 1
