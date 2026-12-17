"""Structured JSON logs.

Message text, tokens and pairing codes must never be logged: log ids, lengths and codes.
"""

import json
import logging
import sys
from datetime import UTC, datetime
from typing import Any

_logger = logging.getLogger("santa")


class JsonFormatter(logging.Formatter):
    def format(self, record: logging.LogRecord) -> str:
        entry: dict[str, Any] = {
            "ts": datetime.fromtimestamp(record.created, UTC).isoformat(timespec="milliseconds"),
            "level": record.levelname,
            "event": record.getMessage(),
            **getattr(record, "fields", {}),
        }
        if record.exc_info:
            entry["exception"] = self.formatException(record.exc_info)
        return json.dumps(entry, ensure_ascii=False, default=str)


def configure_logging(level: str) -> None:
    handler = logging.StreamHandler(sys.stdout)
    handler.setFormatter(JsonFormatter())
    _logger.handlers = [handler]
    _logger.setLevel(level)
    _logger.propagate = False


def log(event: str, *, level: int = logging.INFO, exc_info: bool = False, **fields: Any) -> None:
    _logger.log(level, event, exc_info=exc_info, extra={"fields": fields})
