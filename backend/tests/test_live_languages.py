"""Reply language and script with the REAL provider in .env. Billed: one call per case.

Run: SANTA_LIVE_TEST=1 uv run pytest -m live -s tests/test_live_languages.py
"""

import os
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient

from santa.core.config import Settings
from santa.main import create_app
from tests.conftest import bearer
from tests.test_ws import read_reply, user_text

CASES = [
    ("Tell me one short fact about the Moon.", "match", "en"),
    ("నాకు ఒక చిన్న జోక్ చెప్పు", "match", "te"),
    ("naaku oka chinna joke cheppu please", "match", "te-Latn"),
    ("naaku oka chinna joke cheppu please", "native", "te"),
    ("मुझे एक छोटा चुटकुला सुनाओ", "match", "hi"),
    ("எனக்கு ஒரு சிறிய ஜோக் சொல்லு", "match", "ta"),
    ("ನನಗೆ ಒಂದು ಚಿಕ್ಕ ಜೋಕ್ ಹೇಳು", "match", "kn"),
    ("എനിക്ക് ഒരു ചെറിയ തമാശ പറയൂ", "match", "ml"),
]


@pytest.mark.live
@pytest.mark.skipif(os.environ.get("SANTA_LIVE_TEST") != "1", reason="real calls not enabled")
@pytest.mark.parametrize(("text", "script", "expected"), CASES)
def test_live_reply_language(text: str, script: str, expected: str) -> None:
    settings = Settings()
    app = create_app(settings)
    token = app.state.santa.tokens.issue(uuid4(), "access")
    with (
        TestClient(app) as client,
        client.websocket_connect("/v1/ws", headers=bearer(token)) as ws,
    ):
        ws.send_json(user_text(text, reply_script=script))
        _, done = read_reply(ws)
    print(f"\n[{settings.llm_model}] {text} ({script})\n-> {done['payload']}")
    assert done["type"] == "assistant_done", done["payload"]
    assert done["payload"]["reply_language"] == expected
