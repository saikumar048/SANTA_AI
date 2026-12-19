"""WebSocket route /v1/ws. See docs/PROTOCOL.md."""

import asyncio
import json
import logging
from contextlib import aclosing
from typing import Any
from uuid import UUID

from fastapi import APIRouter, WebSocket, WebSocketDisconnect
from pydantic import ValidationError
from starlette.responses import JSONResponse

from santa.agents.conversation import Session
from santa.auth.tokens import DeviceIdentity, InvalidTokenError, bearer_token
from santa.core.logging import log
from santa.llm.base import LLMError
from santa.protocol import (
    PROTOCOL_VERSION,
    RESERVED_TYPES,
    AssistantDone,
    AssistantTextDelta,
    Error,
    ErrorCode,
    ErrorPayload,
    LanguageInfo,
    Ping,
    Pong,
    PongPayload,
    UserText,
    client_message_adapter,
)
from santa.state import AppState, state_of

router = APIRouter()

CLOSE_AUTH_EXPIRED = 4401
_NIL = UUID(int=0)


@router.websocket("/v1/ws")
async def websocket_endpoint(websocket: WebSocket) -> None:
    state = state_of(websocket)
    try:
        identity = state.tokens.verify(
            bearer_token(websocket.headers.get("authorization")) or "", "access"
        )
    except InvalidTokenError as error:
        log("ws_rejected", reason=str(error))
        await websocket.send_denial_response(
            JSONResponse({"detail": "Access token is missing, invalid or expired"}, 401)
        )
        return
    await websocket.accept()
    log("ws_connected", device_id=identity.device_id)
    connection = _Connection(websocket, state, identity)
    try:
        await connection.receive_loop()
    except WebSocketDisconnect as error:
        log("ws_disconnected", device_id=identity.device_id, code=error.code)
    finally:
        await connection.cancel_turns()


class _Connection:
    def __init__(self, websocket: WebSocket, state: AppState, identity: DeviceIdentity) -> None:
        self._ws = websocket
        self._state = state
        self._identity = identity
        self._turns: set[asyncio.Task[None]] = set()

    async def receive_loop(self) -> None:
        while True:
            raw = await self._ws.receive_text()
            if self._identity.expired:
                await self._error(_NIL, None, ErrorCode.AUTH_EXPIRED, "Session expired.", True)
                await self.cancel_turns()
                await self._ws.close(CLOSE_AUTH_EXPIRED)
                return
            message = await self._parse(raw)
            if isinstance(message, Ping):
                await self._send(
                    Pong(
                        session_id=message.session_id,
                        payload=PongPayload(reply_to=message.message_id),
                    )
                )
            elif isinstance(message, UserText):
                await self._start_turn(message)

    async def cancel_turns(self) -> None:
        for task in self._turns:
            task.cancel()
        await asyncio.gather(*self._turns, return_exceptions=True)

    async def _parse(self, raw: str) -> UserText | Ping | None:
        """Return a valid message, or report why it is not one and return None."""
        try:
            data: Any = json.loads(raw)
        except json.JSONDecodeError:
            data = None
        if not isinstance(data, dict):
            await self._error(
                _NIL, None, ErrorCode.INVALID_MESSAGE, "Message is not a JSON object.", False
            )
            return None
        session_id = _uuid(data.get("session_id")) or _NIL
        message_id = _uuid(data.get("message_id"))
        if data.get("protocol_version") != PROTOCOL_VERSION:
            text = f"This server speaks protocol version {PROTOCOL_VERSION}. Update the app."
            await self._error(
                session_id, message_id, ErrorCode.UNSUPPORTED_PROTOCOL_VERSION, text, False
            )
            return None
        if data.get("type") in RESERVED_TYPES:
            text = f"Message type '{data['type']}' is not implemented yet."
            await self._error(session_id, message_id, ErrorCode.UNSUPPORTED_TYPE, text, False)
            return None
        try:
            return client_message_adapter.validate_python(data)
        except ValidationError as error:
            # Field paths only: the values may contain what the user typed.
            fields = sorted({".".join(map(str, e["loc"])) for e in error.errors()})
            log("ws_invalid_message", fields=fields)
            text = f"Invalid message: {', '.join(fields)}"
            await self._error(session_id, message_id, ErrorCode.INVALID_MESSAGE, text, False)
            return None

    async def _start_turn(self, message: UserText) -> None:
        limit = self._state.settings.max_message_chars
        if len(message.payload.text) > limit:
            await self._error(
                message.session_id,
                message.message_id,
                ErrorCode.MESSAGE_TOO_LONG,
                f"Message is longer than {limit} characters.",
                False,
            )
            return
        session = self._state.sessions.get(self._identity.device_id, message.session_id)
        if session.busy:
            if session.active_message_id != message.message_id:
                await self._error(
                    message.session_id,
                    message.message_id,
                    ErrorCode.BUSY,
                    "SANTA is still answering the previous message.",
                    True,
                )
                return
            # A resend over a new connection while the old, dead one is still streaming:
            # the new connection takes over.
            if session.active_task is not None:
                session.active_task.cancel()
                await asyncio.gather(session.active_task, return_exceptions=True)
        task = asyncio.create_task(self._run_turn(session, message))
        session.active_message_id = message.message_id
        session.active_task = task
        self._turns.add(task)
        task.add_done_callback(self._turns.discard)

    async def _run_turn(self, session: Session, message: UserText) -> None:
        ids: dict[str, Any] = {
            "session_id": message.session_id,
            "message_id": message.message_id,
        }
        log("turn_started", chars=len(message.payload.text), **ids)
        try:
            async with aclosing(self._state.conversation.run_turn(session, message)) as replies:
                async for reply in replies:
                    if isinstance(reply, AssistantDone):
                        _release(session)
                    await self._send(reply)
        except LLMError as error:
            _release(session)
            cause = error.__cause__
            log(
                "turn_failed",
                level=logging.WARNING,
                code=error.code,
                cause=type(cause).__name__ if cause else None,
                detail=str(cause) if cause else None,
                **ids,
            )
            await self._error(
                message.session_id, message.message_id, error.code, error.message, error.retryable
            )
        except WebSocketDisconnect:
            log("turn_cancelled", **ids)
        except asyncio.CancelledError:
            log("turn_cancelled", **ids)
            raise
        except Exception:
            _release(session)
            log("turn_crashed", level=logging.ERROR, exc_info=True, **ids)
            text = "Something went wrong on the SANTA server."
            await self._error(
                message.session_id, message.message_id, ErrorCode.INTERNAL, text, True
            )

    async def _send(
        self, message: Pong | LanguageInfo | AssistantTextDelta | AssistantDone | Error
    ) -> None:
        await self._ws.send_text(message.model_dump_json())

    async def _error(
        self, session_id: UUID, reply_to: UUID | None, code: ErrorCode, text: str, retryable: bool
    ) -> None:
        payload = ErrorPayload(reply_to=reply_to, code=code, message=text, retryable=retryable)
        await self._send(Error(session_id=session_id, payload=payload))


def _release(session: Session) -> None:
    """Free the session before the final message goes out, so that a client replying to
    that message at once is not told the session is busy."""
    session.active_task = None
    session.active_message_id = None


def _uuid(value: object) -> UUID | None:
    try:
        return UUID(str(value))
    except ValueError:
        return None
