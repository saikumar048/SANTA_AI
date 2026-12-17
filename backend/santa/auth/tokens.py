"""Stateless device tokens (HS256 JWT).

Phase 1 limitation: a single device cannot be revoked. Rotating SANTA_JWT_SECRET
revokes every device at once.
"""

import time
from dataclasses import dataclass
from typing import Literal
from uuid import UUID

import jwt

from santa.core.config import Settings

_ALGORITHM = "HS256"
_ISSUER = "santa-backend"
TokenUse = Literal["access", "refresh"]


class InvalidTokenError(Exception):
    pass


@dataclass(frozen=True)
class DeviceIdentity:
    device_id: UUID
    expires_at: float

    @property
    def expired(self) -> bool:
        return time.time() >= self.expires_at


class TokenService:
    def __init__(self, settings: Settings) -> None:
        self._secret = settings.jwt_secret.get_secret_value()
        self._lifetimes: dict[TokenUse, int] = {
            "access": settings.access_token_seconds,
            "refresh": settings.refresh_token_seconds,
        }

    def lifetime(self, use: TokenUse) -> int:
        return self._lifetimes[use]

    def issue(self, device_id: UUID, use: TokenUse) -> str:
        now = int(time.time())
        claims = {
            "iss": _ISSUER,
            "sub": str(device_id),
            "use": use,
            "iat": now,
            "exp": now + self._lifetimes[use],
        }
        return jwt.encode(claims, self._secret, algorithm=_ALGORITHM)

    def verify(self, token: str, use: TokenUse) -> DeviceIdentity:
        try:
            claims = jwt.decode(
                token,
                self._secret,
                algorithms=[_ALGORITHM],
                issuer=_ISSUER,
                options={"require": ["exp", "iat", "sub", "iss"]},
            )
            # Without this check a 30-day refresh token would work as an access token.
            if claims.get("use") != use:
                raise InvalidTokenError("wrong token use")
            return DeviceIdentity(UUID(claims["sub"]), float(claims["exp"]))
        except (jwt.InvalidTokenError, ValueError) as error:
            raise InvalidTokenError(str(error)) from error


def bearer_token(header: str | None) -> str | None:
    scheme, _, token = (header or "").partition(" ")
    return token if scheme.lower() == "bearer" and token else None


class PairingThrottle:
    """Caps failed pairing attempts across all callers, so the code cannot be guessed."""

    def __init__(self, max_failures: int = 5, window_seconds: float = 60.0) -> None:
        self._max = max_failures
        self._window = window_seconds
        self._failures: list[float] = []

    def blocked(self) -> bool:
        cutoff = time.monotonic() - self._window
        self._failures = [t for t in self._failures if t > cutoff]
        return len(self._failures) >= self._max

    def record_failure(self) -> None:
        self._failures.append(time.monotonic())
