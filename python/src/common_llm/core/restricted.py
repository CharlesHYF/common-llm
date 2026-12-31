# -*- coding: utf-8 -*-
"""
在独立进程运行受限单轮 CLI 请求并校验线程、用量与图片来源
创建日期：2026-12-31
修改日期：2026-12-31
"""
import asyncio
import base64
import json
import os
import re
import stat
import tempfile
from pathlib import Path
from typing import TYPE_CHECKING, Any

from common_llm.core.errors import CommonLlmError, ErrorCategory, ErrorInfo, build_error, build_error_info
from common_llm.core.login import build_environment, check_identity, read_probe, verify_program
from common_llm.core.model_support import parse_tool_arguments
from common_llm.core.quota import QuotaWatch
from common_llm.core.recovery import is_login_error
from common_llm.core.settings import (
    DEFAULT_CLAUDE_MAX_INPUT_IMAGE_BYTES,
    DEFAULT_CLAUDE_MAX_INPUT_IMAGES,
    DEFAULT_CODEX_MAX_INPUT_IMAGE_BYTES,
    AgentSettings,
)
from common_llm.core.types import AgentArtifact, AgentRequest, AgentUsage, ToolCall
from common_llm.version import __version__

if TYPE_CHECKING:
    from common_llm.core.agent_client import AgentRunState

_DISABLED = (
    "shell_tool", "unified_exec", "goals", "multi_agent", "multi_agent_v2", "view_image", "apps", "plugins",
    "tool_suggest", "apply_patch_freeform", "js_repl", "web_search_request", "request_rule", "memories",
)
_MAX_IMAGE = 10 * 1024 * 1024
_AUTH_CODES = ("invalid_api_key", "authentication_error", "authentication_failed", "cloud_credential_error", "unauthorized", "authenticationFailed")
_BILLING_CODES = ("insufficient_balance", "credit_balance_exhausted", "billing_error")
_QUOTA_CODES = (
    "insufficient_quota", "organization_spend_limit_exceeded", "organization_usage_limit_exceeded",
    "project_spend_limit_exceeded", "api_key_spend_limit_exceeded",
)
_USAGE_CODES = ("usageLimitExceeded", "usage_limit_reached")
_RATE_CODES = ("rate_limit_exceeded", "rate_limit_error", "rateLimitExceeded", "rate_limit")
_PERMISSION_CODES = ("oauth_org_not_allowed", "account_on_hold", "verification_required")
_OTHER_CODES = ("overloaded", "invalid_request", "server_error", "max_output_tokens")
_SPECIFIC_CODES = _AUTH_CODES + _BILLING_CODES + _QUOTA_CODES + _USAGE_CODES + _PERMISSION_CODES + ("model_not_found",)
_KNOWN_CODES = _SPECIFIC_CODES + _RATE_CODES + _OTHER_CODES


