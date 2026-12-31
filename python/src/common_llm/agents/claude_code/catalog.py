# -*- coding: utf-8 -*-
"""
通过 Claude Code 控制请求读取模型目录与应用中的设置
创建日期：2026-12-31
修改日期：2026-12-31
"""
import asyncio
import json
import os
import re
import signal
from pathlib import Path
from tempfile import TemporaryDirectory
from typing import Any

from common_llm.config.models import AgentConfig
from common_llm.core.agent_support import resolve_executable
from common_llm.core.catalog import ModelCatalog, ModelInfo
from common_llm.core.discovery import help_catalog, merge_claude_limits, read_context_window
from common_llm.core.errors import CommonLlmError, ErrorCategory, build_error

_AGENT = "claude_code"
_REQUESTS = ("list_models", "get_settings", "initialize")
_ARGS = (
    "-p",
    "--verbose",
    "--no-session-persistence",
    "--strict-mcp-config",
    "--input-format",
    "stream-json",
    "--output-format",
    "stream-json",
    "--setting-sources",
    "user",
    "--settings",
    '{"disableAllHooks":true}',
)


def _protocol_error() -> CommonLlmError:
    return build_error(ErrorCategory.CLI_PROTOCOL_ERROR, "Claude Code 未返回有效的模型目录", provider=_AGENT)


def _text(value: object) -> str | None:
    if isinstance(value, str) and value.strip():
        return value.strip()

    return None


def _display_name(model_id: str, label: str | None) -> str:
    """
    只为未带版本的标准系列名补充版本号，保留自定义名称
    """
    match = re.fullmatch(r"claude-([a-z]+)-(\d+)(?:-(\d{1,3}))?(?:-\d{8})?(\[.+\])?", model_id)
    if match is None or (label and label.lower() not in (match[1], model_id)):
        return label or model_id

    version = match[2]
    if match[3]:
        version += "." + match[3]

    return f"{match[1].capitalize()} {version}{match[4] or ''}"


def _flag(value: object) -> bool | None:
    return value if isinstance(value, bool) else None


def _read_efforts(row: dict[str, Any]) -> list[str] | None:
    if row.get("supportsEffort") is False:
        return []

    levels = row.get("supportedEffortLevels")
    if row.get("supportsEffort") is not True or not isinstance(levels, list):
        return None

    efforts: list[str] = []
    for level in levels:
        value = _text(level)
        if value is None:
            return None

        if value not in efforts:
            efforts.append(value)

    return efforts


def _parse_catalog(replies: dict[str, Any], scope: str) -> ModelCatalog:
    rows = replies.get("list_models", {}).get("models")
    if not isinstance(rows, list):
        raise _protocol_error()

    applied = replies.get("get_settings", {}).get("applied")
    is_complete = isinstance(applied, dict) and "initialize" in replies
    if not isinstance(applied, dict):
        applied = {}

    models: dict[str, ModelInfo] = {}
    default_id = None
    for row in rows:
        value = _text(row.get("value")) if isinstance(row, dict) else None
        if value is None:
            is_complete = False
            continue

        if row.get("disabled") is True:
            continue

        resolved = _text(row.get("resolvedModel"))
        if value == "default":
            default_id = resolved
            continue

        model_id = resolved or value
        if "[" in value and value.endswith("]") and "[" not in model_id:
            model_id += value[value.rindex("["):]

        previous = models.get(model_id)
        declaration = ModelInfo(
            id=model_id,
            display_name=_display_name(model_id, _text(row.get("displayName"))),
            description=_text(row.get("description")),
            aliases=previous.aliases if previous else [],
            declared_efforts=_read_efforts(row),
            context_window_tokens=read_context_window(row),
            supports_fast_mode=_flag(row.get("supportsFastMode")),
            supports_auto_mode=_flag(row.get("supportsAutoMode")),
        )
        if previous is None:
            models[model_id] = declaration
        else:
            merge_claude_limits(previous, declaration)
            if value == model_id:
                previous.display_name = declaration.display_name
                previous.description = declaration.description

        aliases = models[model_id].aliases
        if value != model_id and value not in aliases:
            aliases.append(value)

    if not models:
        raise _protocol_error()

    for model in models.values():
        if default_id is not None and (model.id == default_id or default_id in model.aliases):
            model.is_default = True
            break

    return ModelCatalog(
        provider=_AGENT,
        source_type="cli",
        source="list_models",
        scope=scope,
        status="complete" if is_complete else "partial",
        models=list(models.values()),
        current_model=_text(applied.get("model")),
        current_effort=_text(applied.get("effort")),
        ultracode=_flag(applied.get("ultracode")),
    )


