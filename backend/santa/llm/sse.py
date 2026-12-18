"""Server-sent events shared by the HTTP providers."""

import json
from collections.abc import AsyncGenerator
from typing import Any

import httpx

from santa.llm.base import LLMError
from santa.protocol import ErrorCode

# Reasoning can keep a stream silent for a while before the first answer token.
TIMEOUT = httpx.Timeout(connect=10.0, read=300.0, write=30.0, pool=10.0)


async def json_events(
    response: httpx.Response, provider: str
) -> AsyncGenerator[dict[str, Any], None]:
    """Yield the JSON object of each `data:` line, stopping at `data: [DONE]`."""
    async for line in response.aiter_lines():
        if not line.startswith("data:"):
            continue
        data = line[5:].strip()
        if data == "[DONE]":
            return
        try:
            event = json.loads(data)
        except json.JSONDecodeError as error:
            raise LLMError(
                ErrorCode.LLM_UNAVAILABLE,
                f"{provider} sent a reply SANTA could not read. Try again.",
                retryable=True,
            ) from error
        if isinstance(event, dict):
            yield event
