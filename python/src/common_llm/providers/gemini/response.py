# -*- coding: utf-8 -*-
"""
规范 Gemini 事件边界，校验并合并同一次请求内的工具参数分片
创建日期：2026-12-17
修改日期：2026-12-17
"""

import base64
import binascii
import json
import math
import re
from collections.abc import AsyncGenerator
from typing import Any

import httpx2

from common_llm.core.types import is_blank_tool_field


class GeminiProtocolError(ValueError):
    """
    标识无法安全关联的工具调用或参数
    """


def require_valid(condition: object) -> None:
    if not condition:
        raise GeminiProtocolError("Gemini 返回了无法安全关联的工具调用或参数")


def validate_numbers(value: Any) -> None:
    if isinstance(value, (int, float)):
        require_valid(abs(value) <= 9007199254740991 and math.isfinite(value))
    elif isinstance(value, (list, dict)):
        for child in value.values() if isinstance(value, dict) else value:
            validate_numbers(child)


def normalize_fields(fields: dict[str, Any], *names: str) -> None:
    for key in list(fields):
        if key in names:
            continue

        for name in names:
            if key.replace("_", "").lower() != name.lower():
                continue

            alias = re.sub(r"([A-Z])", r"_\1", name).lower()
            require_valid(key == alias and (fields[key] is None or fields.get(name) is None))
            value = fields.pop(key)
            if value is not None or name not in fields:
                fields[name] = value

            break


def normalize_metadata(fields: dict[str, Any], *names: str) -> None:
    normalize_fields(fields, *names)
    for name in names:
        value = fields.get(name)
        if value is None:
            fields.pop(name, None)
            continue

        if name == "candidates":
            continue

        if name in (
            "index",
            "tokenCount",
            "startIndex",
            "endIndex",
            "promptTokenCount",
            "candidatesTokenCount",
            "totalTokenCount",
            "cachedContentTokenCount",
            "thoughtsTokenCount",
            "toolUsePromptTokenCount",
        ):
            require_valid(type(value) in (int, float) and 0 <= value <= 2147483647 and int(value) == value)
            fields[name] = int(value)
        elif name in ("avgLogprobs", "probabilityScore", "severityScore", "fps"):
            require_valid(type(value) in (int, float) and abs(value) <= 3.4028234663852886e38)
        elif name in ("willContinue", "blocked"):
            require_valid(isinstance(value, bool))
        elif name in ("content", "citationMetadata", "groundingMetadata", "promptFeedback", "usageMetadata", "response", "videoMetadata", "partMetadata", "mediaResolution"):
            require_valid(isinstance(value, dict))
            if name == "usageMetadata":
                normalize_metadata(
                    value,
                    "promptTokenCount",
                    "candidatesTokenCount",
                    "totalTokenCount",
                    "cachedContentTokenCount",
                    "thoughtsTokenCount",
                    "toolUsePromptTokenCount",
                    "trafficType",
                    "promptTokensDetails",
                    "cacheTokensDetails",
                    "candidatesTokensDetails",
                    "toolUsePromptTokensDetails",
                )
            elif name == "groundingMetadata":
                normalize_metadata(value, "groundingChunks", "groundingSupports", "sourceFlaggingUris")
            elif name == "promptFeedback":
                normalize_metadata(value, "blockReason", "blockReasonMessage", "safetyRatings")
            elif name == "citationMetadata":
                normalize_metadata(value, "citationSources")
            elif name == "videoMetadata":
                normalize_metadata(value, "startOffset", "endOffset", "fps")
            elif name == "mediaResolution":
                normalize_metadata(value, "level")
        elif name in (
            "safetyRatings",
            "citationSources",
            "parts",
            "groundingChunks",
            "groundingSupports",
            "sourceFlaggingUris",
            "promptTokensDetails",
            "cacheTokensDetails",
            "candidatesTokensDetails",
            "toolUsePromptTokensDetails",
        ):
            require_valid(isinstance(value, list))
            for entry in value:
                require_valid(isinstance(entry, dict))
                if name.endswith("TokensDetails"):
                    normalize_metadata(entry, "modality", "tokenCount")
                elif name == "citationSources":
                    normalize_metadata(entry, "uri", "license", "startIndex", "endIndex")
                elif name == "safetyRatings":
                    normalize_metadata(entry, "category", "probability", "severity", "blocked", "severityScore", "probabilityScore", "overwrittenThreshold")
        else:
            require_valid(isinstance(value, str))


