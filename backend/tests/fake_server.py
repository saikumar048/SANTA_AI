"""Backend with a FAKE LLM, for checking the app without an API key. Never deploy this.

Run: uv run python -m tests.fake_server [seconds_between_chunks]

Replies are canned and say so. Secrets are random for each run unless set in the environment.
"""

import os
import secrets
import sys

import uvicorn

from santa.core.config import Settings
from santa.main import create_app
from tests.fakes import FakeLLM

CHUNKS = [
    "[FAKE LLM, not Claude] ",
    "ఇది ",
    "పరీక్ష ",
    "సమాధానం. ",
    "This is ",
    "a canned ",
    "test reply.",
]

if __name__ == "__main__":
    os.environ.setdefault("SANTA_LLM_MODEL", "claude-fake-model")
    os.environ.setdefault("SANTA_JWT_SECRET", secrets.token_urlsafe(48))
    os.environ.setdefault("SANTA_PAIRING_CODE", secrets.token_hex(5))
    settings = Settings(_env_file=None)
    print("Pairing code:", settings.pairing_code.get_secret_value(), flush=True)
    delay = float(sys.argv[1]) if len(sys.argv) > 1 else 0.3
    uvicorn.run(create_app(settings, FakeLLM(CHUNKS, delay)), port=8000, log_level="warning")
