"""REST routes: health, device auth, client configuration."""

import secrets
from typing import Annotated, Literal
from uuid import UUID

from fastapi import APIRouter, Body, Header, HTTPException, Request
from pydantic import BaseModel, ConfigDict, SecretStr

from santa import __version__
from santa.auth.tokens import InvalidTokenError, bearer_token
from santa.core.logging import log
from santa.protocol import PROTOCOL_VERSION, LanguagePreference
from santa.state import AppState, state_of

router = APIRouter()


class _Request(BaseModel):
    model_config = ConfigDict(extra="forbid")


class RegisterRequest(_Request):
    grant: Literal["register"]
    device_id: UUID
    pairing_code: SecretStr


class RefreshRequest(_Request):
    grant: Literal["refresh"]
    refresh_token: SecretStr


class TokenResponse(BaseModel):
    access_token: str
    refresh_token: str
    expires_in: int


class HealthResponse(BaseModel):
    status: Literal["ok"] = "ok"
    version: str
    protocol_version: str
    llm_configured: bool


class ConfigResponse(BaseModel):
    protocol_version: str
    max_message_chars: int
    languages: list[LanguagePreference]
    implemented_phase: int


@router.get("/health")
async def health(request: Request) -> HealthResponse:
    """Process health only. Makes no Claude call, so it cannot vouch for the key."""
    return HealthResponse(
        version=__version__,
        protocol_version=PROTOCOL_VERSION,
        llm_configured=state_of(request).llm.configured,
    )


def _tokens(state: AppState, device_id: UUID) -> TokenResponse:
    return TokenResponse(
        access_token=state.tokens.issue(device_id, "access"),
        refresh_token=state.tokens.issue(device_id, "refresh"),
        expires_in=state.tokens.lifetime("access"),
    )


@router.post("/v1/auth/device")
async def auth_device(
    request: Request,
    body: Annotated[RegisterRequest | RefreshRequest, Body(discriminator="grant")],
) -> TokenResponse:
    state = state_of(request)
    if isinstance(body, RefreshRequest):
        try:
            identity = state.tokens.verify(body.refresh_token.get_secret_value(), "refresh")
        except InvalidTokenError as error:
            log("refresh_rejected", reason=str(error))
            raise HTTPException(401, "Refresh token is invalid or expired") from error
        return _tokens(state, identity.device_id)

    if state.pairing_throttle.blocked():
        raise HTTPException(429, "Too many failed pairing attempts. Wait a minute.")
    expected = state.settings.pairing_code.get_secret_value()
    given = body.pairing_code.get_secret_value()
    if not secrets.compare_digest(given.encode(), expected.encode()):
        state.pairing_throttle.record_failure()
        log("pairing_rejected", device_id=body.device_id)
        raise HTTPException(401, "Wrong pairing code")
    log("device_paired", device_id=body.device_id)
    return _tokens(state, body.device_id)


@router.get("/v1/config")
async def config(
    request: Request, authorization: Annotated[str | None, Header()] = None
) -> ConfigResponse:
    state = state_of(request)
    try:
        state.tokens.verify(bearer_token(authorization) or "", "access")
    except InvalidTokenError as error:
        raise HTTPException(401, "Access token is missing, invalid or expired") from error
    return ConfigResponse(
        protocol_version=PROTOCOL_VERSION,
        max_message_chars=state.settings.max_message_chars,
        languages=list(LanguagePreference),
        implemented_phase=2,
    )
