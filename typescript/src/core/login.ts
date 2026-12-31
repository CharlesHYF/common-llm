/**
 * 在独立目录核验指定 CLI 的本机登录状态及凭据有效期
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */

import { execFile } from "node:child_process";
import { constants } from "node:fs";
import { lstat, mkdtemp, open, realpath, rm, writeFile } from "node:fs/promises";
import { homedir, tmpdir } from "node:os";
import { basename, isAbsolute, join } from "node:path";

import { createError, isCommonLlmError } from "./errors.js";
import { readRecord, readString } from "./json.js";

import type { AgentConfig } from "../config/types.js";
import type { LoginStatus } from "./clients.js";

export function buildIsolatedEnvironment(home: string): NodeJS.ProcessEnv {
	return {
		HOME: home,
		CODEX_HOME: home,
		TMPDIR: home,
		PATH: "/usr/bin:/bin:/usr/local/bin:/opt/homebrew/bin",
		CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC: "1",
		CLAUDE_CODE_DISABLE_AUTO_MEMORY: "1",
	};
}

export function readProbe(program: string, args: string[], env: NodeJS.ProcessEnv, signal: AbortSignal): Promise<string> {
	return new Promise((resolve, reject) => {
		execFile(program, args, {
			env,
			signal,
			cwd: env.HOME,
			maxBuffer: 65536,
			killSignal: "SIGKILL",
		}, (error, stdout, stderr) => {
			const result = (args[0] === "--version" ? stdout : stdout || stderr).trim();
			if (error && !/^not logged in/i.test(result)) {
				reject(createError(signal.aborted ? "TIMEOUT" : "CLI_PROTOCOL_ERROR", "CLI 未能完成检查"));
				return;
			}

			resolve(result);
		}).stdin?.end();
	});
}

export async function verifyProgram(agent: string, config: AgentConfig, env: NodeJS.ProcessEnv, signal: AbortSignal): Promise<string> {
	const path = config.executable_path;
	const isCodex = agent === "codex";
	if (!path || !isAbsolute(path) || basename(path) === (isCodex ? "claude" : "codex")) {
		throw createError("CONFIG_INVALID", "请限定对应 CLI 的绝对路径", { provider: agent });
	}

	const program = await realpath(path);
	const version = await readProbe(program, ["--version"], env, signal);
	const match = isCodex ? /^(?:codex-cli )?(\d+)\.(\d+)\.(\d+)$/.exec(version) : /^(\d+)\.(\d+)\.(\d+)(?: \(Claude Code\))?$/.exec(version);
	const minimum = isCodex ? [0, 169, 0] : [2, 1, 325];
	if (match) {
		for (const [index, number] of minimum.entries()) {
			const value = Number(match[index + 1]);
			if (value > number) {
				return program;
			}

			if (value < number) {
				throw createError("CLI_VERSION_UNSUPPORTED", "指定 CLI 版本过低");
			}
		}

		return program;
	}

	throw createError("CLI_VERSION_UNSUPPORTED", "无法核验指定 CLI 的版本");
}

