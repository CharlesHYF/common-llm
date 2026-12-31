# -*- coding: utf-8 -*-
"""
只读查找本机 Claude Code 和 Codex 的启动程序与安装版本
创建日期：2026-12-31
修改日期：2026-12-31
"""
import json
import os
import platform
import re
import sys
from collections.abc import Iterator
from dataclasses import dataclass
from pathlib import Path


@dataclass(frozen=True)
class CliInstallation:
    agent: str
    executable: Path
    source: str
    version: str | None = None


_VERSION = re.compile(r"v?(\d{1,9})\.(\d{1,9})\.(\d{1,9})(?:[-+][\w.-]+)?")


def _read_metadata(path: Path) -> str | None:
    try:
        if path.is_file() and path.stat().st_size <= 65536:
            with path.open("rb") as stream:
                content = stream.read(65537)
                if len(content) <= 65536:
                    return content.decode().strip()
    except (OSError, UnicodeError):
        pass

    return None


def _versions(root: Path, default: str | None) -> Iterator[Path]:
    versions: list[tuple[bool, int, int, int, Path]] = []
    try:
        for index, entry in enumerate(root.iterdir()):
            if index >= 1024:
                break

            match = _VERSION.fullmatch(entry.name)
            if match:
                name = entry.name.removeprefix("v")
                preferred = bool(default and (name + ".").startswith(default.removeprefix("v") + "."))
                versions.append((preferred, int(match[1]), int(match[2]), int(match[3]), entry))
    except OSError:
        return

    for version in sorted(versions, reverse=True):
        yield version[-1]


def _directories(agent: str) -> Iterator[tuple[Path, str]]:
    for directory in os.environ.get("PATH", "").split(os.pathsep):
        if Path(directory).is_absolute():
            yield Path(directory), "path"

    home = Path.home()
    nvm = Path(os.environ.get("NVM_DIR") or home / ".nvm")
    for version in _versions(nvm / "versions/node", _read_metadata(nvm / "alias/default")):
        yield version / "bin", "version_manager"

    for location in (".local/share/fnm", "Library/Application Support/fnm", ".fnm"):
        for version in _versions(home / location / "node-versions", None):
            yield version / "installation/bin", "version_manager"

    for location in (".volta/bin", ".asdf/shims", ".local/share/mise/shims"):
        yield home / location, "version_manager"

    for location in (".local/bin", "bin", ".npm-global/bin", ".npm/bin", "Library/pnpm", ".local/share/pnpm", ".yarn/bin", ".bun/bin"):
        yield home / location, "user"

    if sys.platform == "win32":
        for location in ("AppData/Local/Programs/OpenAI/Codex/bin", "AppData/Local/Microsoft/WindowsApps", "AppData/Roaming/npm", "scoop/shims", "AppData/Local/pnpm"):
            yield home / location, "user"

        for app in ("Codex", "ChatGPT"):
            yield home / "AppData/Local/Programs" / app / "resources/codex-cli/bin", "desktop"

        return

    if sys.platform == "darwin":
        yield Path("/opt/homebrew/bin"), "system"

    for location in ("/usr/local/bin", "/usr/bin", "/bin"):
        yield Path(location), "system"

    if sys.platform == "linux":
        for location in ("/home/linuxbrew/.linuxbrew/bin", "/snap/bin"):
            yield Path(location), "system"

    if sys.platform == "darwin" and agent == "codex":
        for suffix in ("codex-cli/bin", ""):
            for root in (home / "Applications", Path("/Applications")):
                for app in ("ChatGPT.app", "Codex.app"):
                    yield root / app / "Contents/Resources" / suffix, "desktop"


def _resolve_codex(entry: Path) -> tuple[Path, str] | None:
    package = entry.parent.parent
    manifest = json.loads(_read_metadata(package / "package.json") or "null")
    if not isinstance(manifest, dict) or manifest.get("name") != "@openai/codex":
        return None

    version = manifest.get("version")
    if not isinstance(version, str) or not _VERSION.fullmatch(version):
        return None

    machine = platform.machine().lower()
    arch = {"aarch64": "arm64", "arm64": "arm64", "amd64": "x64", "x86_64": "x64"}.get(machine)
    target = {"darwin": "apple-darwin", "linux": "unknown-linux-musl", "win32": "pc-windows-msvc"}.get(sys.platform)
    if not arch or not target:
        return None

    triple = ("aarch64" if arch == "arm64" else "x86_64") + "-" + target
    name = "codex.exe" if sys.platform == "win32" else "codex"
    module = f"codex-{sys.platform}-{arch}"
    for root in (package / "node_modules/@openai" / module, package.parent / module, package):
        for subdir in ("bin", "codex"):
            binary = root / "vendor" / triple / subdir / name
            if binary.is_file() and os.access(binary, os.X_OK):
                return binary.resolve(strict=True), version

    return None


def _inspect_installation(agent: str, path: Path, source: str) -> CliInstallation | None:
    try:
        if not path.is_absolute() or not path.is_file() or not os.access(path, os.X_OK):
            return None

        target = path.resolve(strict=True)
        if sys.platform == "win32" and target.suffix.lower() != ".exe":
            return None

        version = None
        if agent == "codex" and target.name == "codex.js":
            resolved = _resolve_codex(target)
            if not resolved:
                return None

            target, version = resolved
        elif agent == "claude_code" and target.parent.parts[-2:] == ("claude", "versions") and _VERSION.fullmatch(target.name):
            version = target.name

        return CliInstallation(agent, target, source, version)
    except (ValueError, OSError, RuntimeError):
        return None


def discover_cli(agent: str, *, executable_path: str | Path | None = None) -> CliInstallation | None:
    """
    查找第一个有效安装，指定路径失效时不改选程序
    """
    if agent not in ("claude_code", "codex"):
        return None

    if executable_path is not None:
        return _inspect_installation(agent, Path(executable_path), "explicit")

    name = "codex" if agent == "codex" else "claude"
    if sys.platform == "win32":
        name += ".exe"

    for directory, source in _directories(agent):
        result = _inspect_installation(agent, directory / name, source)
        if result:
            return result

    return None
