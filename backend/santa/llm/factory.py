"""Chooses the LLM implementation from SANTA_LLM_PROVIDER."""

from santa.core.config import Settings
from santa.llm.base import LLMClient
from santa.llm.claude import ClaudeClient
from santa.llm.gemini import GeminiClient
from santa.llm.openrouter import OpenRouterClient
from santa.llm.xai import XaiClient


def create_llm(settings: Settings) -> LLMClient:
    if settings.llm_provider == "xai":
        return XaiClient(settings)
    if settings.llm_provider == "gemini":
        return GeminiClient(settings)
    if settings.llm_provider == "openrouter":
        return OpenRouterClient(settings)
    return ClaudeClient(settings)
