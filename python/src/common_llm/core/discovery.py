# -*- coding: utf-8 -*-
"""
解析模型目录分页、服务端声明和适配器可用档位
创建日期：2026-12-31
修改日期：2026-12-31
"""
import asyncio
import json
import os
import re
from pathlib import Path
from tempfile import TemporaryDirectory
from typing import Any

import httpx2

from common_llm.config.models import AgentConfig
from common_llm.core.agent_support import resolve_executable
from common_llm.core.catalog import DEFAULT_CATALOG_OPTIONS, CatalogOptions, ModelCatalog, ModelInfo
from common_llm.core.errors import CommonLlmError, ErrorCategory, build_error, classify_http_status, is_quota_error
from common_llm.core.settings import ProviderSettings
from common_llm.version import __version__

_ENDPOINTS = {
    "openai": "https://api.openai.com/v1",
    "anthropic": "https://api.anthropic.com/v1",
    "gemini": "https://generativelanguage.googleapis.com/v1beta",
}
_MAX_BYTES = 4 * 1024 * 1024


def _text(value: Any) -> str | None:
    if isinstance(value, str) and value.strip():
        return value.strip()

    return None


def _limit(value: Any) -> int | None:
    return value if type(value) is int and value > 0 else None


def _protocol_error() -> CommonLlmError:
    return build_error(ErrorCategory.CLI_PROTOCOL_ERROR, "Codex 控制请求未返回有效响应", provider="codex")


class CodexProbe:
    """
    使用隔离的 app-server 进程查询模型或当前账号额度，不创建会话
    """

    def __init__(self, config: AgentConfig, scope: str) -> None:
        self.config = config
        self.scope = scope
        self.request_id = 0
        self.total = 0
        self.directory: TemporaryDirectory[str] | None = None
        self.process: asyncio.subprocess.Process | None = None

    async def __aenter__(self) -> "CodexProbe":
        executable = resolve_executable(self.config.executable_path, ["codex"], "codex")
        self.directory = TemporaryDirectory(prefix="common-llm-")
        directory = self.directory.name
        env = {"PATH": os.environ.get("PATH", os.defpath)}
        if self.scope == "current_account":
            env["HOME"] = str(Path.home())
            for key in ("USER", "CODEX_HOME"):
                if os.environ.get(key):
                    env[key] = os.environ[key]

            if self.config.home_directory:
                env["CODEX_HOME"] = self.config.home_directory
        else:
            env.update(HOME=directory, CODEX_HOME=directory)

        try:
            self.process = await asyncio.create_subprocess_exec(
                executable, "app-server", "--listen", "stdio://", cwd=directory, env=env,
                stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL,
                limit=min(self.config.max_line_bytes, self.config.max_output_bytes), start_new_session=os.name == "posix",
            )
            await self.call("initialize", {
                "clientInfo": {"name": "common_llm", "version": __version__},
                "capabilities": {"experimentalApi": True},
            })
            await self._send({"method": "initialized"})
            return self
        except BaseException:
            await self.close()
            raise

    async def __aexit__(self, *args: Any) -> None:
        await self.close()

    async def close(self) -> None:
        if self.process is not None and self.process.returncode is None:
            try:
                if os.name == "posix":
                    os.killpg(self.process.pid, 9)
                else:
                    self.process.kill()
            except ProcessLookupError:
                pass

            await self.process.communicate()

        if self.directory is not None:
            self.directory.cleanup()

    async def _send(self, message: dict[str, Any]) -> None:
        if self.process is None or self.process.stdin is None:
            raise _protocol_error()

        self.process.stdin.write((json.dumps(message) + "\n").encode())
        await self.process.stdin.drain()

    async def call(self, method: str, params: dict[str, Any]) -> dict[str, Any]:
        if self.process is None or self.process.stdout is None:
            raise _protocol_error()

        self.request_id += 1
        await self._send({"id": self.request_id, "method": method, "params": params})
        async for line in self.process.stdout:
            self.total += len(line)
            if self.total > self.config.max_output_bytes or len(line) > self.config.max_line_bytes:
                raise _protocol_error()

            message = json.loads(line)
            if not isinstance(message, dict) or message.get("id") != self.request_id or "method" in message:
                continue

            result = message.get("result")
            if not isinstance(result, dict) or "error" in message:
                raise _protocol_error()

            return result

        raise _protocol_error()


