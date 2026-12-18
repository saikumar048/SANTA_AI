"""Runtime settings. Every secret comes from the environment or backend/.env."""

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

    llm_provider: Literal["anthropic", "xai"] = "anthropic"
    llm_model: str = Field(min_length=1)
    llm_effort: Literal["none", "low", "medium", "high", "xhigh", "max"] | None = None
    llm_max_tokens: int = Field(default=16000, ge=256)

    anthropic_api_key: SecretStr | None = Field(default=None, validation_alias="ANTHROPIC_API_KEY")
    llm_refusal_fallback: bool = False  # Anthropic only

    xai_api_key: SecretStr | None = Field(default=None, validation_alias="XAI_API_KEY")
    xai_base_url: str = "https://api.grok.com/v1"

    jwt_secret: SecretStr = Field(min_length=32)
    pairing_code: SecretStr = Field(min_length=8)
    access_token_seconds: int = Field(default=15 * 60, ge=1)
    refresh_token_seconds: int = Field(default=30 * 24 * 3600, ge=60)

    max_message_chars: int = Field(default=8000, ge=1)
    max_history_turns: int = Field(default=40, ge=1)
    max_sessions: int = Field(default=1000, ge=1)

    log_level: Literal["DEBUG", "INFO", "WARNING", "ERROR"] = "INFO"

    @field_validator("anthropic_api_key", "xai_api_key", "llm_effort", mode="before")
    @classmethod
    def _blank_is_unset(cls, value: object) -> object:
        return None if isinstance(value, str) and not value.strip() else value

    @model_validator(mode="after")
    def _model_matches_provider(self) -> "Settings":
        model = self.llm_model.lower()
        if self.llm_provider == "xai" and model.startswith("claude"):
            raise ValueError("SANTA_LLM_PROVIDER is xai but SANTA_LLM_MODEL names a Claude model")
        if self.llm_provider == "anthropic" and model.startswith("grok"):
            raise ValueError(
                "SANTA_LLM_PROVIDER is anthropic but SANTA_LLM_MODEL names a Grok model"
            )
        if self.llm_provider == "anthropic" and self.llm_effort == "none":
            raise ValueError("SANTA_LLM_EFFORT=none is an xAI setting; Claude accepts low to max")
        if self.llm_provider == "xai" and self.llm_effort == "max":
            raise ValueError("SANTA_LLM_EFFORT=max is a Claude setting; xAI accepts none to xhigh")
        return self
