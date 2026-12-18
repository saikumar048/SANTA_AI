"""Chooses the LLM implementation from SANTA_LLM_PROVIDER."""

from santa.core.config import Settings
from santa.llm.base import LLMClient
from santa.llm.claude import ClaudeClient
from santa.llm.xai import XaiClient

KEY_VARIABLES = {"anthropic": "ANTHROPIC_API_KEY", "xai": "XAI_API_KEY"}


def create_llm(settings: Settings) -> LLMClient:
    if settings.llm_provider == "xai":
        return XaiClient(settings)
    return ClaudeClient(settings)
