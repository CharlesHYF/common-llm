/**
 * 只读查找本机 Claude Code 和 Codex 的启动程序与安装版本
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */

import { accessSync, constants, readFileSync, readdirSync, realpathSync, statSync } from "node:fs";
import { homedir } from "node:os";
import { basename, delimiter, dirname, isAbsolute, join } from "node:path";

export interface CliInstallation {
	agent: string;
	executable: string;
	source: "path" | "version_manager" | "user" | "system" | "desktop" | "explicit";
	version: string | null;
}

const versionPattern = /^v?\d{1,9}\.\d{1,9}\.\d{1,9}(?:[-+][\w.-]+)?$/;

function readMetadata(path: string): string {
	try {
		const stat = statSync(path);
		if (stat.isFile() && stat.size <= 65536) {
			return readFileSync(path, "utf8").trim();
		}
	} catch {
		return "";
	}

	return "";
}

function* versions(root: string, preferred = ""): Generator<string> {
	const names: string[] = [];
	try {
		for (const name of readdirSync(root).slice(0, 1024)) {
			if (versionPattern.test(name)) {
				names.push(name);
			}
		}
	} catch {
		return;
	}

	const matches = (name: string) => Number(!!preferred && (name.replace(/^v/, "") + ".").startsWith(preferred.replace(/^v/, "") + "."));
	names.sort((left, right) => matches(right) - matches(left) || right.localeCompare(left, "en", { numeric: true }));

	for (const name of names) {
		yield join(root, name);
	}
}

function* directories(agent: string): Generator<[string, CliInstallation["source"]]> {
	for (const directory of (process.env.PATH ?? "").split(delimiter)) {
		if (isAbsolute(directory)) {
			yield [directory, "path"];
		}
	}

	const home = homedir();
	const nvm = process.env.NVM_DIR || join(home, ".nvm");
	for (const version of versions(join(nvm, "versions/node"), readMetadata(join(nvm, "alias/default")))) {
		yield [join(version, "bin"), "version_manager"];
	}

	for (const base of [".local/share/fnm", "Library/Application Support/fnm", ".fnm"]) {
		for (const version of versions(join(home, base, "node-versions"))) {
			yield [join(version, "installation/bin"), "version_manager"];
		}
	}

	for (const dir of [".volta/bin", ".asdf/shims", ".local/share/mise/shims"]) {
		yield [join(home, dir), "version_manager"];
	}

	for (const dir of [".local/bin", "bin", ".npm-global/bin", ".npm/bin", "Library/pnpm", ".local/share/pnpm", ".yarn/bin", ".bun/bin"]) {
		yield [join(home, dir), "user"];
	}

	if (process.platform === "win32") {
		for (const dir of ["AppData/Local/Programs/OpenAI/Codex/bin", "AppData/Local/Microsoft/WindowsApps", "AppData/Roaming/npm", "scoop/shims", "AppData/Local/pnpm"]) {
			yield [join(home, dir), "user"];
		}

		for (const app of ["Codex", "ChatGPT"]) {
			yield [join(home, "AppData/Local/Programs", app, "resources/codex-cli/bin"), "desktop"];
		}

		return;
	}

	if (process.platform === "darwin") {
		yield ["/opt/homebrew/bin", "system"];
	}

	for (const dir of ["/usr/local/bin", "/usr/bin", "/bin"]) {
		yield [dir, "system"];
	}

	if (process.platform === "linux") {
		yield ["/home/linuxbrew/.linuxbrew/bin", "system"];
		yield ["/snap/bin", "system"];
	}

	if (process.platform === "darwin" && agent === "codex") {
		for (const suffix of ["codex-cli/bin", ""]) {
			for (const root of [join(home, "Applications"), "/Applications"]) {
				for (const app of ["ChatGPT.app", "Codex.app"]) {
					yield [join(root, app, "Contents/Resources", suffix), "desktop"];
				}
			}
		}
	}
}

function resolveProgram(path: string): string | null {
	try {
		if (isAbsolute(path) && statSync(path).isFile()) {
			const real = realpathSync(path);
			accessSync(real, constants.X_OK);
			if (process.platform !== "win32" || real.toLowerCase().endsWith(".exe")) {
				return real;
			}
		}
	} catch {
		return null;
	}

	return null;
}

function inspectInstallation(agent: string, path: string, source: CliInstallation["source"]): CliInstallation | null {
	const executable = resolveProgram(path);
	if (!executable) {
		return null;
	}

	const directory = dirname(executable);
	const root = dirname(directory);
	if (agent === "codex" && basename(executable) === "codex.js") {
		let manifest;
		try {
			manifest = JSON.parse(readMetadata(join(root, "package.json")));
		} catch {
			return null;
		}

		const target = new Map([["darwin", "apple-darwin"], ["linux", "unknown-linux-musl"], ["win32", "pc-windows-msvc"]]).get(process.platform);
		if (!target || !["arm64", "x64"].includes(process.arch) || manifest?.name !== "@openai/codex" || typeof manifest.version !== "string" || !versionPattern.test(manifest.version)) {
			return null;
		}

		const module = "codex-" + process.platform + "-" + process.arch;
		const triple = (process.arch === "arm64" ? "aarch64-" : "x86_64-") + target;
		for (const base of [join(root, "node_modules/@openai", module), join(dirname(root), module), root]) {
			for (const folder of ["bin", "codex"]) {
				const binary = resolveProgram(join(base, "vendor", triple, folder, process.platform === "win32" ? "codex.exe" : "codex"));
				if (binary) {
					return {
						agent,
						executable: binary,
						source,
						version: manifest.version,
					};
				}
			}
		}

		return null;
	}

	const hasVersion = agent === "claude_code" && basename(root) === "claude" && basename(directory) === "versions" && versionPattern.test(basename(executable));
	return {
		agent,
		executable,
		source,
		version: hasVersion ? basename(executable) : null,
	};
}

export function discoverCli(agent: string, executablePath?: string): CliInstallation | null {
	if (agent !== "claude_code" && agent !== "codex") {
		return null;
	}

	if (executablePath !== undefined) {
		return inspectInstallation(agent, executablePath, "explicit");
	}

	const name = (agent === "codex" ? "codex" : "claude") + (process.platform === "win32" ? ".exe" : "");
	for (const [directory, source] of directories(agent)) {
		const installation = inspectInstallation(agent, join(directory, name), source);
		if (installation) {
			return installation;
		}
	}

	return null;
}
