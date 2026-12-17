"""Provider-agnostic LLM interface."""

from collections.abc import AsyncGenerator, Sequence
from dataclasses import dataclass
from typing import Literal, Protocol

from santa.protocol import ErrorCode, StopReason


@dataclass(frozen=True)
class ChatMessage:
    role: Literal["user", "assistant"]
    text: str


@dataclass(frozen=True)
class TextDelta:
    text: str


@dataclass(frozen=True)
class Completed:
    stop_reason: StopReason
    model: str
    input_tokens: int
    output_tokens: int


class LLMError(Exception):
    """A failure whose message is safe and useful to show to the user."""

    def __init__(self, code: ErrorCode, message: str, *, retryable: bool) -> None:
        super().__init__(message)
        self.code = code
        self.message = message
        self.retryable = retryable


class LLMClient(Protocol):
    @property
    def configured(self) -> bool: ...

    def stream_reply(
        self, system: str, messages: Sequence[ChatMessage]
    ) -> AsyncGenerator[TextDelta | Completed, None]:
        """Yield text deltas, then exactly one Completed. Raise LLMError on failure."""
        ...

    async def close(self) -> None: ...