async def _read_responses(process: asyncio.subprocess.Process, config: AgentConfig, scope: str) -> ModelCatalog:
    if process.stdin is None or process.stdout is None:
        raise _protocol_error()

    for name in _REQUESTS:
        request = {
            "type": "control_request",
            "request_id": name,
            "request": {"subtype": name},
        }
        process.stdin.write((json.dumps(request) + "\n").encode())

    await process.stdin.drain()
    process.stdin.close()
    replies: dict[str, Any] = {}
    total = 0
    async for line in process.stdout:
        total += len(line)
        if total > config.max_output_bytes or len(line) > config.max_line_bytes:
            raise _protocol_error()

        try:
            event = json.loads(line)
        except ValueError:
            continue

        if not isinstance(event, dict) or event.get("type") != "control_response":
            continue

        reply = event.get("response")
        if isinstance(reply, dict) and reply.get("request_id") == "list_models" and reply.get("subtype") == "error":
            if re.search("unknown|unsupported|not supported", str(reply.get("error")), re.I):
                replies["legacy"] = True

        if not isinstance(reply, dict) or reply.get("subtype") != "success":
            continue

        request_id = reply.get("request_id")
        if isinstance(request_id, str) and request_id in _REQUESTS and isinstance(reply.get("response"), dict):
            replies[request_id] = reply["response"]

    if await process.wait() != 0:
        raise build_error(ErrorCategory.CLI_PROCESS_FAILED, "Claude Code 目录查询失败", provider=_AGENT)

    if replies.get("legacy") and "list_models" not in replies:
        applied = replies.get("get_settings", {}).get("applied")
        configured = _text(applied.get("model")) if isinstance(applied, dict) else None
        if configured and configured != "default":
            return ModelCatalog(
                provider=_AGENT, source_type="cli", source="get_settings", scope=scope, status="partial",
                models=[ModelInfo(id=configured, display_name=configured)], current_model=configured,
                warnings=["configured_only"],
            )

        return ModelCatalog(provider=_AGENT, source_type="cli", source="legacy", scope=scope, status="partial", models=[])

    return _parse_catalog(replies, scope)


async def list_claude_models(config: AgentConfig, scope: str) -> ModelCatalog:
    """
    在临时工作目录内只发送控制请求，默认使用独立 HOME 并禁用钩子
    """
    executable = resolve_executable(config.executable_path, ["claude"], _AGENT)
    with TemporaryDirectory(prefix="common-llm-") as directory:
        env = {"PATH": os.environ.get("PATH", os.defpath)}
        if scope == "isolated":
            env.update(HOME=directory, CLAUDE_CONFIG_DIR=directory)
        else:
            env["HOME"] = str(Path.home())
            if os.environ.get("USER"):
                env["USER"] = os.environ["USER"]

            if os.environ.get("CLAUDE_CONFIG_DIR"):
                env["CLAUDE_CONFIG_DIR"] = os.environ["CLAUDE_CONFIG_DIR"]

        try:
            process = await asyncio.create_subprocess_exec(
                executable,
                *_ARGS,
                cwd=directory,
                env=env,
                stdin=asyncio.subprocess.PIPE,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.DEVNULL,
                limit=min(config.max_line_bytes, config.max_output_bytes),
                start_new_session=os.name == "posix",
            )
        except OSError as error:
            raise build_error(ErrorCategory.CLI_PROCESS_FAILED, "无法启动 Claude Code 目录查询", provider=_AGENT) from error

        try:
            async with asyncio.timeout(min(config.timeout_seconds, 15)):
                result = await _read_responses(process, config, scope)
                if result.source != "legacy":
                    return result

                process = await asyncio.create_subprocess_exec(
                    executable, "-p", "--help", cwd=directory, env=env,
                    stdin=asyncio.subprocess.DEVNULL, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL,
                    start_new_session=os.name == "posix",
                )
                if process.stdout is None:
                    raise _protocol_error()

                output = bytearray()
                async for line in process.stdout:
                    output.extend(line)
                    if len(output) > config.max_output_bytes:
                        raise _protocol_error()

                if await process.wait() != 0:
                    raise _protocol_error()

                return help_catalog(output.decode(), scope)
        except TimeoutError as error:
            raise build_error(ErrorCategory.TIMEOUT, "Claude Code 目录查询超时", provider=_AGENT) from error
        except (ValueError, OSError) as error:
            raise _protocol_error() from error
        finally:
            if process.returncode is None:
                try:
                    if os.name == "posix":
                        os.killpg(process.pid, signal.SIGKILL)
                    else:
                        process.kill()
                except ProcessLookupError:
                    pass

                await process.communicate()
