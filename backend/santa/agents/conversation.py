"""Conversation state and the single-turn orchestrator."""

import asyncio
import time
from collections import OrderedDict
from collections.abc import AsyncGenerator
from contextlib import aclosing
from dataclasses import dataclass, field
from pathlib import Path
from uuid import UUID

from santa.core.logging import log
from santa.llm.base import ChatMessage, Completed, LLMClient, TextDelta
from santa.protocol import (
    AssistantDone,
    AssistantDonePayload,
    AssistantTextDelta,
    AssistantTextDeltaPayload,
    LanguagePreference,
    UserText,
)

_SYSTEM_PROMPT = (Path(__file__).parent.parent / "prompts" / "system.md").read_text("utf-8")
_LANGUAGE_NAMES = {
    LanguagePreference.ENGLISH: "English",
    LanguagePreference.TELUGU: "Telugu",
    LanguagePreference.HINDI: "Hindi",
    LanguagePreference.TAMIL: "Tamil",
    LanguagePreference.KANNADA: "Kannada",
    LanguagePreference.MALAYALAM: "Malayalam",
}
_REPLAYABLE_TURNS = 20


def system_prompt(preference: LanguagePreference) -> str:
    if preference is LanguagePreference.AUTO:
        return _SYSTEM_PROMPT
    name = _LANGUAGE_NAMES[preference]
    return (
        f"{_SYSTEM_PROMPT}\n# Language preference\n\nIn the app's settings the user chose "
        f"{name} as their reply language. Reply in {name} whatever language they write in, "
        "unless they ask for another language in the conversation.\n"
    )


@dataclass
class Session:
    history: list[ChatMessage] = field(default_factory=list)
    completed_turns: int = 0
    # Finished replies by user message id, so a resend after a dropped connection is
    # answered from here instead of being charged and answered twice.
    replies: OrderedDict[UUID, AssistantDonePayload] = field(default_factory=OrderedDict)
    active_message_id: UUID | None = None
    active_task: asyncio.Task[None] | None = None

    @property
    def busy(self) -> bool:
        return self.active_task is not None and not self.active_task.done()


class SessionStore:
    """In-memory, least-recently-used sessions for one process. Lost on restart."""

    def __init__(self, max_sessions: int) -> None:
        self._max = max_sessions
        self._sessions: OrderedDict[tuple[UUID, UUID], Session] = OrderedDict()

    def get(self, device_id: UUID, session_id: UUID) -> Session:
        # Keyed by device too, so one device can never read another's session.
        key = (device_id, session_id)
        session = self._sessions.setdefault(key, Session())
        self._sessions.move_to_end(key)
        if len(self._sessions) > self._max:
            idle = next((k for k, s in self._sessions.items() if not s.busy and k != key), None)
            if idle is not None:
                del self._sessions[idle]
        return session


class Conversation:
    def __init__(self, llm: LLMClient, max_history_turns: int) -> None:
        self._llm = llm
        self._max_messages = max_history_turns * 2

    async def run_turn(
        self, session: Session, message: UserText
    ) -> AsyncGenerator[AssistantTextDelta | AssistantDone, None]:
        """Stream one reply. History changes only if the turn completes."""
        replayed = session.replies.get(message.message_id)
        if replayed is not None:
            log("turn_replayed", message_id=message.message_id)
            yield AssistantDone(session_id=message.session_id, payload=replayed)
            return

        started = time.monotonic()
        first_token_ms: int | None = None
        context_reset = session.completed_turns < message.payload.prior_turns
        user = ChatMessage("user", message.payload.text)
        parts: list[str] = []
        completed: Completed | None = None

        system = system_prompt(message.payload.language_preference)
        async with aclosing(self._llm.stream_reply(system, [*session.history, user])) as events:
            async for event in events:
                if isinstance(event, TextDelta):
                    if first_token_ms is None:
                        first_token_ms = round((time.monotonic() - started) * 1000)
                    yield AssistantTextDelta(
                        session_id=message.session_id,
                        payload=AssistantTextDeltaPayload(
                            reply_to=message.message_id, index=len(parts), text=event.text
                        ),
                    )
                    parts.append(event.text)
                else:
                    completed = event

        text = "".join(parts)
        if completed is None or not text.strip():
            raise RuntimeError("LLM stream ended without a usable reply")

        done = AssistantDonePayload(
            reply_to=message.message_id,
            text=text,
            stop_reason=completed.stop_reason,
            context_reset=context_reset,
        )
        session.history += [user, ChatMessage("assistant", text)]
        del session.history[: -self._max_messages]
        # Adopt the client's count after a reset, so it is reported once, not every turn.
        session.completed_turns = max(session.completed_turns, message.payload.prior_turns) + 1
        session.replies[message.message_id] = done
        while len(session.replies) > _REPLAYABLE_TURNS:
            session.replies.popitem(last=False)
        log(
            "turn_completed",
            session_id=message.session_id,
            message_id=message.message_id,
            model=completed.model,
            stop_reason=completed.stop_reason,
            input_tokens=completed.input_tokens,
            output_tokens=completed.output_tokens,
            first_token_ms=first_token_ms,
            total_ms=round((time.monotonic() - started) * 1000),
            context_reset=context_reset,
        )
        yield AssistantDone(session_id=message.session_id, payload=done)
