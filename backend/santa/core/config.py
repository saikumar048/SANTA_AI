"""Runtime settings. Every secret comes from the environment or backend/.env."""

import re
from dataclasses import dataclass
from pathlib import Path
from typing import Literal

from pydantic import Field, SecretStr, field_validator, model_validator
from pydantic_settings import BaseSettings, SettingsConfigDict

BACKEND_DIR = Path(__file__).resolve().parents[2]


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_prefix="SANTA_",
        env_file=BACKEND_DIR / ".env",
        extra="ignore",
        hide_input_in_errors=True,  # A rejected secret must not be printed at startup.
    )

    llm_provider: Literal["anthropic", "xai", "gemini", "openrouter"] = "anthropic"
    llm_model: str = Field(min_length=1)
    llm_effort: Literal["none", "minimal", "low", "medium", "high", "xhigh", "max"] | None = None
    llm_max_tokens: int = Field(default=16000, ge=256)
    # A provider that sends nothing for this long is given up on.
    llm_first_text_seconds: float = Field(default=90, gt=0)

    anthropic_api_key: SecretStr | None = Field(default=None, validation_alias="ANTHROPIC_API_KEY")
    llm_refusal_fallback: bool = False  # Anthropic only

    xai_api_key: SecretStr | None = Field(default=None, validation_alias="XAI_API_KEY")
    xai_base_url: str = "https://api.grok.com/v1"

    gemini_api_key: SecretStr | None = Field(default=None, validation_alias="GEMINI_API_KEY")
    gemini_base_url: str = "https://generativelanguage.googleapis.com/v1beta"

    openrouter_api_key: SecretStr | None = Field(
        default=None, validation_alias="OPENROUTER_API_KEY"
    )
    openrouter_base_url: str = "https://openrouter.ai/api/v1"
    # Route only to Zero Data Retention endpoints. Fewer models qualify.
    openrouter_zdr: bool = False

    jwt_secret: SecretStr = Field(min_length=32)
    pairing_code: SecretStr = Field(min_length=8)
    access_token_seconds: int = Field(default=15 * 60, ge=1)
    refresh_token_seconds: int = Field(default=30 * 24 * 3600, ge=60)

    max_message_chars: int = Field(default=8000, ge=1)
    max_history_turns: int = Field(default=40, ge=1)
    max_sessions: int = Field(default=1000, ge=1)

    log_level: Literal["DEBUG", "INFO", "WARNING", "ERROR"] = "INFO"

    @field_validator(
        "anthropic_api_key",
        "xai_api_key",
        "gemini_api_key",
        "openrouter_api_key",
        "llm_effort",
        mode="before",
    )
    @classmethod
    def _blank_is_unset(cls, value: object) -> object:
        return None if isinstance(value, str) and not value.strip() else value

    @model_validator(mode="after")
    def _model_matches_provider(self) -> "Settings":
        provider = PROVIDERS[self.llm_provider]
        if not re.fullmatch(provider.model_pattern, self.llm_model):
            raise ValueError(
                f"SANTA_LLM_PROVIDER is {self.llm_provider}, so SANTA_LLM_MODEL must be "
                f"{provider.model_hint}"
            )
        if self.llm_effort is not None and self.llm_effort not in provider.efforts:
            raise ValueError(
                f"SANTA_LLM_EFFORT={self.llm_effort} does not apply to {provider.name}; "
                f"use one of {', '.join(provider.efforts)} or leave it blank"
            )
        return self


@dataclass(frozen=True)
class Provider:
    name: str
    model_pattern: str
    model_hint: str
    key_variable: str
    efforts: tuple[str, ...]


PROVIDERS = {
    "anthropic": Provider(
        "Claude",
        r"claude-[a-z0-9.-]+",
        "a Claude model such as claude-opus-5-5",
        "ANTHROPIC_API_KEY",
        ("low", "medium", "high", "xhigh", "max"),
    ),
    "xai": Provider(
        "Grok",
        r"grok-[a-z0-9.-]+",
        "a Grok model such as grok-4.7",
        "XAI_API_KEY",
        ("none", "low", "medium", "high", "xhigh"),  # none works only on grok-4.3
    ),
    "gemini": Provider(
        "Gemini",
        r"gemini-[a-z0-9.-]+",
        "a Gemini model such as gemini-4-hydrogen",
        "GEMINI_API_KEY",
        ("minimal", "low", "medium", "high", "xhigh"),
    ),
    # OpenRouter IDs are author/slug, optionally ~author/slug (a -latest alias) and a
    # :variant suffix. All 472 IDs its model list returned on 2026-12-18 match this.
    "openrouter": Provider(
        "OpenRouter",
        r"~?[a-z0-9][a-z0-9._-]*/[a-z0-9][a-z0-9._-]*(:[a-z0-9-]+)?",
        "an OpenRouter model ID written author/slug, such as x-ai/grok-4.7",
        "OPENROUTER_API_KEY",
        ("none", "minimal", "low", "medium", "high", "xhigh", "max"),
    ),
}
