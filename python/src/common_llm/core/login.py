# -*- coding: utf-8 -*-
"""
在独立目录检查指定 CLI 的登录状态，限制身份来源及有效时间
创建日期：2026-12-31
修改日期：2026-12-31
"""
import asyncio
import json
import os
import re
import stat
import sys
import time
from pathlib import Path
from tempfile import TemporaryDirectory
from typing import Any

from common_llm.core.contract import ContractModel
from common_llm.core.errors import ErrorCategory, build_error
from common_llm.core.settings import AgentSettings


class LoginStatus(ContractModel):
    """
    只公开登录状态及可核对的失效时间
    """

    status: str
    expires_at: int | None = None


def build_environment(home: Path) -> dict[str, str]:
    return {
        "HOME": str(home),
        "PATH": "/usr/bin:/bin:/usr/local/bin:/opt/homebrew/bin",
        "TMPDIR": str(home),
        "CODEX_HOME": str(home),
        "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC": "1",
        "CLAUDE_CODE_DISABLE_AUTO_MEMORY": "1",
    }


async def read_probe(program: str, environment: dict[str, str], *args: str) -> tuple[int, str]:
    # Codex 在临时目录会向标准错误写入警告，版本号仅取标准输出。
    stderr = asyncio.subprocess.DEVNULL if args == ("--version",) else asyncio.subprocess.STDOUT
    process = await asyncio.create_subprocess_exec(
        program, *args, env=environment, cwd=environment["HOME"], stdin=asyncio.subprocess.DEVNULL,
        stdout=asyncio.subprocess.PIPE, stderr=stderr, limit=65536,
    )
    try:
        assert process.stdout is not None
        output = bytearray()
        while len(output) <= 65536:
            chunk = await process.stdout.read(4096)
            if not chunk:
                return await process.wait(), output.decode(errors="replace").strip()

            output.extend(chunk)

        return 1, ""
    finally:
        if process.returncode is None:
            process.kill()
            await process.wait()


def resolve_program(settings: AgentSettings) -> str:
    candidate = Path(settings.executable_path or "")
    is_codex = settings.name == "codex"
    if not candidate.is_absolute() or candidate.name in (("claude", "claude.exe") if is_codex else ("codex", "codex.exe")):
        raise build_error(ErrorCategory.CONFIG_INVALID, "请限定对应 CLI 的绝对路径", provider=settings.name)

    if not candidate.is_file() or not os.access(candidate, os.X_OK):
        raise build_error(ErrorCategory.CLI_NOT_FOUND, "指定的 CLI 不可执行", provider=settings.name)

    return str(candidate.resolve(strict=True))


async def verify_program(settings: AgentSettings, environment: dict[str, str]) -> str:
    program = await asyncio.to_thread(resolve_program, settings)
    is_codex = settings.name == "codex"
    code, version = await read_probe(program, environment, "--version")
    pattern = r"(?:codex-cli )?(\d+)\.(\d+)\.(\d+)" if is_codex else r"(\d+)\.(\d+)\.(\d+)(?: \(Claude Code\))?"
    match = re.fullmatch(pattern, version)
    minimum = (0, 169, 0) if is_codex else (2, 1, 325)
    if code or not match or (int(match[1]), int(match[2]), int(match[3])) < minimum:
        raise build_error(ErrorCategory.CLI_VERSION_UNSUPPORTED, "无法核验指定 CLI 的版本", provider=settings.name)

    return program


def _read_identity(path: Path) -> dict[str, Any]:
    denied = build_error(ErrorCategory.SANDBOX_DENIED, "本机登录文件权限或来源不符合要求")
    info = path.lstat()
    if not stat.S_ISREG(info.st_mode) or info.st_mode & 0o077 or info.st_uid != os.getuid() or info.st_nlink != 1 or info.st_size > 1048576:
        raise denied

    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as source:
        if not os.path.samestat(info, os.fstat(source.fileno())):
            raise denied

        payload = json.loads(source.read(1048577))

    return payload if isinstance(payload, dict) else {}


