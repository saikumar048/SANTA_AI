"""Test doubles. Never imported by the santa package."""

import asyncio
from collections.abc import AsyncGenerator, Sequence

from santa.llm.base import ChatMessage, Completed, LLMError, TextDelta
from santa.protocol import ErrorCode, StopReason


class FakeLLM:
    """Streams scripted chunks. Not Claude."""

    configured = True

    def __init__(self, chunks: Sequence[str] = ("Hel", "lo ", "there"), delay: float = 0) -> None:
        self.chunks = list(chunks)
        self.delay = delay
        self.error: LLMError | None = None
        self.gate: asyncio.Event | None = None
        self.calls: list[tuple[str, list[ChatMessage]]] = []
        self.cancelled = 0
        self.busy_times = 0

    async def stream_reply(
        self, system: str, messages: Sequence[ChatMessage]
    ) -> AsyncGenerator[TextDelta | Completed, None]:
        self.calls.append((system, list(messages)))
        if self.busy_times > 0:
            self.busy_times -= 1
            raise LLMError(ErrorCode.LLM_UNAVAILABLE, "overloaded", retryable=True, busy=True)
        finished = False
        try:
            for i, chunk in enumerate(self.chunks):
                if i == 1 and self.error:
                    finished = True
                    raise self.error
                if i == 1 and self.gate:
                    await self.gate.wait()
                await asyncio.sleep(self.delay)
                yield TextDelta(chunk)
            finished = True
            yield Completed(StopReason.COMPLETE, "fake-model", 10, len(self.chunks))
        finally:
            if not finished:
                self.cancelled += 1

    async def close(self) -> None:
        pass