def read_context_window(row: dict[str, Any]) -> int | None:
    value = _limit(row.get("context_window", row.get("contextWindow", row.get("contextWindowTokens", row.get("max_context_window")))))
    percent = _limit(row.get("effective_context_window_percent", row.get("effectiveContextWindowPercent", 100)))
    if value is None or value > 9007199254740991 or percent is None or percent > 100:
        return None

    return value * percent // 100 or None


def _intersect(first: list[str] | None, second: list[str] | None) -> list[str] | None:
    if first is None:
        return second

    if second is None:
        return first

    levels = ("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra", "persistent")
    common = set(first).intersection(second)
    return sorted(common, key=lambda value: (levels.index(value) if value in levels else len(levels), value))


def _minimum(first: int | None, second: int | None) -> int | None:
    if first is None or second is None:
        return first or second

    return min(first, second)


def merge_claude_limits(model: ModelInfo, other: ModelInfo) -> None:
    model.declared_efforts = _intersect(model.declared_efforts, other.declared_efforts)
    model.context_window_tokens = _minimum(model.context_window_tokens, other.context_window_tokens)
    if model.supports_fast_mode is None or other.supports_fast_mode is False:
        model.supports_fast_mode = other.supports_fast_mode

    if model.supports_auto_mode is None or other.supports_auto_mode is False:
        model.supports_auto_mode = other.supports_auto_mode


def merge_declarations(model: ModelInfo, other: ModelInfo) -> None:
    for key, value in other.capabilities.items():
        model.capabilities[key] = value and model.capabilities.get(key, True)

    model.declared_efforts = _intersect(model.declared_efforts, other.declared_efforts)
    if model.default_effort != other.default_effort or (model.declared_efforts is not None and model.default_effort not in model.declared_efforts):
        model.default_effort = None

    if other.supports_fast_mode is not None:
        if model.supports_fast_mode is None:
            model.service_tiers = other.service_tiers
            model.supports_fast_mode = other.supports_fast_mode
        else:
            if not model.service_tiers and model.supports_fast_mode:
                model.service_tiers = other.service_tiers
            elif other.service_tiers or not other.supports_fast_mode:
                model.service_tiers = _intersect(model.service_tiers, other.service_tiers) or []
            has_fast_tier = not model.service_tiers and not other.service_tiers or bool({"fast", "priority"}.intersection(model.service_tiers))
            model.supports_fast_mode = model.supports_fast_mode and other.supports_fast_mode and has_fast_tier

    if model.supports_fast_mode is False and "fast" in model.capabilities:
        model.capabilities["fast"] = False

    model.max_input_tokens = _minimum(model.max_input_tokens, other.max_input_tokens)
    model.max_output_tokens = _minimum(model.max_output_tokens, other.max_output_tokens)
    model.context_window_tokens = _minimum(model.context_window_tokens, other.context_window_tokens)


