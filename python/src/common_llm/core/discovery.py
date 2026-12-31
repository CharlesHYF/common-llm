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

    if not model_id:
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

    if methods:
        model.capabilities["embeddings"] = "embedContent" in methods or "batchEmbedContents" in methods

    tiers = row.get("serviceTiers")
    if isinstance(tiers, list):
        for tier in tiers:
            tier_id = _text(tier.get("id")) if isinstance(tier, dict) else _text(tier)
            if tier_id and tier_id not in model.service_tiers:
                model.service_tiers.append(tier_id)

        model.supports_fast_mode = "fast" in model.service_tiers or "priority" in model.service_tiers

    return model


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

        self.ids: set[str] = set()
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
                self.warn("invalid_model")
                continue

            if model.methods and "generateContent" not in model.methods and "streamGenerateContent" not in model.methods:
                continue

            if model.id not in self.ids:
                self.catalog.models.append(model)
                self.ids.add(model.id)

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
                        if len(body) + len(chunk) > _MAX_BYTES:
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
                            vendor_code=str(code) if code is not None else None, retry_header=response.headers.get("retry-after"),
                            request_id=response.headers.get("x-request-id") or response.headers.get("request-id"),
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
