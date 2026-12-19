"""Works out which language and script a message uses. See detect.py for how and its limits."""

from santa.language.detect import NATIVE_SCRIPT, Detection, detect, reply_tag

__all__ = ["NATIVE_SCRIPT", "Detection", "detect", "reply_tag"]
