"""Wire protocol v1. docs/PROTOCOL.md explains it; contract/ keeps Android in step.

After changing anything here, run `uv run python -m tests.update_contract`, update the
fixtures in contract/fixtures, and mirror the change in Android's Protocol.kt.
"""

from datetime import UTC, datetime
from enum import StrEnum
from typing import Annotated, Any, Literal
from uuid import UUID, uuid4

from pydantic import BaseModel, ConfigDict, Field, TypeAdapter

PROTOCOL_VERSION: Literal["1"] = "1"

# Named in the protocol but not implemented. Receiving one yields `unsupported_type`.
RESERVED_TYPES = frozenset(
    {
        "tool_call",
        "tool_result",
        "approval_request",
        "approval_response",
        "memory_proposal",
    }
)


class LanguagePreference(StrEnum):
    AUTO = "auto"
    ENGLISH = "en"
    TELUGU = "te"
    HINDI = "hi"
    TAMIL = "ta"
    KANNADA = "kn"
    MALAYALAM = "ml"


class DetectedLanguage(StrEnum):
    ENGLISH = "en"
    TELUGU = "te"
    HINDI = "hi"
    TAMIL = "ta"
    KANNADA = "kn"
    MALAYALAM = "ml"
    UNDETERMINED = "und"


class Script(StrEnum):
    """ISO 15924 codes."""

    LATIN = "Latn"
    TELUGU = "Telu"
    DEVANAGARI = "Deva"
    TAMIL = "Taml"
    KANNADA = "Knda"
    MALAYALAM = "Mlym"
    UNKNOWN = "Zyyy"


class ReplyScript(StrEnum):
    """How to write an Indian language when the user types it in Latin letters."""

    MATCH = "match"
    NATIVE = "native"


class ErrorCode(StrEnum):
    AUTH_EXPIRED = "auth_expired"
    UNSUPPORTED_PROTOCOL_VERSION = "unsupported_protocol_version"
    UNSUPPORTED_TYPE = "unsupported_type"
    INVALID_MESSAGE = "invalid_message"
    MESSAGE_TOO_LONG = "message_too_long"
    BUSY = "busy"
    LLM_NOT_CONFIGURED = "llm_not_configured"
    LLM_AUTH_FAILED = "llm_auth_failed"
    LLM_BAD_REQUEST = "llm_bad_request"
    LLM_RATE_LIMITED = "llm_rate_limited"
    LLM_UNAVAILABLE = "llm_unavailable"
    LLM_REFUSED = "llm_refused"
    INTERNAL = "internal"


class StopReason(StrEnum):
    COMPLETE = "complete"
    TRUNCATED = "truncated"


class _Model(BaseModel):
    model_config = ConfigDict(extra="forbid")


class UserTextPayload(_Model):
    text: str = Field(min_length=1)
    language_preference: LanguagePreference
    # Completed turns the client believes this session has. If the server remembers
    # fewer (it restarted), it says so instead of silently losing context.
    prior_turns: int = Field(ge=0)
    # Added in Phase 2. Optional, so a Phase 1 app still works.
    reply_script: ReplyScript = ReplyScript.MATCH


class PingPayload(_Model):
    pass


class PongPayload(_Model):
    reply_to: UUID


class LanguageInfoPayload(_Model):
    """What the server detected in the user's message."""

    reply_to: UUID
    language: DetectedLanguage
    script: Script
    confidence: float = Field(ge=0, le=1)
    code_mixed: bool


class AssistantTextDeltaPayload(_Model):
    reply_to: UUID
    index: int = Field(ge=0)
    text: str


class AssistantDonePayload(_Model):
    reply_to: UUID
    text: str
    stop_reason: StopReason
    context_reset: bool
    # BCP 47, e.g. "te", or "te-Latn" for romanized Telugu. Null if undetermined. Added in Phase 2.
    reply_language: str | None = None


class ErrorPayload(_Model):
    reply_to: UUID | None
    code: ErrorCode
    message: str
    retryable: bool


class _Envelope(_Model):
    protocol_version: Literal["1"] = PROTOCOL_VERSION
    message_id: UUID = Field(default_factory=uuid4)
    session_id: UUID
    timestamp: datetime = Field(default_factory=lambda: datetime.now(UTC))


class UserText(_Envelope):
    type: Literal["user_text"] = "user_text"
    payload: UserTextPayload


class Ping(_Envelope):
    type: Literal["ping"] = "ping"
    payload: PingPayload


class Pong(_Envelope):
    type: Literal["pong"] = "pong"
    payload: PongPayload


class LanguageInfo(_Envelope):
    type: Literal["language_info"] = "language_info"
    payload: LanguageInfoPayload


class AssistantTextDelta(_Envelope):
    type: Literal["assistant_text_delta"] = "assistant_text_delta"
    payload: AssistantTextDeltaPayload


class AssistantDone(_Envelope):
    type: Literal["assistant_done"] = "assistant_done"
    payload: AssistantDonePayload


class Error(_Envelope):
    type: Literal["error"] = "error"
    payload: ErrorPayload


ClientMessage = Annotated[UserText | Ping, Field(discriminator="type")]
ServerMessage = Annotated[
    Pong | LanguageInfo | AssistantTextDelta | AssistantDone | Error,
    Field(discriminator="type"),
]
AnyMessage = Annotated[
    UserText | Ping | Pong | LanguageInfo | AssistantTextDelta | AssistantDone | Error,
    Field(discriminator="type"),
]

client_message_adapter: TypeAdapter[UserText | Ping] = TypeAdapter(ClientMessage)
any_message_adapter: TypeAdapter[Any] = TypeAdapter(AnyMessage)
