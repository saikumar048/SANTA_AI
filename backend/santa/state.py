"""Objects shared by all requests of one app instance."""

from dataclasses import dataclass, field

from starlette.requests import HTTPConnection

from santa.agents.conversation import Conversation, SessionStore
from santa.auth.tokens import PairingThrottle, TokenService
from santa.core.config import Settings
from santa.llm.base import LLMClient


@dataclass
class AppState:
    settings: Settings
    llm: LLMClient
    tokens: TokenService
    sessions: SessionStore
    conversation: Conversation
    pairing_throttle: PairingThrottle = field(default_factory=PairingThrottle)


def state_of(connection: HTTPConnection) -> AppState:
    state = connection.app.state.santa
    assert isinstance(state, AppState)  # noqa: S101 - narrows Starlette's untyped state
    return state