def normalize_part(part: dict[str, Any]) -> None:
    complex_fields = ("functionCall", "functionResponse", "inlineData", "fileData", "executableCode", "codeExecutionResult")
    normalize_fields(part, "thought", "text", "thoughtSignature", *complex_fields)
    require_valid(part.get("text") is None or isinstance(part["text"], str))
    require_valid(part.get("thought") is None or isinstance(part["thought"], bool))
    has_content = part.get("text") is not None
    for field in complex_fields:
        if part.get(field) is not None:
            require_valid(not has_content and isinstance(part[field], dict))
            has_content = True

    normalize_metadata(part, "videoMetadata", "partMetadata", "mediaResolution")
    if isinstance(part.get("functionResponse"), dict):
        normalize_metadata(part["functionResponse"], "willContinue", "scheduling", "response", "parts")

    validate_strings(part.get("inlineData"), "mimeType", "data")
    validate_strings(part.get("fileData"), "mimeType", "fileUri")
    validate_strings(part.get("functionResponse"), "name", "id")
    validate_strings(part.get("executableCode"), "language", "code")
    validate_strings(part.get("codeExecutionResult"), "outcome", "output")
    normalize_base64(part, "thoughtSignature")
    if isinstance(part.get("inlineData"), dict):
        normalize_base64(part["inlineData"], "data")


def validate_strings(fields: Any, *names: str) -> None:
    if isinstance(fields, dict):
        normalize_fields(fields, *names)
        for name in names:
            require_valid(fields.get(name) is None or isinstance(fields[name], str))


def normalize_base64(fields: dict[str, Any], key: str) -> None:
    signature = fields.get(key)
    if signature is not None:
        require_valid(isinstance(signature, str))
        normalized = signature.replace("\r", "").replace("\n", "").replace("-", "+").replace("_", "/")
        if "=" not in normalized:
            normalized += "=" * (-len(normalized) % 4)

        try:
            encoded = base64.b64encode(base64.b64decode(normalized, validate=True)).decode()
        except (ValueError, binascii.Error) as error:
            raise GeminiProtocolError("Gemini 二进制字段编码无效") from error

        require_valid(encoded == normalized)
        if encoded:
            fields[key] = encoded
        else:
            fields.pop(key)


class GeminiResponse:
    def __init__(self) -> None:
        self.selected: int | None = None
        self.alternatives: dict[int, GeminiResponse] = {}
        self.ids: set[str] = set()
        self.pending: dict[str, Any] | None = None
        self.signature: str | None = None
        self.continued_path: str | None = None

    def append_argument(self, target: dict[str, Any], fragment: dict[str, Any]) -> None:
        require_valid(isinstance(fragment, dict))
        normalize_fields(fragment, "jsonPath", "willContinue", "stringValue", "numberValue", "boolValue", "nullValue")
        require_valid(fragment.get("willContinue") is None or isinstance(fragment["willContinue"], bool))
        path = fragment.get("jsonPath")
        if not isinstance(path, str) or not re.fullmatch(r"\$(?:\.[^.\[\]]+)+", path):
            raise GeminiProtocolError("不支持的 Gemini 工具参数路径")

        require_valid(not self.continued_path or self.continued_path == path)
        keys = path[2:].split(".")
        leaf = keys.pop()
        for key in keys:
            target = target.setdefault(key, {})
            require_valid(isinstance(target, dict))

        values: list[Any] = []
        for field in ("stringValue", "numberValue", "boolValue", "nullValue"):
            if field not in fragment:
                continue

            value = fragment[field]
            if field == "stringValue":
                require_valid(isinstance(value, str))
            elif field == "numberValue":
                require_valid(type(value) in (int, float))
            elif field == "boolValue":
                require_valid(isinstance(value, bool))
            else:
                require_valid(value is None or value == "NULL_VALUE")
                value = None

            values.append(value)

        require_valid(len(values) == 1)
        value = values[0]
        require_valid(not fragment.get("willContinue") or isinstance(value, str))
        if self.continued_path:
            require_valid(isinstance(value, str))
            value = target[leaf] + value
        else:
            require_valid(leaf not in target)

        target[leaf] = value
        self.continued_path = path if fragment.get("willContinue") else None

    def complete_part(self, part: dict[str, Any]) -> bool:
        normalize_part(part)
        call = part.get("functionCall")
        if call is None:
            return True

        require_valid(not part.get("thought"))
        normalize_fields(call, "id", "name", "args", "partialArgs", "willContinue")
        require_valid(call.get("willContinue") is None or isinstance(call["willContinue"], bool))
        if self.pending or call.get("partialArgs") is not None or call.get("willContinue"):
            require_valid(isinstance(call.get("partialArgs"), list) and call.get("args") in (None, {}))
            merged = self.pending or {
                "name": call.get("name"),
                "id": call.get("id"),
                "args": {},
            }
            for field in ("name", "id"):
                require_valid(call.get(field) is None or isinstance(call[field], str) and call[field] in ("", merged[field]))

            if part.get("thoughtSignature"):
                require_valid(not self.signature or self.signature == part["thoughtSignature"])
                self.signature = part["thoughtSignature"]

            for fragment in call["partialArgs"]:
                self.append_argument(merged["args"], fragment)

            if call.get("willContinue"):
                self.pending = merged
                return False

            require_valid(not self.continued_path)
            if self.signature:
                part["thoughtSignature"] = self.signature
                self.signature = None

            self.pending = None
            part["functionCall"] = call = merged

        name = call.get("name")
        require_valid(isinstance(name, str) and not is_blank_tool_field(name))
        vendor_id = call.get("id")
        if vendor_id is not None and vendor_id != "":
            require_valid(isinstance(vendor_id, str) and not is_blank_tool_field(vendor_id) and vendor_id not in self.ids)
            self.ids.add(vendor_id)

        require_valid(call.get("args") is None or isinstance(call["args"], dict))
        validate_numbers(call.get("args"))
        return True

    def normalize(self, payload: str, streaming: bool) -> str:
        try:
            root = json.loads(payload)
        except json.JSONDecodeError:
            return payload

        require_valid(isinstance(root, dict))
        normalize_metadata(root, "candidates", "responseId", "modelVersion", "usageMetadata", "promptFeedback")
        candidates = root.get("candidates", [])
        require_valid(isinstance(candidates, list))
        selected_position = -1
        seen: set[int] = set()
        for position, candidate in enumerate(candidates):
            require_valid(isinstance(candidate, dict))
            normalize_metadata(
                candidate,
                "index",
                "content",
                "finishReason",
                "finishMessage",
                "tokenCount",
                "safetyRatings",
                "citationMetadata",
                "groundingMetadata",
                "avgLogprobs",
            )
            index = candidate.get("index", position)
            require_valid(index not in seen)
            seen.add(index)
            if self.selected is None:
                self.selected = index

            if index == self.selected:
                selected_position = position
                parser = self
            else:
                if index not in self.alternatives:
                    self.alternatives[index] = GeminiResponse()

                parser = self.alternatives[index]

            parser.normalize_candidate(candidate, streaming)

        if selected_position > 0:
            candidates[0], candidates[selected_position] = candidates[selected_position], candidates[0]
        elif selected_position < 0 and candidates:
            root["candidates"] = []

        return json.dumps(root, ensure_ascii=False, separators=(",", ":"))

    def normalize_candidate(self, candidate: dict[str, Any], streaming: bool) -> None:
        content = candidate.get("content")
        if content is None:
            content = {}

        require_valid(isinstance(content, dict))
        normalize_fields(content, "role", "parts")
        validate_strings(content, "role")
        require_valid(content.get("parts") is None or isinstance(content["parts"], list))
        if content.get("parts"):
            parts = []
            for part in content["parts"]:
                if part is None:
                    continue

                require_valid(isinstance(part, dict))
                if self.complete_part(part):
                    parts.append(part)

            content["parts"] = parts

        require_valid(not self.pending or (streaming and candidate.get("finishReason") is None))


