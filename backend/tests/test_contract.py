"""Backend half of the contract. ContractTest.kt runs the same files on Android's side."""

import json
from pathlib import Path

import pytest

from santa.protocol import any_message_adapter
from tests.update_contract import CONTRACT, describe, render

FIXTURES = sorted((CONTRACT / "fixtures").glob("*.json"))


def test_protocol_json_matches_the_models() -> None:
    assert (CONTRACT / "protocol.json").read_text() == render(), (
        "Run: uv run python -m tests.update_contract"
    )


@pytest.mark.parametrize("path", FIXTURES, ids=lambda p: p.stem)
def test_fixture_round_trips(path: Path) -> None:
    raw = json.loads(path.read_text("utf-8"))
    assert any_message_adapter.validate_python(raw).model_dump(mode="json") == raw


def test_fixtures_cover_every_message_and_field() -> None:
    covered: dict[str, set[str]] = {}
    for path in FIXTURES:
        raw = json.loads(path.read_text("utf-8"))
        covered.setdefault(raw["type"], set()).update(raw["payload"])
    assert covered == {name: set(fields) for name, fields in describe()["messages"].items()}