def _read_model(row: dict[str, Any], provider_type: str) -> ModelInfo | None:
    model_id = _text(row.get("id"))
    methods: list[str] = []
    if provider_type == "gemini":
        model_id = (_text(row.get("name")) or "").removeprefix("models/")
        values = row.get("supportedGenerationMethods")
        if isinstance(values, list):
            for method in values:
                if isinstance(method, str):
                    methods.append(method)

    if provider_type == "codex":
        model_id = _text(row.get("model")) or model_id

    field = "id"
    if provider_type == "gemini":
        field = "name"
    elif provider_type == "codex" and _text(row.get("model")):
        field = "model"

    identity = row.get(field)
    if not model_id or not isinstance(identity, str) or identity != identity.strip() or not identity.isprintable() or model_id != model_id.strip():
        return None

    model = ModelInfo(
        id=model_id,
        display_name=_text(row.get("displayName")) or _text(row.get("display_name")) or model_id,
        description=_text(row.get("description")),
        is_default=row.get("isDefault") is True,
        default_effort=_text(row.get("defaultReasoningEffort")),
        methods=methods,
        version=_text(row.get("version")),
        lifecycle=_text(row.get("lifecycle")),
        context_window_tokens=read_context_window(row),
        max_input_tokens=_limit(row.get("inputTokenLimit")) or _limit(row.get("max_input_tokens")),
        max_output_tokens=_limit(row.get("outputTokenLimit")) or _limit(row.get("max_tokens")),
    )
    levels = row.get("supportedReasoningEfforts")
    if isinstance(levels, list):
        model.declared_efforts = []
        for level in levels:
            if isinstance(level, dict):
                name = _text(level.get("reasoningEffort"))
                description = _text(level.get("description"))
            else:
                name = _text(level)
                description = None

            if name is None:
                model.declared_efforts = None
                break

            if name not in model.declared_efforts:
                model.declared_efforts.append(name)

            if description:
                model.effort_descriptions[name] = description

    capabilities = row.get("capabilities")
    if isinstance(capabilities, dict):
        for feature, detail in capabilities.items():
            if isinstance(detail, dict) and isinstance(detail.get("supported"), bool):
                model.capabilities[feature] = detail["supported"]

        effort = capabilities.get("effort")
        if provider_type == "anthropic" and isinstance(effort, dict):
            if effort.get("supported") is False:
                model.declared_efforts = []
            else:
                for level_name in ("low", "medium", "high", "xhigh", "max"):
                    entry = effort.get(level_name)
                    if isinstance(entry, dict) and isinstance(entry.get("supported"), bool):
                        if model.declared_efforts is None:
                            model.declared_efforts = []

                        if entry["supported"] and level_name not in model.declared_efforts:
                            model.declared_efforts.append(level_name)

    modalities = row.get("inputModalities")
    if provider_type == "codex" and isinstance(modalities, list):
        model.capabilities["vision"] = "image" in modalities and model.capabilities.get("vision", True)

    if methods:
        model.capabilities["embeddings"] = "embedContent" in methods or "batchEmbedContents" in methods

    tiers = row.get("serviceTiers")
    if isinstance(tiers, list):
        for tier in tiers:
            tier_id = _text(tier.get("id")) if isinstance(tier, dict) else _text(tier)
            if tier_id and tier_id not in model.service_tiers:
                model.service_tiers.append(tier_id)

        model.supports_fast_mode = "fast" in model.service_tiers or "priority" in model.service_tiers

    for key in ("tools", "reasoning", "vision", "file_input", "fast"):
        for value in (row.get("supports_" + key), capabilities.get(key) if isinstance(capabilities, dict) else None):
            if isinstance(value, bool):
                model.capabilities[key] = value and model.capabilities.get(key, True)

    for flag in (row.get("supportsFastMode"), row.get("supports_fast_mode"), model.capabilities.get("fast")):
        if isinstance(flag, bool):
            model.supports_fast_mode = flag and model.supports_fast_mode is not False
            model.capabilities["fast"] = model.supports_fast_mode

    alternate = row.get("reasoning_efforts")
    if isinstance(alternate, list):
        declared: list[str] = []
        for entry in alternate:
            if isinstance(entry, str) and entry.strip() and entry.strip() not in declared:
                declared.append(entry.strip())

        model.declared_efforts = _intersect(model.declared_efforts, declared)

    if model.capabilities.get("reasoning") is False:
        model.declared_efforts = []

    return model


