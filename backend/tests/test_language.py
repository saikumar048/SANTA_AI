"""Language detection on everyday sentences. A heuristic: these pass, others may not."""

import pytest

from santa.language import detect, reply_tag
from santa.protocol import DetectedLanguage as L

NATIVE = [
    ("నువ్వు ఎలా ఉన్నావు?", "te", "Telu", False),
    ("उदाहरण के लिए बताइए।", "hi", "Deva", False),
    ("நீங்கள் எப்படி இருக்கிறீர்கள்?", "ta", "Taml", False),
    ("ನೀವು ಹೇಗಿದ್ದೀರಿ?", "kn", "Knda", False),
    ("നിങ്ങൾക്ക് സുഖമാണോ?", "ml", "Mlym", False),
    ("నాకు 6 AM కి alarm set చెయ్యి", "te", "Telu", True),
    ("WhatsApp खोलो", "hi", "Deva", True),
]
ROMANIZED = [
    ("naaku oka alarm set cheyyi", "te", True),
    ("naaku alarm set cheyyi at 6 AM", "te", True),
    ("meeru ela unnaru", "te", False),
    ("repu weather ela untundi", "te", True),
    ("nuvvu em chestunnav", "te", False),
    ("mujhe kal subah 6 baje jagao", "hi", False),
    ("aap kaise hain", "hi", False),
    ("mera phone kahan hai", "hi", True),
    ("enakku oru alarm set pannunga", "ta", True),
    ("neenga eppadi irukkeenga", "ta", False),
    ("naalaikku weather eppadi irukkum", "ta", True),
    ("nanage ondu alarm set maadi", "kn", True),
    ("neevu hegiddira", "kn", False),
    ("enikku oru alarm set cheyyu", "ml", True),
    ("ningalkku sukhamano", "ml", False),
]
ENGLISH = [
    ("Set an alarm for 6 AM", False),
    ("What is the capital of India?", False),
    ("hello", False),
    ("Don’t call me at the office today", False),
    ("Please send a message to Ravi and Kiran", False),
    ("What does naaku mean in Telugu?", True),
    ("what does నమస్కారం mean", True),
]


@pytest.mark.parametrize(("text", "language", "script", "mixed"), NATIVE)
def test_indian_scripts(text: str, language: str, script: str, mixed: bool) -> None:
    found = detect(text)
    assert (found.language, found.script, found.code_mixed) == (language, script, mixed)
    assert found.confidence > 0.9
    assert not found.romanized


@pytest.mark.parametrize(("text", "language", "mixed"), ROMANIZED)
def test_romanized(text: str, language: str, mixed: bool) -> None:
    found = detect(text)
    assert (found.language, found.script, found.code_mixed) == (language, "Latn", mixed)
    assert found.confidence >= 0.6
    assert found.romanized


@pytest.mark.parametrize(("text", "mixed"), ENGLISH)
def test_english(text: str, mixed: bool) -> None:
    found = detect(text)
    assert (found.language, found.script, found.code_mixed) == ("en", "Latn", mixed)
    assert found.confidence >= 0.6


@pytest.mark.parametrize("text", ["", "123", "👍", "こんにちは", "।"])
def test_nothing_to_go_on(text: str) -> None:
    found = detect(text)
    assert (found.language, found.script, found.confidence) == ("und", "Zyyy", 0)


def test_ties_need_the_conversation() -> None:
    assert not detect("illa").known
    assert detect("illa", L.KANNADA).language == "kn"
    assert detect("illa", L.KANNADA).confidence < 0.6
    assert not detect("illa", L.HINDI).known


def test_hint_never_overrides_evidence() -> None:
    assert detect("What is the time?", L.TELUGU).language == "en"
    assert detect("aap kaise hain", L.TELUGU).language == "hi"


def test_reply_tags() -> None:
    assert reply_tag("സുഖമാണ്", None) == "ml"
    assert reply_tag("Nenu baagunnanu, meeru ela unnaru?", None) == "te-Latn"
    assert reply_tag("Sure, done.", L.ENGLISH) == "en"
    assert reply_tag("Xyzzy", None) is None
