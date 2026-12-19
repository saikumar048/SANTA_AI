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
from santa.language import Detection, detect, reply_tag
from santa.llm.base import ChatMessage, Completed, LLMClient, TextDelta
from santa.protocol import (
    AssistantDone,
    AssistantDonePayload,
    AssistantTextDelta,
    AssistantTextDeltaPayload,
    DetectedLanguage,
    LanguageInfo,
    LanguageInfoPayload,
    LanguagePreference,
    ReplyScript,
    UserText,
    UserTextPayload,
)

_SYSTEM_PROMPT = (Path(__file__).parent.parent / "prompts" / "system.md").read_text("utf-8")
_NAMES = {
    DetectedLanguage.ENGLISH: "English",
    DetectedLanguage.TELUGU: "Telugu",
    DetectedLanguage.HINDI: "Hindi",
    DetectedLanguage.TAMIL: "Tamil",
    DetectedLanguage.KANNADA: "Kannada",
    DetectedLanguage.MALAYALAM: "Malayalam",
}
# Below this, the model judges the language from the message alone.
_TRUSTED_CONFIDENCE = 0.6
_REPLAYABLE_TURNS = 20


def system_prompt(payload: UserTextPayload, detected: Detection) -> str:
    """The base prompt, plus what the app's settings and the detector say about this message."""
    preferred = _preferred(payload)
    parts = [_SYSTEM_PROMPT]
    if preferred is not None:
        name = _NAMES[preferred]
        parts.append(
            f"# Language preference\n\nIn the app's settings the user chose {name} as their "
            f"reply language. Reply in {name} whatever language they write in, unless they ask "
            "for another language in the conversation.\n"
        )
    elif detected.romanized and detected.confidence >= _TRUSTED_CONFIDENCE:
        name = _NAMES[detected.language]
        mixed = " mixed with English" if detected.code_mixed else ""
        parts.append(
            f"# The latest message\n\nIt looks like {name}{mixed}, written in Latin letters. "
            "This guess is automatic: if the message shows otherwise, trust the message.\n"
        )
    if payload.reply_script is ReplyScript.NATIVE and preferred is not DetectedLanguage.ENGLISH:
        parts.append(
            "# Script preference\n\nThe user wants replies that read aloud well. Write Telugu, "
            "Hindi, Tamil, Kannada and Malayalam in their own scripts, even when the user writes "
            "them in Latin letters. This overrides matching the user's script. Everyday English "
            "words may stay in English.\n"
        )
    return "\n".join(parts)


def _preferred(payload: UserTextPayload) -> DetectedLanguage | None:
    preference = payload.language_preference
    return None if preference is LanguagePreference.AUTO else DetectedLanguage(preference.value)


@dataclass
class Session:
    history: list[ChatMessage] = field(default_factory=list)
    completed_turns: int = 0
    # The last language detected with some confidence. Breaks ties in short messages.
    language: DetectedLanguage | None = None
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
    ) -> AsyncGenerator[LanguageInfo | AssistantTextDelta | AssistantDone, None]:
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

        detected = detect(message.payload.text, session.language)
        yield LanguageInfo(
            session_id=message.session_id,
            payload=LanguageInfoPayload(
                reply_to=message.message_id,
                language=detected.language,
                script=detected.script,
                confidence=detected.confidence,
                code_mixed=detected.code_mixed,
            ),
        )
        system = system_prompt(message.payload, detected)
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
            reply_language=reply_tag(text, _reply_hint(message.payload, detected, session)),
        )
        if detected.known and detected.confidence >= _TRUSTED_CONFIDENCE:
            session.language = detected.language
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
            language=detected.language,
            script=detected.script,
            code_mixed=detected.code_mixed,
            reply_language=done.reply_language,
        )
        yield AssistantDone(session_id=message.session_id, payload=done)


def _reply_hint(
    payload: UserTextPayload, detected: Detection, session: Session
) -> DetectedLanguage | None:
    return _preferred(payload) or (detected.language if detected.known else session.language)