def _stage_identity(settings: AgentSettings, home: Path, environment: dict[str, str]) -> LoginStatus:
    is_codex = settings.name == "codex"
    configured = settings.home_directory or os.getenv("CODEX_HOME" if is_codex else "CLAUDE_CONFIG_DIR")
    root = Path(configured) if configured else Path.home() / (".codex" if is_codex else ".claude")
    if not root.is_absolute() or root.is_symlink():
        raise build_error(ErrorCategory.SANDBOX_DENIED, "本机登录目录必须为真实绝对目录", provider=settings.name)

    try:
        identity = _read_identity(root / ("auth.json" if is_codex else ".credentials.json"))
    except FileNotFoundError:
        if not is_codex and sys.platform == "darwin" and not configured:
            return LoginStatus(status="unknown")

        return LoginStatus(status="unauthenticated")
    except (ValueError, OSError):
        return LoginStatus(status="unauthenticated")

    tokens = identity.get("tokens" if is_codex else "claudeAiOauth")
    if not isinstance(tokens, dict):
        tokens = {}

    expires = tokens.get("expiresAt", tokens.get("expires_at", identity.get("expires_at")))
    if expires is not None:
        if type(expires) is not int:
            return LoginStatus(status="unauthenticated")

        if expires >= 100000000000:
            expires //= 1000

        if expires <= time.time():
            return LoginStatus(status="expired", expires_at=expires)

    access = tokens.get("access_token" if is_codex else "accessToken")
    selected: dict[str, Any]
    key = identity.get("OPENAI_API_KEY")
    if is_codex and isinstance(key, str) and key.strip() and not access:
        selected = {"OPENAI_API_KEY": key}
    elif isinstance(access, str) and access.strip():
        if not is_codex:
            environment["CLAUDE_CODE_OAUTH_TOKEN"] = access
            return LoginStatus(status="unknown", expires_at=expires)

        selected = {"auth_mode": "chatgpt", "tokens": {"access_token": access}}
        for name in ("id_token", "account_id"):
            if isinstance(tokens.get(name), str):
                selected["tokens"][name] = tokens[name]
    else:
        return LoginStatus(status="unauthenticated")

    with os.fdopen(os.open(home / "auth.json", os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as target:
        json.dump(selected, target)

    return LoginStatus(status="unknown", expires_at=expires)


async def check_identity(settings: AgentSettings, program: str, home: Path, environment: dict[str, str]) -> LoginStatus:
    if settings.auth_mode != "cli_existing_session" or settings.api_key:
        raise build_error(ErrorCategory.CONFIG_INVALID, "本机身份与其他认证方式互斥", provider=settings.name)

    if os.name != "posix":
        return LoginStatus(status="unsupported")

    login = _stage_identity(settings, home, environment)
    if login.status != "unknown":
        return login

    if settings.name == "codex":
        code, output = await read_probe(program, environment, "login", "status")
        if not code and output.lower().startswith("logged in"):
            login.status = "authenticated"
        elif "not logged in" in output.lower():
            login.status = "unauthenticated"
    else:
        code, output = await read_probe(program, environment, "--setting-sources", "", "auth", "status", "--json")
        try:
            payload = json.loads(output)
        except ValueError:
            return login

        if isinstance(payload, dict) and type(payload.get("loggedIn")) is bool:
            login.status = "authenticated" if not code and payload["loggedIn"] else "unauthenticated"

    return login


async def login_status(settings: AgentSettings, scope: str) -> LoginStatus:
    if scope == "isolated":
        return LoginStatus(status="unknown")

    if scope != "current_account":
        raise build_error(ErrorCategory.CONFIG_INVALID, "请指定登录检查作用域", provider=settings.name)

    try:
        async with asyncio.timeout(min(15, settings.timeout_seconds)):
            with TemporaryDirectory() as directory:
                home = await asyncio.to_thread(Path(directory).resolve)
                environment = build_environment(home)
                program = await verify_program(settings, environment)
                return await check_identity(settings, program, home, environment)
    except TimeoutError:
        raise build_error(ErrorCategory.TIMEOUT, "检查登录状态超时", provider=settings.name) from None
    except (ValueError, OSError):
        return LoginStatus(status="unknown")