async function stageIdentity(agent: string, config: AgentConfig, env: NodeJS.ProcessEnv, source: NodeJS.ProcessEnv): Promise<LoginStatus> {
	const isCodex = agent === "codex";
	const configured = config.home_directory || source[isCodex ? "CODEX_HOME" : "CLAUDE_CONFIG_DIR"];
	const root = configured || join(source.HOME || homedir(), isCodex ? ".codex" : ".claude");
	const path = join(root, isCodex ? "auth.json" : ".credentials.json");
	const denied = createError("SANDBOX_DENIED", "本机登录文件权限或来源不符合要求");
	let identity: unknown;
	try {
		if (!isAbsolute(root) || (await lstat(root)).isSymbolicLink()) {
			throw denied;
		}

		const info = await lstat(path);
		if (!info.isFile() || info.uid !== process.getuid?.() || (info.mode & 0o077) !== 0 || info.nlink !== 1 || info.size > 1048576) {
			throw denied;
		}

		const file = await open(path, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
		try {
			const current = await file.stat();
			if (current.ino !== info.ino || current.dev !== info.dev) {
				throw denied;
			}

			const buffer = Buffer.alloc(info.size);
			await file.read(buffer);
			identity = JSON.parse(buffer.toString());
		} finally {
			await file.close();
		}
	} catch (error) {
		if (isCommonLlmError(error)) {
			throw error;
		}

		if ((error as NodeJS.ErrnoException).code === "ENOENT" && !isCodex && process.platform === "darwin" && !configured) {
			return { status: "unknown" };
		}

		return { status: "unauthenticated" };
	}

	const tokens = readRecord(identity, isCodex ? "tokens" : "claudeAiOauth");
	const expires = tokens.expiresAt ?? tokens.expires_at ?? (identity as Record<string, unknown>)?.expires_at;
	if (expires != null && !Number.isSafeInteger(expires)) {
		return { status: "unauthenticated" };
	}

	const expiresAt = typeof expires === "number" ? Math.floor(expires / (expires >= 1e11 ? 1000 : 1)) : null;
	if (expiresAt !== null && expiresAt <= Date.now() / 1000) {
		return { status: "expired", expiresAt };
	}

	const access = readString(tokens, isCodex ? "access_token" : "accessToken");
	const key = readString(identity, "OPENAI_API_KEY");
	if (isCodex && (key?.trim() || access?.trim())) {
		const selected = access?.trim() ? {
			auth_mode: "chatgpt",
			tokens: {
				access_token: access,
				id_token: readString(tokens, "id_token") ?? undefined,
				account_id: readString(tokens, "account_id") ?? undefined,
			},
		} : { OPENAI_API_KEY: key };
		await writeFile(join(env.HOME!, "auth.json"), JSON.stringify(selected), {
			flag: "wx",
			mode: 0o600,
		});
	} else if (!isCodex && access?.trim()) {
		env.CLAUDE_CODE_OAUTH_TOKEN = access;
	} else {
		return { status: "unauthenticated" };
	}

	return { status: "unknown", expiresAt };
}

export async function checkIdentity(agent: string, config: AgentConfig, program: string, env: NodeJS.ProcessEnv, source: NodeJS.ProcessEnv, signal: AbortSignal): Promise<LoginStatus> {
	if (config.auth_mode !== "cli_existing_session" || config.api_key) {
		throw createError("CONFIG_INVALID", "本机身份与其他认证方式互斥");
	}

	if (process.platform === "win32") {
		return { status: "unsupported" };
	}

	const result = await stageIdentity(agent, config, env, source);
	if (result.status !== "unknown") {
		return result;
	}

	if (agent === "codex") {
		const output = await readProbe(program, ["login", "status"], env, signal);
		if (/^logged in/i.test(output)) {
			result.status = "authenticated";
		} else if (/^not logged in/i.test(output)) {
			result.status = "unauthenticated";
		}
	} else {
		const output = await readProbe(program, ["--setting-sources", "", "auth", "status", "--json"], env, signal);
		const payload = JSON.parse(output);
		if (typeof payload?.loggedIn === "boolean") {
			result.status = payload.loggedIn ? "authenticated" : "unauthenticated";
		}
	}

	return result;
}

export async function getLoginStatus(agent: string, config: AgentConfig, scope: string, source: NodeJS.ProcessEnv): Promise<LoginStatus> {
	if (scope === "isolated") {
		return { status: "unknown" };
	}

	if (scope !== "current_account") {
		throw createError("CONFIG_INVALID", "请指定登录检查作用域");
	}

	const signal = AbortSignal.timeout(Math.ceil(Math.min(config.timeout_seconds, 15) * 1000));
	const home = await mkdtemp(join(tmpdir(), "common-llm-"));
	try {
		const environment = buildIsolatedEnvironment(home);
		const program = await verifyProgram(agent, config, environment, signal);
		return await checkIdentity(agent, config, program, environment, source, signal);
	} catch (error) {
		if (isCommonLlmError(error) && error.category !== "CLI_PROTOCOL_ERROR") {
			throw error;
		}

		return { status: "unknown" };
	} finally {
		await rm(home, { recursive: true, force: true });
	}
}
