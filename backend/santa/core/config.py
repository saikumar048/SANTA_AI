"""Runtime settings. Every secret comes from the environment or backend/.env."""

from pathlib import Path
from typing import Literal

from pydantic import Field, SecretStr, field_validator
from pydantic_settings import BaseSettings, SettingsConfigDict

BACKEND_DIR = Path(__file__).resolve().parents[2]


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_prefix="SANTA_",
        env_file=BACKEND_DIR / ".env",
        extra="ignore",
        hide_input_in_errors=True,  # A rejected secret must not be printed at startup.
    )

    anthropic_api_key: SecretStr | None = Field(default=None, validation_alias="ANTHROPIC_API_KEY")
    llm_model: str = Field(min_length=1)
    llm_effort: Literal["low", "medium", "high", "xhigh", "max"] | None = None
    llm_max_tokens: int = Field(default=16000, ge=256)
    llm_refusal_fallback: bool = False

    jwt_secret: SecretStr = Field(min_length=32)
    pairing_code: SecretStr = Field(min_length=8)
    access_token_seconds: int = Field(default=15 * 60, ge=1)
    refresh_token_seconds: int = Field(default=30 * 24 * 3600, ge=60)

    max_message_chars: int = Field(default=8000, ge=1)
    max_history_turns: int = Field(default=40, ge=1)
    max_sessions: int = Field(default=1000, ge=1)

    log_level: Literal["DEBUG", "INFO", "WARNING", "ERROR"] = "INFO"

    @field_validator("anthropic_api_key", "llm_effort", mode="before")
    @classmethod
    def _blank_is_unset(cls, value: object) -> object:
        return None if isinstance(value, str) and not value.strip() else value
