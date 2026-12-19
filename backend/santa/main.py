"""App factory. Run: uv run uvicorn --factory santa.main:create_app"""

import logging
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

from fastapi import FastAPI

from santa import __version__
from santa.agents.conversation import Conversation, SessionStore
from santa.api import rest, ws
from santa.auth.tokens import TokenService
from santa.core.config import PROVIDERS, Settings
from santa.core.logging import configure_logging, log
from santa.llm.base import LLMClient
from santa.llm.factory import create_llm
from santa.llm.retry import RetryingClient
from santa.state import AppState


def create_app(settings: Settings | None = None, llm: LLMClient | None = None) -> FastAPI:
    settings = settings or Settings()
    configure_logging(settings.log_level)
    client = llm or create_llm(settings)

    @asynccontextmanager
    async def lifespan(_: FastAPI) -> AsyncIterator[None]:
        log(
            "server_started",
            provider=settings.llm_provider,
            model=settings.llm_model,
            llm=type(client).__name__,
            llm_configured=client.configured,
        )
        if not client.configured:
            log(
                "llm_not_configured",
                level=logging.ERROR,
                hint=f"Set {PROVIDERS[settings.llm_provider].key_variable} in backend/.env. "
                "Until then every message gets an error, never a made-up reply.",
            )
        yield
        await client.close()

    app = FastAPI(title="SANTA backend", version=__version__, lifespan=lifespan)
    app.state.santa = AppState(
        settings=settings,
        llm=client,
        tokens=TokenService(settings),
        sessions=SessionStore(settings.max_sessions),
        conversation=Conversation(
            RetryingClient(client, settings.llm_first_text_seconds), settings.max_history_turns
        ),
    )
    app.include_router(rest.router)
    app.include_router(ws.router)
    return app