class GeminiStreamResponse(httpx2.Response):
    async def _iter_sse_lines(self) -> AsyncGenerator[str, None]:
        """
        仅按 CR 和 LF 分行，保留 JSON 字符串中的 Unicode 分隔符
        """
        pending: list[str] = []
        skip_lf = False
        async for chunk in self.aiter_text():
            start = 0
            for boundary in re.finditer(r"[\r\n]", chunk):
                index = boundary.start()
                if not (skip_lf and start == index and chunk[index] == "\n"):
                    pending.append(chunk[start:index])
                    yield "".join(pending)
                    pending.clear()

                skip_lf = chunk[index] == "\r"
                start = index + 1

            if start < len(chunk):
                pending.append(chunk[start:])
                skip_lf = False

        if pending:
            yield "".join(pending)

    async def aiter_lines(self) -> AsyncGenerator[str, None]:
        parser = GeminiResponse()
        lines: list[str] = []
        async for line in self._iter_sse_lines():
            line = line.removeprefix("\ufeff")
            if line.startswith("data:"):
                lines.append(line[5:].removeprefix(" "))
            elif not line and lines:
                payload = "\n".join(lines).strip()
                lines.clear()
                if payload:
                    yield "data: " + parser.normalize(payload, True)
                    yield ""

        payload = "\n".join(lines).strip()
        if payload:
            yield "data: " + parser.normalize(payload, True)
            yield ""

        require_valid(not parser.pending)


class GeminiHttpClient(httpx2.AsyncClient):
    async def send(self, request: httpx2.Request, *, stream: bool = False, **options: Any) -> httpx2.Response:
        response = await super().send(request, stream=stream, **options)
        if not response.is_success:
            return response

        media_type = response.headers.get("content-type", "").partition(";")[0].strip().lower()
        if stream and media_type == "text/event-stream" and request.url.path.endswith(":streamGenerateContent"):
            return GeminiStreamResponse(
                response.status_code,
                headers=response.headers,
                stream=response.stream,
                request=response.request,
                extensions=response.extensions,
            )

        if not stream and request.url.path.endswith(":generateContent"):
            payload = GeminiResponse().normalize(response.text, False)
            if payload != response.text:
                headers = httpx2.Headers(response.headers)
                headers.pop("content-encoding", None)
                headers.pop("content-length", None)
                return httpx2.Response(response.status_code, headers=headers, content=payload, request=request, extensions=response.extensions)

        return response