def _has_invalid_declaration(row: dict[str, Any]) -> bool:
    flags = row.get("capabilities", {})
    if not isinstance(flags, dict):
        return True

    for key in ("tools", "reasoning", "vision", "file_input", "fast"):
        if "supports_" + key in row and not isinstance(row["supports_" + key], bool):
            return True

        value = flags.get(key, False)
        if isinstance(value, dict):
            value = value.get("supported")

        if not isinstance(value, bool):
            return True

    if "reasoning_efforts" in row:
        levels = row["reasoning_efforts"]
        if not isinstance(levels, list):
            return True

        for level in levels:
            if not isinstance(level, str) or not level.strip():
                return True

    return False


class CatalogPages:
    """
    仅使用服务端返回的游标续页，遇到重复或缺失游标保留已读取的记录
    """

    def __init__(self, provider: str, kind: str, scope: str, current: str | None = None, options: CatalogOptions = DEFAULT_CATALOG_OPTIONS) -> None:
        self.kind = kind
        self.options = options
        self.page_count = 0
        self.seen: set[str] = set()
        if options.cursor:
            self.seen.add(options.cursor)

        self.ids: dict[str, ModelInfo] = {}
        self.catalog = ModelCatalog(
            next_cursor=options.cursor, provider=provider, source_type="cli" if kind == "codex" else "api",
            source="model/list" if kind == "codex" else "models", scope=scope, status="complete", models=[], current_model=current,
        )

    def warn(self, reason: str) -> None:
        self.catalog.status = "partial"
        if reason not in self.catalog.warnings:
            self.catalog.warnings.append(reason)

    def append(self, page: dict[str, Any]) -> bool:
        self.page_count += 1
        rows = page.get("models" if self.kind == "gemini" else "data")
        if not isinstance(rows, list):
            raise ValueError("无效模型列表")

        for row in rows:
            if isinstance(row, dict) and ((row.get("hidden") is True and not self.options.include_hidden) or row.get("lifecycle") == "retired"):
                continue

            model = _read_model(row, self.kind) if isinstance(row, dict) else None
            if model is None:
                self.catalog.discarded_rows += 1
                continue

            if self.kind != "codex" and _has_invalid_declaration(row):
                self.warn("invalid_capabilities")

            if model.methods and "generateContent" not in model.methods and "streamGenerateContent" not in model.methods:
                continue

            if model.id not in self.ids:
                self.catalog.models.append(model)
                self.ids[model.id] = model
            else:
                merge_declarations(self.ids[model.id], model)

        if self.kind in ("gemini", "codex"):
            raw = page.get("nextPageToken" if self.kind == "gemini" else "nextCursor")
            more = raw not in (None, "")
        else:
            raw = page.get("last_id")
            more = page.get("has_more") is True

        self.catalog.next_cursor = _text(raw) if more else None
        cursor = self.catalog.next_cursor
        if not more:
            return False

        if not cursor:
            self.warn("missing_cursor")
        elif cursor in self.seen:
            self.warn("repeated_cursor")
        elif self.page_count >= self.options.max_pages:
            self.warn("page_limit")
            return False
        else:
            self.seen.add(cursor)
            return True

        self.catalog.next_cursor = None
        return False


async def list_codex_models(config: AgentConfig, scope: str, options: CatalogOptions = DEFAULT_CATALOG_OPTIONS) -> ModelCatalog:
    pages = CatalogPages("codex", "codex", scope, options=options)
    try:
        async with asyncio.timeout(min(config.timeout_seconds, 15)), CodexProbe(config, scope) as probe:
            while True:
                params: dict[str, Any] = {"includeHidden": options.include_hidden}
                if options.limit:
                    params["limit"] = options.limit

                if pages.catalog.next_cursor:
                    params["cursor"] = pages.catalog.next_cursor

                if not pages.append(await probe.call("model/list", params)):
                    break
    except (ValueError, OSError, CommonLlmError) as error:
        if not pages.page_count:
            if isinstance(error, CommonLlmError):
                raise
            if isinstance(error, TimeoutError):
                raise build_error(ErrorCategory.TIMEOUT, "Codex 目录查询超时", provider="codex") from None

            raise _protocol_error() from None

        pages.warn("page_failed")

    return pages.catalog


