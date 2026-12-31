/**
 * 通过 Claude Code 控制请求读取模型目录与应用中的设置
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */

import { execFile } from "node:child_process";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";

import { mergeClaudeLimits, readContextWindow, readModel } from "../../core/discovery.js";
import { createError } from "../../core/errors.js";
import { isRecord, readString } from "../../core/json.js";
import { resolveExecutable } from "../../core/process.js";

import type { AgentConfig } from "../../config/types.js";
import type { ModelCatalog, ModelInfo } from "../../core/catalog.js";
import type { JsonRecord } from "../../core/json.js";

const PROVIDER = "claude_code";
const REQUESTS = ["list_models", "get_settings", "initialize"];
const ARGS = [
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
];

function text(row: unknown, key: string): string | null {
	return readString(row, key)?.trim() || null;
}

function flag(value: unknown): boolean | null {
	return typeof value === "boolean" ? value : null;
}

function displayName(id: string, label: string | null): string {
	const match = /^claude-([a-z]+)-(\d+)(?:-(\d{1,3}))?(?:-\d{8})?(\[.+\])?$/.exec(id);

	if (!match || (label && label.toLowerCase() !== match[1] && label.toLowerCase() !== id)) {
		return label ?? id;
	}

	const family = match[1];
	const minor = match[3] ? "." + match[3] : "";
	return family[0].toUpperCase() + family.slice(1) + " " + match[2] + minor + (match[4] ?? "");
}

function readEfforts(row: JsonRecord): string[] | null {
	if (row.supportsEffort === false) {
		return [];
	}

	if (row.supportsEffort !== true || !Array.isArray(row.supportedEffortLevels)) {
		return null;
	}

	const efforts = new Set<string>();

	for (const level of row.supportedEffortLevels) {
		if (typeof level !== "string" || !level.trim()) {
			return null;
		}

		efforts.add(level.trim());
	}

	return [...efforts];
}

function readReplies(output: string, limit: number): Map<string, JsonRecord> {
	const replies = new Map<string, JsonRecord>();

	for (const line of output.split("\n")) {
		if (Buffer.byteLength(line) > limit) {
			throw createError("CLI_PROTOCOL_ERROR", "Claude Code 目录响应单行超过上限", { provider: PROVIDER });
		}

		let event: unknown;

		try {
			event = JSON.parse(line);
		} catch {
			continue;
		}

		if (!isRecord(event) || event.type !== "control_response" || !isRecord(event.response)) {
			continue;
		}

		const reply = event.response;
		const id = readString(reply, "request_id");

		if (id === "list_models" && reply.subtype === "error" && /unknown|unsupported|not supported/i.test(String(reply.error))) {
			replies.set("legacy", {});
		}

		if (id && REQUESTS.includes(id) && reply.subtype === "success" && isRecord(reply.response)) {
			replies.set(id, reply.response);
		}
	}

	return replies;
}

function parseCatalog(replies: Map<string, JsonRecord>, scope: ModelCatalog["scope"]): ModelCatalog {
	const rows = replies.get("list_models")?.models;
	const settings = replies.get("get_settings")?.applied;
	const applied = isRecord(settings) ? settings : null;
	let isComplete = applied !== null && replies.has("initialize");
	let defaultId: string | null = null;
	const models = new Map<string, ModelInfo>();

	for (const row of Array.isArray(rows) ? rows : []) {
		const value = text(row, "value");

		if (!value || !isRecord(row)) {
			isComplete = false;
			continue;
		}

		if (row.disabled === true) {
			continue;
		}

		const resolved = text(row, "resolvedModel");

		if (value === "default") {
			defaultId = resolved;
			continue;
		}

		let id = resolved ?? value;

		if (value.includes("[") && value.endsWith("]") && !id.includes("[")) {
			id += value.slice(value.lastIndexOf("["));
		}

		const previous = models.get(id);
		const aliases = previous?.aliases ?? [];

		if (value !== id && !aliases.includes(value)) {
			aliases.push(value);
		}

		const declaration: ModelInfo = {
			id,
			displayName: displayName(id, text(row, "displayName")),
			description: text(row, "description"),
			aliases,
			isDefault: false,
			declaredEfforts: readEfforts(row),
			contextWindowTokens: readContextWindow(row),
			supportsFastMode: flag(row.supportsFastMode),
			supportsAutoMode: flag(row.supportsAutoMode),
		};
		if (!previous) {
			models.set(id, declaration);
		} else {
			mergeClaudeLimits(previous, declaration);
			if (value === id) {
				previous.displayName = declaration.displayName;
				previous.description = declaration.description;
			}
		}
	}

	if (models.size === 0) {
		throw createError("CLI_PROTOCOL_ERROR", "Claude Code 未返回有效的模型目录", { provider: PROVIDER });
	}

	for (const model of models.values()) {
		if (defaultId && (model.id === defaultId || model.aliases.includes(defaultId))) {
			model.isDefault = true;
			break;
		}
	}

	return {
		provider: PROVIDER,
		sourceType: "cli",
		source: "list_models",
		scope,
		status: isComplete ? "complete" : "partial",
		models: [...models.values()],
		currentModel: text(applied, "model"),
		currentEffort: text(applied, "effort"),
		ultracode: flag(applied?.ultracode),
	};
}

