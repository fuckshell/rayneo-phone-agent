"""Low-rate Gemini vision frames uploaded by Phone AI.

The Android client sends one JPEG at a time. Keeping the Gemini key and the
model call on the bridge avoids putting credentials in the APK and lets the
existing phone relay authentication protect every frame.
"""
from __future__ import annotations

import base64
import json
import os
import urllib.error
import urllib.request
from typing import Any

from .gemini_config import gemini_model


MAX_FRAME_BYTES = 4 * 1024 * 1024
MAX_PROMPT_CHARS = 1000
DEFAULT_PROMPT = "请简洁描述当前摄像头画面中值得注意的内容。如果画面没有明显变化，只回答‘画面没有明显变化’。"


class GeminiVideoError(Exception):
    def __init__(self, code: str, message: str, status_code: int = 503):
        super().__init__(message)
        self.code = code
        self.message = message
        self.status_code = status_code


class GeminiVideoService:
    def __init__(self, *, request=urllib.request.urlopen):
        self.request = request

    @staticmethod
    def _frame(value: object) -> bytes:
        if not isinstance(value, str):
            raise GeminiVideoError("invalid_frame", "视频帧无效", 400)
        try:
            frame = base64.b64decode(value, validate=True)
        except (ValueError, base64.binascii.Error):
            raise GeminiVideoError("invalid_frame", "视频帧无效", 400) from None
        if len(frame) > MAX_FRAME_BYTES:
            raise GeminiVideoError("frame_too_large", "视频帧过大，请降低摄像头分辨率", 413)
        if len(frame) < 5 or not frame.startswith(b"\xff\xd8\xff") or not frame.endswith(b"\xff\xd9"):
            raise GeminiVideoError("invalid_frame", "只支持 JPEG 视频帧", 400)
        return frame

    @staticmethod
    def _prompt(value: object) -> str:
        if value is None:
            return DEFAULT_PROMPT
        if not isinstance(value, str) or len(value.strip()) > MAX_PROMPT_CHARS:
            raise GeminiVideoError("invalid_prompt", "视频提示词过长", 400)
        return value.strip() or DEFAULT_PROMPT

    def handle(self, request: dict[str, Any]) -> dict[str, Any]:
        if not isinstance(request, dict):
            raise GeminiVideoError("invalid_request", "视频请求格式无效", 400)
        key = os.environ.get("GEMINI_API_KEY") or os.environ.get("GOOGLE_API_KEY")
        if not key:
            raise GeminiVideoError("missing_gemini_key", "电脑端尚未配置 Gemini API Key", 503)
        frame = self._frame(request.get("image_base64"))
        prompt = self._prompt(request.get("prompt"))
        model = gemini_model()
        body = json.dumps({"contents": [{"parts": [
            {"text": prompt},
            {"inline_data": {"mime_type": "image/jpeg",
                             "data": base64.b64encode(frame).decode("ascii")}},
        ]}], "generationConfig": {
            "temperature": 0.2,
            "maxOutputTokens": 256,
            "thinkingConfig": {"thinkingLevel": "low"},
        }}).encode("utf-8")
        request_obj = urllib.request.Request(
            f"https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent",
            data=body,
            headers={"Content-Type": "application/json", "x-goog-api-key": key},
            method="POST")
        try:
            with self.request(request_obj, timeout=45) as response:
                payload = json.loads(response.read().decode("utf-8"))
        except urllib.error.HTTPError as exc:
            exc.close()
            if exc.code == 429:
                raise GeminiVideoError("model_rate_limited", "Gemini 当前请求过多，请稍后重试", 429) from None
            if exc.code in (401, 403):
                raise GeminiVideoError("invalid_gemini_key", "Gemini API Key 无效或没有权限", 503) from None
            raise GeminiVideoError("model_unavailable", "Gemini 视频分析暂时不可用", 503) from None
        except (urllib.error.URLError, TimeoutError, OSError, ValueError, KeyError, IndexError, TypeError):
            raise GeminiVideoError("model_unavailable", "Gemini 视频分析暂时不可用", 503) from None
        try:
            parts = payload["candidates"][0]["content"]["parts"]
            text = "".join(part.get("text", "") for part in parts if isinstance(part, dict)).strip()
        except (KeyError, IndexError, TypeError):
            text = ""
        if not text:
            raise GeminiVideoError("invalid_model_response", "Gemini 没有返回视频分析结果", 502)
        return {"text": text[:2000], "model": model}
