"""Language detection without a model call, so it adds no delay, cost or failure of its own.

1. Scripts. Telugu, Tamil, Kannada, Malayalam and Devanagari letters identify the language.
2. Words. Text in Latin letters is compared with short lists of common romanized words
   (lexicon.py) and a few verb endings, against common English words.

Known limits:
- Devanagari is always reported as Hindi, so Marathi and Nepali are mislabelled.
- English words that speech recognition writes in an Indian script ("అలారం సెట్") are not
  recognized as English, so `code_mixed` is false for them.
- Short romanized text may fit several languages. Confidence is then low, and a tie that the
  conversation so far cannot break is reported as undetermined.
- Languages other than the six are undetermined, or low-confidence English if they share words.
"""

import re
from collections import Counter
from dataclasses import dataclass

from santa.language.lexicon import ENDINGS, ENGLISH, ENGLISH_GRAMMAR, ROMANIZED
from santa.protocol import DetectedLanguage, Script

NATIVE_SCRIPT = {
    DetectedLanguage.ENGLISH: Script.LATIN,
    DetectedLanguage.TELUGU: Script.TELUGU,
    DetectedLanguage.HINDI: Script.DEVANAGARI,
    DetectedLanguage.TAMIL: Script.TAMIL,
    DetectedLanguage.KANNADA: Script.KANNADA,
    DetectedLanguage.MALAYALAM: Script.MALAYALAM,
}
_LANGUAGE_OF = {script: language for language, script in NATIVE_SCRIPT.items()}
_BLOCKS = {
    Script.DEVANAGARI: (0x0900, 0x097F),
    Script.TAMIL: (0x0B80, 0x0BFF),
    Script.TELUGU: (0x0C00, 0x0C7F),
    Script.KANNADA: (0x0C80, 0x0CFF),
    Script.MALAYALAM: (0x0D00, 0x0D7F),
}
# Danda and double danda sit in the Devanagari block but punctuate other scripts too.
_SHARED = {0x0964, 0x0965}
# Vowel signs are not word characters to Python's re, so words are split on what cannot be in one.
_SEPARATORS = re.compile(r"[\s\d!-&(-/:-@\[-`{-~\u0964\u0965\u2010-\u2015\u2026]+")
# Below this share of Indian-script words, the sentence around them decides the language:
# "what does నమస్కారం mean" is English.
_INDIC_SHARE = 0.3


@dataclass(frozen=True)
class Detection:
    language: DetectedLanguage
    script: Script
    confidence: float
    code_mixed: bool

    @property
    def known(self) -> bool:
        return self.language is not DetectedLanguage.UNDETERMINED

    @property
    def romanized(self) -> bool:
        """An Indian language written in Latin letters."""
        return self.known and self.script is not NATIVE_SCRIPT[self.language]


def detect(text: str, hint: DetectedLanguage | None = None) -> Detection:
    """`hint` is the conversation's language so far. It only breaks ties."""
    words = [w for w in _SEPARATORS.split(text.lower().replace("\u2019", "'")) if w]
    scripts = [(word, script) for word in words if (script := _script(word)) is not None]
    latin = [word for word, script in scripts if script is Script.LATIN]
    indic = Counter(script for _, script in scripts if script is not Script.LATIN)

    if indic and sum(indic.values()) >= _INDIC_SHARE * len(scripts):
        script, count = indic.most_common(1)[0]
        confidence = round(0.99 * count / sum(indic.values()), 2)
        mixed = bool(latin) or len(indic) > 1
        return Detection(_LANGUAGE_OF[script], script, confidence, mixed)
    if latin:
        found = _detect_latin(latin, hint)
        if indic and found.known:
            return Detection(found.language, found.script, found.confidence, True)
        return found
    return Detection(DetectedLanguage.UNDETERMINED, Script.UNKNOWN, 0.0, False)


def _script(word: str) -> Script | None:
    """The script of the word's first letter that belongs to a supported script."""
    for char in word:
        code = ord(char)
        if code in _SHARED:
            continue
        for script, (first, last) in _BLOCKS.items():
            if first <= code <= last:
                return script
        if char.isalpha() and code < 0x0250:
            return Script.LATIN
    return None


def _detect_latin(words: list[str], hint: DetectedLanguage | None) -> Detection:
    scores: Counter[DetectedLanguage] = Counter()
    english = grammar = 0
    for word in words:
        languages = [lang for lang, known in ROMANIZED.items() if word in known]
        if languages:
            # A word that several languages share is weaker evidence for each.
            for language in languages:
                scores[language] += 1 / len(languages)  # type: ignore[assignment]
        elif word in ENGLISH or word.removesuffix("'s") in ENGLISH:
            english += 1
            grammar += word in ENGLISH_GRAMMAR
        else:
            for language, ending in ENDINGS.items():
                if len(word) >= 6 and ending.search(word):
                    scores[language] += 0.6  # type: ignore[assignment]
                    break

    best = max(scores.values(), default=0)
    # English grammar words mean an English sentence that quotes an Indian word or two.
    if best and best >= grammar / 2:
        tied = [lang for lang, score in scores.items() if best - score < 0.01]
        if len(tied) > 1 and hint not in tied:
            return Detection(DetectedLanguage.UNDETERMINED, Script.LATIN, 0.0, english > 0)
        language = hint if len(tied) > 1 and hint is not None else tied[0]
        separation = best / sum(scores.values())
        evidence = min(1.0, best / 2)
        confidence = round(min(0.95, (separation + evidence) / 2), 2)
        return Detection(language, Script.LATIN, confidence, english > 0)
    if english:
        confidence = round(0.5 + 0.45 * english / len(words), 2)
        return Detection(DetectedLanguage.ENGLISH, Script.LATIN, confidence, best > 0)
    return Detection(DetectedLanguage.UNDETERMINED, Script.LATIN, 0.0, False)


def reply_tag(text: str, hint: DetectedLanguage | None) -> str | None:
    """BCP 47 tag for a reply: "te", or "te-Latn" for romanized Telugu. None if unknown.

    The phone picks a text-to-speech voice from it.
    """
    found = detect(text, hint)
    if not found.known:
        if hint is None or found.script is Script.UNKNOWN:
            return None
        found = Detection(hint, found.script, 0.0, False)
    return f"{found.language}-{found.script}" if found.romanized else str(found.language)