def _build_turn(request: AgentRequest, settings: AgentSettings) -> dict[str, Any]:
    invalid = build_error(ErrorCategory.CONFIG_INVALID, "工具定义或图片输入不符合受限模式要求", provider=request.agent)
    is_claude = request.agent == "claude_code"
    flags = request.model_info.capabilities if request.model_info else {}
    vision = flags.get("vision")
    # Claude Code 的目录可能省略视觉能力，Codex 仍要求明确支持。
    can_read_images = vision is not False if is_claude else vision is True
    if (request.tools and flags.get("tools") is False) or (request.images and not can_read_images):
        raise build_error(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "当前模型未开放所选能力", provider=request.agent)

    max_images = settings.max_input_images
    if max_images is None and is_claude:
        max_images = DEFAULT_CLAUDE_MAX_INPUT_IMAGES

    if max_images is not None and len(request.images) > max_images:
        raise build_error(ErrorCategory.CONFIG_INVALID, f"输入图片最多 {max_images} 张", provider=request.agent)

    remaining = settings.max_input_image_bytes
    if remaining is None:
        remaining = DEFAULT_CLAUDE_MAX_INPUT_IMAGE_BYTES if is_claude else DEFAULT_CODEX_MAX_INPUT_IMAGE_BYTES

    text: dict[str, Any] = {
        "type": "text",
        "text": request.prompt,
    }
    if not is_claude:
        text["text_elements"] = []

    inputs = [text]
    for image in request.images:
        encoded = image.base64
        if image.url is not None or not encoded or len(encoded) > 4 * ((remaining + 2) // 3):
            raise invalid

        if image.mime_type not in ("image/png", "image/jpeg") and not (is_claude and image.mime_type == "image/webp"):
            raise invalid

        try:
            decoded = base64.b64decode(encoded, validate=True)
        except ValueError:
            raise invalid from None

        remaining -= len(decoded)
        if remaining < 0 or base64.b64encode(decoded).decode() != encoded:
            raise invalid

        if is_claude:
            inputs.append({
                "type": "image",
                "source": {
                    "type": "base64",
                    "media_type": image.mime_type,
                    "data": encoded,
                },
            })
        else:
            inputs.append({
                "type": "image",
                "url": f"data:{image.mime_type};base64,{encoded}",
            })

    params: dict[str, Any] = {"input": inputs}
    if not request.tools:
        return params

    names: list[str] = []
    definitions: list[dict[str, Any]] = []
    for tool in request.tools:
        if not tool.name.strip() or tool.name in names or tool.parameters.get("type") != "object" or tool.cache_control:
            raise invalid

        names.append(tool.name)
        definitions.append(tool.to_contract_dict())

    proposal = {
        "type": "object",
        "additionalProperties": False,
        "required": ["name", "arguments"],
        "properties": {
            "name": {"type": "string", "enum": names},
            "arguments": {"type": "string", "description": "符合工具参数定义的 JSON 对象字符串"},
        },
    }
    params["outputSchema"] = {
        "type": "object",
        "additionalProperties": False,
        "required": ["text", "proposals"],
        "properties": {
            "text": {"type": "string"},
            "proposals": {
                "type": "array",
                "description": "仅提议调用，直接回答时返回空数组。可选工具 " + json.dumps(definitions, ensure_ascii=False, allow_nan=False),
                "items": proposal,
            },
        },
    }
    return params


def _parse_proposals(text: str, params: dict[str, Any], turn_id: str) -> tuple[str, list[ToolCall]]:
    names = params["outputSchema"]["properties"]["proposals"]["items"]["properties"]["name"]["enum"]
    result = parse_tool_arguments(text)
    proposals = result.get("proposals")
    if set(result) != {"text", "proposals"} or not isinstance(result["text"], str) or not isinstance(proposals, list) or len(proposals) > 1024:
        raise ValueError("工具提案响应无效")

    calls: list[ToolCall] = []
    for proposal in proposals:
        if not isinstance(proposal, dict) or set(proposal) != {"name", "arguments"} or proposal["name"] not in names:
            raise ValueError("工具提案不在请求范围内")

        arguments = proposal["arguments"]
        if not isinstance(arguments, str):
            raise ValueError("工具参数格式无效")

        parse_tool_arguments(arguments)
        calls.append(ToolCall(id=f"{turn_id}-{len(calls)}", name=proposal["name"], arguments=arguments, id_source="local"))

    return result["text"], calls


def validate_limits(request: AgentRequest, settings: AgentSettings) -> Path | None:
    invalid = build_error(ErrorCategory.CONFIG_INVALID, "受限模式与请求或配置冲突", provider=settings.name)
    if request.execution_mode not in ("ephemeral", "ephemeral_image") or request.scope not in ("isolated", "current_account"):
        raise invalid

    if (request.session_id is not None or request.permission_mode is not None or request.sandbox_mode not in (None, "read-only")
            or request.working_directory or request.allowed_tools or request.env_allowlist or request.native_options
            or settings.native_options or settings.allowed_tools or settings.env_allowlist or not request.prompt.strip()):
        raise invalid

    if request.reasoning and (request.reasoning.ultracode or request.reasoning.budget_tokens or request.reasoning.summary_mode or request.reasoning.include_content):
        raise build_error(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "受限模式仅支持速度和思考档位", provider=settings.name)

    if request.execution_mode == "ephemeral_image":
        folder = Path(request.output_directory or "")
        if request.agent != "codex" or not folder.is_absolute() or folder.is_symlink() or not folder.is_dir():
            raise invalid

        return folder.resolve(strict=True)

    if request.output_directory is not None:
        raise invalid

    return None


def _save_image(home: Path, output: Path, thread: str, turn: str, block: dict[str, Any]) -> AgentArtifact:
    denied = build_error(ErrorCategory.SANDBOX_DENIED, "图片不属于当前任务或文件不符合限制", provider="codex")
    path = Path(str(block.get("savedPath", "")))
    folder = home / "generated_images" / thread
    if not re.fullmatch(r"[\w-]+", thread) or path.parent != folder or path.suffix != ".png" or folder.resolve() != folder:
        raise denied

    info = path.lstat()
    if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or not 8 < info.st_size <= _MAX_IMAGE:
        raise denied

    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as source:
        if not os.path.samestat(info, os.fstat(source.fileno())):
            raise denied

        content = source.read(_MAX_IMAGE + 1)

    if len(content) != info.st_size or not content.startswith(b"\x89PNG\r\n\x1a\n") or output.resolve() != output:
        raise denied

    descriptor, filename = tempfile.mkstemp(dir=output, suffix=".png")
    try:
        with os.fdopen(descriptor, "wb") as target:
            target.write(content)
    except OSError:
        Path(filename).unlink(missing_ok=True)
        raise

    return AgentArtifact(thread_id=thread, turn_id=turn, item_id=block["id"], path=filename, media_type="image/png")


def _count(row: dict[str, Any], key: str) -> int | None:
    value = row.get(key)
    return value if type(value) is int and value >= 0 else None


def _claude_error_code(code: object, message: str, previous: str | None) -> str | None:
    text = message.lower()
    if code in _SPECIFIC_CODES:
        return str(code)

    if is_login_error(text) or "invalid api key" in text or "invalid x-api-key" in text:
        return "authentication_failed"

    if "credit balance is too low" in text or "insufficient balance" in text:
        return "insufficient_balance"

    if previous in _SPECIFIC_CODES:
        return previous

    for phrase in ("hit your limit", "hit your usage limit", "hit your session limit", "hit your weekly limit", "usage limit reached"):
        if phrase in text:
            return "usage_limit_reached"

    if code in _RATE_CODES or code in _OTHER_CODES:
        return str(code)

    return previous


def _claude_status(packet: dict[str, Any], previous: int | None) -> int | None:
    value = _count(packet, "api_error_status")
    return value if value is not None and 400 <= value <= 599 else previous


class _Conversation:
    """
    每个任务只处理本轮协议信息，拒绝交互式授权和跨线程事件
    """

    def __init__(self, run: "AgentRunState", settings: AgentSettings, process: asyncio.subprocess.Process) -> None:
        self.run = run
        self.settings = settings
        self.process = process
        self.factory = run.factory
        self.execution = run.factory.execution
        self.quota = QuotaWatch(settings.name, lambda: True)
        self.is_key_login = False
        self.claude_error: str | None = None
        self.claude_status: int | None = None
        self.remaining = settings.max_output_bytes
        self.invalid = build_error(ErrorCategory.CLI_PROTOCOL_ERROR, "受限 CLI 响应不完整", provider=settings.name)
        self.denied = build_error(ErrorCategory.SANDBOX_DENIED, "CLI 未满足受限执行要求", provider=settings.name)

    async def send(self, packet: dict[str, Any], *, is_task: bool = False) -> None:
        if self.run.is_interrupt_requested:
            raise self.invalid

        assert self.process.stdin is not None
        if is_task:
            self.execution.dispatch = "unknown"

        self.process.stdin.write(json.dumps(packet, ensure_ascii=False).encode() + b"\n")
        await self.process.stdin.drain()
        if is_task:
            self.execution.dispatch = "sent"

    async def read(self) -> dict[str, Any]:
        assert self.process.stdout is not None
        raw = await self.process.stdout.readline()
        self.remaining -= len(raw)
        if not raw or self.remaining < 0 or len(raw) > self.settings.max_line_bytes:
            raise self.invalid

        packet = json.loads(raw)
        if not isinstance(packet, dict):
            raise self.invalid

        if packet.get("method") == "remoteControl/status/changed" and (packet.get("params") or {}).get("status") != "disabled":
            raise self.denied

        if self.is_key_login:
            params = packet.get("params") or {}
            if packet.get("method") == "account/login/completed" and (params.get("success") is not True or params.get("error") is not None):
                raise build_error(ErrorCategory.AUTH_FAILED, "Codex API 密钥登录失败", provider="codex")

            if packet.get("method") == "account/updated" and "authMode" in params and params["authMode"] not in ("apikey", "apiKey"):
                raise build_error(ErrorCategory.AUTH_FAILED, "Codex 登录方式与指定密钥不一致", provider="codex")

        if packet.get("type") == "rate_limit_event" or packet.get("method") == "account/rateLimits/updated":
            self.quota.observe(packet, self.run.request.model or "")

        return packet

    def _failure(self, packet: dict[str, Any]) -> ErrorInfo:
        detail = packet.get("error")
        if not isinstance(detail, dict):
            detail = packet

        code = detail.get("codexErrorInfo") or detail.get("code") or detail.get("error")
        if isinstance(code, dict):
            code = next(iter(code), None)

        model = self.run.request.model or ""
        snapshot = self.quota.snapshot
        availability = snapshot.get_availability(model)
        message = str(detail.get("message") or packet.get("errors") or packet.get("result") or "")
        status = None
        if self.settings.name == "claude_code":
            status = _claude_status(packet, self.claude_status)

            if detail is not packet and code is None:
                code = detail.get("type")

            code = _claude_error_code(code, message, self.claude_error)

        category = ErrorCategory.PROVIDER_ERROR
        description = "CLI 明确返回任务失败"
        has_window = False
        if code in _AUTH_CODES or code == 401 or status == 401 or is_login_error(message):
            category = ErrorCategory.AUTH_FAILED
            description = "CLI 登录失效或 API 密钥无效"
        elif code in _BILLING_CODES or status == 402:
            category = ErrorCategory.QUOTA_EXCEEDED
            description = "CLI 账户余额不足或账单受限"
        elif code in _QUOTA_CODES:
            category = ErrorCategory.QUOTA_EXCEEDED
            description = "CLI 账户额度或预算耗尽"
        elif code in _PERMISSION_CODES or status == 403:
            category = ErrorCategory.PERMISSION_DENIED
            description = "CLI 账户无权执行本次请求"
        elif code == "model_not_found" or status == 404:
            category = ErrorCategory.MODEL_UNAVAILABLE
            description = "CLI 请求的模型不可用"
        elif availability.status == "blocked" or code in _USAGE_CODES:
            category = ErrorCategory.QUOTA_EXCEEDED
            description = "CLI 使用额度已达上限"
            has_window = availability.status == "blocked"
        elif code in _RATE_CODES or code == 429 or status == 429:
            category = ErrorCategory.RATE_LIMITED
            description = "CLI 请求受到限流"

        vendor = code if isinstance(code, str) and code in _KNOWN_CODES else None
        info = build_error_info(category, description, provider=self.settings.name, vendor_code=vendor, status_code=status, retriable=False)
        if has_window:
            info.available_at = availability.available_at
            for window in snapshot.windows:
                matches = window.scope in ("account", "model:" + model) or window.scope in model.lower().replace(".", "-").split("-")
                if matches and window.status == "blocked" and window.reset_at == availability.available_at:
                    info.limit = window.name
                    break

        return info

    def finish(self, reason: str, success: bool, text: str, packet: dict[str, Any], artifacts: list[AgentArtifact] | None = None, calls: list[ToolCall] | None = None) -> None:
        self.execution.vendor_finish_reason = reason
        if not success:
            info = self._failure(packet)
            self.run.emit(self.factory.failed(info, is_terminal=True))
            return

        result = self.factory.build_result("completed", text, self.run.last_usage, None)
        result.artifacts = artifacts
        result.tool_calls = calls
        self.run.emit(self.factory.completed(result))

    def _validate_tools(self, packet: dict[str, Any]) -> None:
        for key in ("tools", "dynamicTools", "mcp_servers"):
            entries = packet.get(key)
            if entries is not None and entries != []:
                raise self.denied

    def _validate_config(self, packet: dict[str, Any], options: dict[str, Any]) -> None:
        self._validate_tools(packet)
        config = packet.get("config")
        if config is None:
            return

        if not isinstance(config, dict):
            raise self.denied

        for key, expected in options.items():
            section = config
            while True:
                if key in section and (type(section[key]) is not type(expected) or section[key] != expected):
                    raise self.denied

                group, separator, key = key.partition(".")
                if not separator or group not in section:
                    break

                section = section[group]
                if not isinstance(section, dict):
                    raise self.denied

    async def claude(self, blocks: list[dict[str, Any]]) -> None:
        await self.send({
            "type": "control_request",
            "request_id": "init",
            "request": {"subtype": "initialize"},
        })
        while True:
            reply = await self.read()
            self._validate_tools(reply)
            if reply.get("type") == "system":
                continue

            response = reply.get("response") or {}
            if reply.get("type") != "control_response" or response.get("request_id") != "init" or response.get("subtype") != "success":
                raise self.denied

            self._validate_tools(response.get("response") or {})
            break

        await self.send({
            "type": "user",
            "message": {
                "role": "user",
                "content": blocks if self.run.request.images else self.run.request.prompt,
            },
            "parent_tool_use_id": None,
            "session_id": "",
        }, is_task=True)
        while True:
            packet = await self.read()
            self._validate_tools(packet)
            if packet.get("type") == "control_request":
                raise self.denied

            if packet.get("type") == "assistant":
                # 同一回复的多个内容块可能只有一块携带失败原因。
                self.claude_error = _claude_error_code(packet.get("error"), "", self.claude_error)
                self.claude_status = _claude_status(packet, self.claude_status)
                continue

            if packet.get("type") != "result":
                continue

            usage = packet.get("usage")
            if isinstance(usage, dict):
                inputs = _count(usage, "input_tokens")
                cached = _count(usage, "cache_read_input_tokens")
                written = _count(usage, "cache_creation_input_tokens")
                outputs = _count(usage, "output_tokens")
                if inputs is not None:
                    inputs += (cached or 0) + (written or 0)

                self.execution.record_tier(usage.get("speed"))
                self.run.emit(self.factory.usage(AgentUsage(
                    input_tokens=inputs,
                    output_tokens=outputs,
                    cached_input_tokens=cached,
                    cache_write_tokens=written,
                    total_tokens=inputs + outputs if inputs is not None and outputs is not None else None,
                )))

            reason = str(packet.get("subtype") or "")
            is_error = packet.get("is_error")
            # Claude Code 完成请求处理时仍可能用 success 报告上游调用失败。
            if not isinstance(is_error, bool) or (reason != "success" and not (is_error and reason.startswith("error_"))):
                raise self.invalid

            self.finish(reason, not is_error, str(packet.get("result") or ""), packet)
            return

    async def call(self, index: int, method: str, params: dict[str, Any]) -> dict[str, Any]:
        await self.send({"id": index, "method": method, "params": params}, is_task=method == "turn/start")
        while True:
            packet = await self.read()
            if packet.get("method") and "id" in packet:
                raise self.denied

            if "id" in packet:
                # 受限调用串行等待单个回复，其他编号可能是重复或错配的回执。
                if type(packet["id"]) is not int or packet["id"] != index:
                    raise self.invalid

                if method == "account/login/start" and isinstance(packet.get("error"), dict):
                    info = self._failure(packet)
                    if info.category == ErrorCategory.PROVIDER_ERROR:
                        raise build_error(ErrorCategory.AUTH_FAILED, "Codex 未接受 API 密钥登录", provider="codex")

                    raise CommonLlmError(info)

                if method == "turn/start" and isinstance(packet.get("error"), dict):
                    self.execution.failure_confirmed = True
                    self.execution.vendor_finish_reason = "error"
                    raise CommonLlmError(self._failure(packet))

                if packet.get("error") is not None or not isinstance(packet.get("result"), dict):
                    raise self.invalid

                return dict(packet["result"])

    async def codex(self, home: Path, output: Path | None, params: dict[str, Any]) -> None:
        request = self.run.request
        await self.call(1, "initialize", {"clientInfo": {"name": "common-llm", "version": __version__}})
        await self.send({"method": "initialized"})
        if request.scope == "current_account":
            account = await self.call(2, "account/read", {"refreshToken": False})
            if account.get("requiresOpenaiAuth") and not account.get("account"):
                raise build_error(ErrorCategory.AUTH_FAILED, "CLI 未登录", provider="codex")
        elif self.settings.auth_mode == "api_key":
            if not self.settings.api_key:
                raise build_error(ErrorCategory.AUTH_MISSING, "未配置 Codex API 密钥", provider="codex")

            self.is_key_login = True
            login = await self.call(2, "account/login/start", {
                "type": "apiKey",
                "apiKey": self.settings.api_key,
            })
            if login.get("type") != "apiKey":
                raise self.invalid

        options: dict[str, Any] = {
            "features.image_generation": output is not None,
            "tools.experimental_request_user_input.enabled": False,
            "tools.update_plan.enabled": False,
            "web_search": "disabled",
            "mcp_servers": {},
        }
        for feature in _DISABLED:
            options["features." + feature] = False

        start = await self.call(3, "thread/start", {
            "model": request.model,
            "ephemeral": True,
            "sandbox": "read-only",
            "approvalPolicy": "never",
            "config": options,
        })
        thread = start.get("thread") or {}
        self._validate_config(start, options)
        self._validate_config(thread, options)
        thread_id = thread.get("id")
        sandbox = start.get("sandbox") or {}
        if (not isinstance(thread_id, str) or not thread_id or thread.get("ephemeral") is not True or sandbox.get("type") != "readOnly"
                or sandbox.get("networkAccess") is not False or start.get("approvalPolicy") not in ("never", "on-request")
                or thread.get("turns") not in (None, [])):
            raise self.denied

        actual = start.get("model")
        if request.model and actual != request.model and (not request.model_info or actual != request.model_info.id):
            raise self.denied

        params["threadId"] = thread_id
        if self.execution.requested_service_tier:
            params["serviceTierForTurn"] = self.execution.requested_service_tier

        if request.reasoning and request.reasoning.effort:
            params["effort"] = request.reasoning.effort

        turn = await self.call(4, "turn/start", params)
        turn_id = (turn.get("turn") or {}).get("id")
        if not isinstance(turn_id, str) or not turn_id:
            raise self.invalid

        text = ""
        image_id = None
        image = None
        while True:
            packet = await self.read()
            method = packet.get("method")
            event = packet.get("params") or {}
            if "id" in packet:
                raise self.denied

            if method not in ("turn/completed", "thread/tokenUsage/updated", "item/started", "item/completed"):
                continue

            if event.get("threadId") != thread_id:
                raise self.denied

            if method == "turn/completed":
                final = event.get("turn") or {}
                if final.get("id") != turn_id or not final.get("status"):
                    raise self.invalid

                if final["status"] == "interrupted":
                    self.execution.vendor_finish_reason = "interrupted"
                    self.run.emit(self.factory.cancelled())
                    return

                if final["status"] not in ("failed", "completed"):
                    raise self.invalid

                self.execution.record_tier(final.get("serviceTier"))
                artifacts = None
                if final["status"] == "completed" and output:
                    if not image:
                        raise self.invalid

                    artifacts = [_save_image(home, output, thread_id, turn_id, image)]

                calls = None
                if final["status"] == "completed" and "outputSchema" in params:
                    text, calls = _parse_proposals(text, params, turn_id)

                self.finish(final["status"], final["status"] == "completed", text, final, artifacts, calls)
                return

            if event.get("turnId") != turn_id:
                raise self.denied

            if method == "thread/tokenUsage/updated":
                totals = (event.get("tokenUsage") or {}).get("total") or {}
                self.run.emit(self.factory.usage(AgentUsage(
                    input_tokens=_count(totals, "inputTokens"),
                    output_tokens=_count(totals, "outputTokens"),
                    cached_input_tokens=_count(totals, "cachedInputTokens"),
                    reasoning_tokens=_count(totals, "reasoningOutputTokens"),
                    total_tokens=_count(totals, "totalTokens"),
                )))
                continue

            block = event.get("item") or {}
            kind = block.get("type")
            if kind == "agentMessage" and method == "item/completed":
                text = str(block.get("text") or "")
            elif kind == "imageGeneration" and output:
                if not isinstance(block.get("id"), str) or not block["id"] or image:
                    raise self.invalid

                if method == "item/started" and not image_id:
                    image_id = block["id"]
                elif method == "item/completed" and block["id"] == image_id and block.get("status") == "completed":
                    image = block
                else:
                    raise self.invalid
            elif kind not in ("agentMessage", "userMessage", "reasoning"):
                raise self.denied


async def execute_restricted(run: "AgentRunState", settings: AgentSettings) -> None:
    request = run.request
    output = await asyncio.to_thread(validate_limits, request, settings)
    params = await asyncio.to_thread(_build_turn, request, settings)
    with tempfile.TemporaryDirectory() as directory:
        home = await asyncio.to_thread(Path(directory).resolve)
        environment = build_environment(home)
        program = await verify_program(settings, environment)
        if request.scope == "current_account":
            status = await check_identity(settings, program, home, environment)
            if status.status != "authenticated":
                raise build_error(ErrorCategory.AUTH_FAILED, "指定 CLI 没有可用的本机登录", provider=settings.name)
        elif request.agent == "claude_code":
            environment["CLAUDE_CONFIG_DIR"] = str(home)
            if settings.auth_mode == "api_key" and settings.api_key:
                environment["ANTHROPIC_API_KEY"] = settings.api_key

        if request.agent == "claude_code":
            code, help_text = await read_probe(program, environment, "--help")
            required = {"--tools", "--no-session-persistence", "--strict-mcp-config", "--permission-mode"}
            if code or not required.issubset(help_text.split()):
                raise build_error(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "CLI 未声明受限执行参数", provider=settings.name)

            args = [
                "--print", "--verbose", "--input-format", "stream-json", "--output-format", "stream-json",
                "--no-session-persistence", "--tools", "", "--strict-mcp-config", "--mcp-config", '{"mcpServers":{}}',
                "--setting-sources", "", "--disable-slash-commands", "--permission-mode", "dontAsk",
            ]
            if request.model:
                args.extend(["--model", request.model])

            if request.reasoning and request.reasoning.fast is not None:
                args.extend(["--settings", json.dumps({"fastMode": request.reasoning.fast})])

            if request.reasoning and request.reasoning.effort:
                args.extend(["--effort", request.reasoning.effort])
        else:
            args = ["app-server"]
            features = "[analytics]\nenabled = false\n[features]\napps = false\nplugins = false\ntool_suggest = false\nimage_generation = "
            # 将 API 密钥登录限定在本次临时目录，避免改写系统钥匙串。
            if settings.auth_mode == "api_key":
                features = 'cli_auth_credentials_store = "file"\n' + features

            await asyncio.to_thread((home / "config.toml").write_text, features + str(output is not None).lower() + "\n")

        if run.is_interrupt_requested:
            run.emit(run.factory.cancelled())
            return

        process = await asyncio.create_subprocess_exec(
            program, *args, env=environment, cwd=home, stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.DEVNULL, limit=settings.max_line_bytes,
        )

        async def interrupt() -> None:
            if process.returncode is None:
                process.kill()

        run.interrupt_callback = interrupt
        try:
            run.emit(run.factory.started(request.model, str(home)))
            conversation = _Conversation(run, settings, process)
            if request.agent == "codex":
                await conversation.codex(home, output, params)
            else:
                await conversation.claude(params["input"])
        except (OSError, ValueError, AttributeError, TypeError, RecursionError, CommonLlmError) as error:
            if run.is_interrupt_requested:
                run.emit(run.factory.cancelled())
            elif isinstance(error, CommonLlmError):
                raise
            else:
                raise build_error(ErrorCategory.CLI_PROTOCOL_ERROR, "无法读取受限任务结果", provider=settings.name) from None
        finally:
            run.interrupt_callback = None
            await interrupt()
            await process.wait()