async def list_api_models(settings: ProviderSettings, scope: str, options: CatalogOptions = DEFAULT_CATALOG_OPTIONS) -> ModelCatalog:
    kind = settings.provider_type
    pages = CatalogPages(settings.name, kind, scope, settings.default_model, options)
    timeout = options.timeout_seconds or settings.timeout_seconds
    base = (settings.base_url or _ENDPOINTS[kind]).rstrip("/")
    if kind != "openai" and not base.endswith(("/v1", "/v1beta")):
        base += "/v1" if kind == "anthropic" else "/v1beta"

    key = settings.api_key or ""
    headers = {"Authorization": "Bearer " + key}
    if kind == "anthropic":
        headers = {"x-api-key": key, "anthropic-version": "2023-06-01"}
    elif kind == "gemini":
        headers = {"x-goog-api-key": key}

    param = {"openai": "after", "anthropic": "after_id", "gemini": "pageToken"}[kind]
    try:
        async with asyncio.timeout(timeout), httpx2.AsyncClient(follow_redirects=False, timeout=timeout) as client:
            while True:
                cursor = pages.catalog.next_cursor
                query = {param: cursor} if cursor else {}
                if options.limit:
                    query["pageSize" if kind == "gemini" else "limit"] = str(options.limit)

                async with client.stream("GET", base + "/models", headers=headers, params=query) as response:
                    body = bytearray()
                    async for chunk in response.aiter_bytes():
                        if len(body) + len(chunk) > (options.max_response_bytes or _MAX_BYTES):
                            if response.status_code != 200:
                                body.clear()
                                break

                            raise ValueError("模型列表超出上限")

                        body.extend(chunk)

                    if response.status_code != 200:
                        try:
                            payload = json.loads(body)
                        except ValueError:
                            payload = {}

                        error_body = payload.get("error", payload) if isinstance(payload, dict) else {}
                        if not isinstance(error_body, dict):
                            error_body = {}

                        code = error_body.get("code") or error_body.get("type") or error_body.get("status")
                        status = response.status_code
                        category, retry = classify_http_status(status, is_quota_error(status, error_body) or (status == 402 and code == "billing_error"), False)
                        raise build_error(
                            category, "模型目录请求失败", provider=settings.name, status_code=status, retriable=retry,
                            vendor_code=_read_identifier(code, key), retry_header=response.headers.get("retry-after"),
                            request_id=_read_identifier(response.headers.get("x-request-id") or response.headers.get("request-id"), key),
                        )

                    page = json.loads(body)
                    if not isinstance(page, dict):
                        raise ValueError("无效的目录响应")

                    if not pages.append(page):
                        break
    except (ValueError, TimeoutError, httpx2.HTTPError, CommonLlmError) as error:
        if not pages.page_count:
            if isinstance(error, CommonLlmError):
                raise

            category = ErrorCategory.PROVIDER_ERROR
            if isinstance(error, (httpx2.TimeoutException, TimeoutError)):
                category = ErrorCategory.TIMEOUT

            raise build_error(category, "模型目录查询失败", provider=settings.name) from None

        pages.warn("page_failed")

    return pages.catalog


def help_catalog(output: str, scope: str) -> ModelCatalog:
    models: list[ModelInfo] = []
    seen: set[str] = set()
    for line in output.splitlines():
        if not re.match(r"^\s*--model\s", line):
            continue

        for name in re.findall(r"""['"]([a-zA-Z0-9_.:-]+)['"]""", line):
            if name not in seen:
                models.append(ModelInfo(id=name, display_name=name))
                seen.add(name)

    if not models:
        raise build_error(ErrorCategory.CLI_PROTOCOL_ERROR, "Claude Code 未提供模型示例", provider="claude_code")

    return ModelCatalog(provider="claude_code", source_type="cli", source="help", scope=scope, status="partial", warnings=["examples_only"], models=models)


def _read_identifier(value: object, key: str) -> str | None:
    if value is None or not re.fullmatch(r"[A-Za-z0-9._:-]{1,128}", str(value)) or (key and key in str(value)):
        return None

    return str(value)