function queryCatalog(executable: string, config: AgentConfig, env: NodeJS.ProcessEnv, directory: string, help = false): Promise<string> {
	let input = "";

	for (const name of REQUESTS) {
		input += JSON.stringify({
			type: "control_request",
			request_id: name,
			request: {
				subtype: name,
			},
		}) + "\n";
	}

	return new Promise((resolve, reject) => {
		const child = execFile(executable, help ? ["-p", "--help"] : ARGS, {
			cwd: directory,
			env,
			timeout: Math.max(1, Math.round(Math.min(15, config.timeout_seconds) * 1000)),
			killSignal: "SIGKILL",
			maxBuffer: config.max_output_bytes,
			windowsHide: true,
			encoding: "utf8",
		}, (error, stdout) => {
			if (!error) {
				resolve(stdout);
				return;
			}

			if (error.code === "ERR_CHILD_PROCESS_STDIO_MAXBUFFER") {
				reject(createError("CLI_PROTOCOL_ERROR", "Claude Code 目录响应超过上限", { provider: PROVIDER }));
				return;
			}

			reject(createError(error.killed ? "TIMEOUT" : "CLI_PROCESS_FAILED", "Claude Code 目录查询失败", { provider: PROVIDER }));
		});

		child.stdin?.on("error", () => {
			reject(createError("CLI_PROCESS_FAILED", "无法发送 Claude Code 目录请求", { provider: PROVIDER }));
		});
		child.stdin?.end(help ? "" : input);
	});
}

export async function listClaudeModels(config: AgentConfig, environment: NodeJS.ProcessEnv, scope: ModelCatalog["scope"]): Promise<ModelCatalog> {
	const executable = await resolveExecutable(config.executable_path, environment.PATH, PROVIDER);
	const directory = await mkdtemp(join(tmpdir(), "common-llm-"));

	try {
		const env: NodeJS.ProcessEnv = {
			PATH: environment.PATH,
		};

		if (scope === "current_account") {
			env.HOME = environment.HOME;
			env.USER = environment.USER;
			env.CLAUDE_CONFIG_DIR = environment.CLAUDE_CONFIG_DIR;
		} else {
			env.HOME = directory;
			env.CLAUDE_CONFIG_DIR = directory;
		}

		const output = await queryCatalog(executable, config, env, directory);
		const replies = readReplies(output, config.max_line_bytes);

		if (replies.has("legacy") && !replies.has("list_models")) {
			const configured = text(replies.get("get_settings")?.applied, "model");
			const model = readModel({ id: configured }, PROVIDER);

			if (model && configured !== "default") {
				return {
					provider: PROVIDER,
					sourceType: "cli",
					source: "get_settings",
					scope,
					status: "partial",
					models: [model],
					warnings: ["configured_only"],
					currentModel: model.id,
					currentEffort: null,
					ultracode: null,
				};
			}

			const help = await queryCatalog(executable, config, env, directory, true);
			const models = new Map<string, ModelInfo>();

			for (const line of help.split("\n")) {
				if (!/^\s*--model\s/.test(line)) {
					continue;
				}

				for (const match of line.matchAll(/['"]([a-zA-Z0-9_.:-]+)['"]/g)) {
					const model = readModel({ id: match[1] }, PROVIDER);

					if (model) {
						models.set(model.id, model);
					}
				}
			}

			if (models.size > 0) {
				return {
					provider: PROVIDER,
					sourceType: "cli",
					source: "help",
					status: "partial",
					scope,
					models: [...models.values()],
					warnings: ["examples_only"],
					currentEffort: null,
					currentModel: null,
					ultracode: null,
				};
			}
		}

		return parseCatalog(replies, scope);
	} finally {
		await rm(directory, {
			recursive: true,
			force: true,
		});
	}
}
