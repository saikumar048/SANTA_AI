"""Regenerate contract/protocol.json from the Pydantic models.

Run: uv run python -m tests.update_contract
"""

import json
from pathlib import Path
from typing import Any

from pydantic import BaseModel

from santa import protocol as p

CONTRACT = Path(__file__).resolve().parents[2] / "contract"
MESSAGES: list[type[BaseModel]] = [
    p.UserText, p.Ping, p.Pong, p.LanguageInfo, p.AssistantTextDelta, p.AssistantDone, p.Error,
]  # fmt: skip


def payload_model(message: type[BaseModel]) -> type[BaseModel]:
    model = message.model_fields["payload"].annotation
    assert isinstance(model, type) and issubclass(model, BaseModel)
    return model


def describe() -> dict[str, Any]:
    return {
        "protocol_version": p.PROTOCOL_VERSION,
        "envelope_fields": sorted(p.UserText.model_fields),
        "messages": {
            m.model_fields["type"].default: sorted(payload_model(m).model_fields) for m in MESSAGES
        },
        "reserved_types": sorted(p.RESERVED_TYPES),
        "enums": {
            "language_preference": sorted(p.LanguagePreference),
            "detected_language": sorted(p.DetectedLanguage),
            "script": sorted(p.Script),
            "reply_script": sorted(p.ReplyScript),
            "error_code": sorted(p.ErrorCode),
            "stop_reason": sorted(p.StopReason),
        },
    }


def render() -> str:
    return json.dumps(describe(), indent=2) + "\n"


if __name__ == "__main__":
    (CONTRACT / "protocol.json").write_text(render())
