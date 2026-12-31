/**
 * 读取 API 与 Codex 模型分页并保留每个型号的能力声明
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */

import { spawn } from "node:child_process";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createInterface } from "node:readline";

import { VERSION } from "../version.js";
import { classifyHttpStatus, createError, isCommonLlmError, isQuotaError } from "./errors.js";
import { isRecord, readRecord, readString } from "./json.js";
import { resolveExecutable } from "./process.js";

import type { AgentConfig, ProviderConfig } from "../config/types.js";
import type { CatalogOptions, ModelCatalog, ModelInfo } from "./catalog.js";
import type { JsonRecord } from "./json.js";

const ENDPOINTS = {
	openai: "https://api.openai.com/v1",
	anthropic: "https://api.anthropic.com/v1",
	gemini: "https://generativelanguage.googleapis.com/v1beta",
};
const MAX_BYTES = 4 * 1024 * 1024;
const MAX_PAGES = 64;

function readIdentifier(value: string | null | undefined, key: string): string | null {
	if (!value || !/^[A-Za-z0-9._:-]{1,128}$/.test(value) || (key && value.includes(key))) {
		return null;
	}

	return value;
}

function text(row: unknown, key: string): string | null {
	return readString(row, key)?.trim() || null;
}

function limit(value: unknown): number | null {
	return typeof value === "number" && Number.isSafeInteger(value) && value > 0 ? value : null;
}

export function readContextWindow(row: JsonRecord): number | undefined {
	const value = limit(row.context_window ?? row.contextWindow ?? row.contextWindowTokens ?? row.max_context_window);
	const percent = limit(row.effective_context_window_percent ?? row.effectiveContextWindowPercent ?? 100);
	if (value === null || percent === null || percent > 100) {
		return undefined;
	}

	return Math.floor(value / 100) * percent + Math.floor((value % 100) * percent / 100) || undefined;
}

function intersect(first: string[] | null, second: string[] | null): string[] | null {
	if (!first || !second) {
		return first ?? second;
	}

	const result: string[] = [];
	const levels = ["none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra", "persistent"];
	const rank = (value: string) => levels.includes(value) ? levels.indexOf(value) : levels.length;
	for (const value of first) {
		if (second.includes(value) && !result.includes(value)) {
			result.push(value);
		}
	}

	return result.sort((left, right) => rank(left) - rank(right) || left.localeCompare(right));
}

function minimum(first?: number | null, second?: number | null): number | null {
	return first && second ? Math.min(first, second) : first ?? second ?? null;
}

export function mergeClaudeLimits(model: ModelInfo, other: ModelInfo): void {
	model.declaredEfforts = intersect(model.declaredEfforts, other.declaredEfforts);
	model.contextWindowTokens = minimum(model.contextWindowTokens, other.contextWindowTokens) ?? undefined;
	if (model.supportsFastMode === null || other.supportsFastMode === false) {
		model.supportsFastMode = other.supportsFastMode;
	}

	if (model.supportsAutoMode === null || other.supportsAutoMode === false) {
		model.supportsAutoMode = other.supportsAutoMode;
	}
}

function mergeDeclarations(model: ModelInfo, other: ModelInfo): void {
	const flags = model.capabilities ??= Object.create(null);
	for (const [key, enabled] of Object.entries(other.capabilities ?? {})) {
		flags[key] = enabled && flags[key] !== false;
	}

	model.declaredEfforts = intersect(model.declaredEfforts, other.declaredEfforts);
	if (model.defaultEffort !== other.defaultEffort || (model.declaredEfforts && !model.declaredEfforts.includes(model.defaultEffort ?? ""))) {
		model.defaultEffort = null;
	}

	if (other.supportsFastMode !== null) {
		if (model.supportsFastMode === null) {
			model.serviceTiers = other.serviceTiers;
			model.supportsFastMode = other.supportsFastMode;
		} else {
			if (!model.serviceTiers?.length && model.supportsFastMode) {
				model.serviceTiers = other.serviceTiers;
			} else if (other.serviceTiers?.length || !other.supportsFastMode) {
				model.serviceTiers = intersect(model.serviceTiers ?? [], other.serviceTiers ?? []) ?? [];
			}

			const tiers = model.serviceTiers ?? [];
			const hasFastTier = (!tiers.length && !other.serviceTiers?.length) || tiers.includes("fast") || tiers.includes("priority");
			model.supportsFastMode = model.supportsFastMode && other.supportsFastMode && hasFastTier;
		}
	}

	if (model.supportsFastMode === false && "fast" in flags) {
		flags.fast = false;
	}

	model.maxInputTokens = minimum(model.maxInputTokens, other.maxInputTokens);
	model.maxOutputTokens = minimum(model.maxOutputTokens, other.maxOutputTokens);
	model.contextWindowTokens = minimum(model.contextWindowTokens, other.contextWindowTokens) ?? undefined;
}

export function readModel(row: JsonRecord, kind: string): ModelInfo | null {
	let id = text(row, "id");
	const methods: string[] = [];

	if (kind === "gemini") {
		id = text(row, "name")?.replace(/^models\//, "") ?? null;

		if (Array.isArray(row.supportedGenerationMethods)) {
			for (const method of row.supportedGenerationMethods) {
				if (typeof method === "string") {
					methods.push(method);
				}
			}
		}
	}

	if (kind === "codex") {
		id = text(row, "model") ?? id;
	}

	let identity = row.id;
	if (kind === "gemini") {
		identity = row.name;
	} else if (kind === "codex" && text(row, "model")) {
		identity = row.model;
	}

	if (!id || typeof identity !== "string" || identity.trim() !== identity || id.trim() !== id || /[\p{Cc}\p{Cf}]/u.test(identity)) {
		return null;
	}

	const serviceTiers: string[] = [];
	let supportsFastMode: boolean | null = null;

	if (Array.isArray(row.serviceTiers)) {
		for (const tier of row.serviceTiers) {
			const value = typeof tier === "string" ? tier : text(tier, "id");

			if (value && !serviceTiers.includes(value)) {
				serviceTiers.push(value);
			}
		}

		supportsFastMode = serviceTiers.includes("fast") || serviceTiers.includes("priority");
	}

	const effortDescriptions: Record<string, string> = Object.create(null);
	let declaredEfforts: string[] | null = null;

	if (Array.isArray(row.supportedReasoningEfforts)) {
		declaredEfforts = [];

		for (const level of row.supportedReasoningEfforts) {
			const value = typeof level === "string" ? level.trim() : text(level, "reasoningEffort");

			if (!value) {
				declaredEfforts = null;
				break;
			}

			if (!declaredEfforts.includes(value)) {
				declaredEfforts.push(value);
			}

			const description = text(level, "description");

			if (description) {
				effortDescriptions[value] = description;
			}
		}
	}

	const features = readRecord(row, "capabilities");
	const capabilities: Record<string, boolean> = Object.create(null);

	for (const [feature, detail] of Object.entries(features)) {
		if (isRecord(detail) && typeof detail.supported === "boolean") {
			capabilities[feature] = detail.supported;
		}
	}

	if (kind === "anthropic" && isRecord(features.effort)) {
		const effort = features.effort;

		if (effort.supported === false) {
			declaredEfforts = [];
		} else {
			for (const level of ["low", "medium", "high", "xhigh", "max"]) {
				const choice = readRecord(effort, level);

				if (typeof choice.supported === "boolean") {
					declaredEfforts ??= [];
					if (choice.supported && !declaredEfforts.includes(level)) {
						declaredEfforts.push(level);
					}
				}
			}
		}
	}

	if (kind === "codex" && Array.isArray(row.inputModalities)) {
		capabilities.vision = row.inputModalities.includes("image") && capabilities.vision !== false;
	}

	if (methods.length) {
		capabilities.embeddings = methods.includes("embedContent") || methods.includes("batchEmbedContents");
	}

	for (const key of ["tools", "reasoning", "vision", "file_input", "fast"]) {
		for (const value of [row["supports_" + key], features[key]]) {
			if (typeof value === "boolean") {
				capabilities[key] = value && capabilities[key] !== false;
			}
		}
	}

	for (const flag of [row.supportsFastMode, row.supports_fast_mode, capabilities.fast]) {
		if (typeof flag === "boolean") {
			supportsFastMode = flag && supportsFastMode !== false;
			capabilities.fast = supportsFastMode;
		}
	}

	if (Array.isArray(row.reasoning_efforts)) {
		const levels: string[] = [];
		for (const value of row.reasoning_efforts) {
			if (typeof value === "string" && value.trim() && !levels.includes(value.trim())) {
				levels.push(value.trim());
			}
		}

		declaredEfforts = intersect(declaredEfforts, levels);
	}

	return {
		contextWindowTokens: readContextWindow(row),
		capabilities,
		lifecycle: text(row, "lifecycle"),
		version: text(row, "version"),
		id,
		displayName: text(row, "displayName") ?? text(row, "display_name") ?? id,
		description: text(row, "description"),
		aliases: [],
		isDefault: row.isDefault === true,
		declaredEfforts: capabilities.reasoning === false ? [] : declaredEfforts,
		supportsFastMode,
		supportsAutoMode: null,
		defaultEffort: text(row, "defaultReasoningEffort"),
		effortDescriptions,
		methods,
		serviceTiers,
		maxInputTokens: limit(row.inputTokenLimit) ?? limit(row.max_input_tokens),
		maxOutputTokens: limit(row.outputTokenLimit) ?? limit(row.max_tokens),
	};
}

export function resolveEfforts(catalog: ModelCatalog, protocol = ""): ModelCatalog {
	const allowed = new Set(["low", "medium", "high", "xhigh", "max"]);

	if (catalog.sourceType === "api") {
		if (protocol === "gemini") {
			allowed.delete("xhigh");
			allowed.delete("max");
		}

		if (protocol !== "anthropic") {
			allowed.add("minimal");
		}

		allowed.add("none");
	} else if (catalog.provider === "codex") {
		for (const value of ["minimal", "none", "ultra", "persistent"]) {
			allowed.add(value);
		}
	}

	catalog.warnings ??= [];
	catalog.nextCursor ??= null;

	for (const model of catalog.models) {
		model.provider = catalog.provider;
		model.sourceType = catalog.sourceType;
		model.source = catalog.source;
		model.resolvedId = model.id;
		model.requestedModel = model.id;
		model.isPinned = catalog.source === "list_models" && model.aliases.length > 0 ? true : null;
		model.lifecycle ??= null;
		model.version ??= null;
		model.capabilities ??= {};
		model.defaultEffort ??= null;
		model.methods ??= [];
		model.serviceTiers ??= [];
		model.effortDescriptions ??= {};
		model.maxInputTokens ??= null;
		model.maxOutputTokens ??= null;
		model.selectableEfforts = null;

		if (model.declaredEfforts !== null) {
			model.selectableEfforts = [];

			for (const value of model.declaredEfforts) {
				if (allowed.has(value)) {
					model.selectableEfforts.push(value);
				}
			}
		}
	}

	return catalog;
}

type ReadPage = (cursor: string | null) => Promise<JsonRecord>;

function hasInvalidDeclaration(row: JsonRecord): boolean {
	const flags = row.capabilities === undefined ? {} : row.capabilities;
	if (!isRecord(flags)) {
		return true;
	}

	for (const key of ["tools", "reasoning", "vision", "file_input", "fast"]) {
		if ("supports_" + key in row && typeof row["supports_" + key] !== "boolean") {
			return true;
		}

		const value = flags[key];
		if (key in flags && typeof (isRecord(value) ? value.supported : value) !== "boolean") {
			return true;
		}
	}

	if ("reasoning_efforts" in row) {
		if (!Array.isArray(row.reasoning_efforts)) {
			return true;
		}

		for (const level of row.reasoning_efforts) {
			if (typeof level !== "string" || !level.trim()) {
				return true;
			}
		}
	}

	return false;
}

async function readPages(provider: string, kind: string, scope: ModelCatalog["scope"], currentModel: string | null, options: CatalogOptions, read: ReadPage): Promise<ModelCatalog> {
	const seen = new Set<string>();
	const models = new Map<string, ModelInfo>();
	const warnings = new Set<string>();
	let discardedRows = 0;
	let cursor: string | null = options.cursor ?? null;
	let pageCount = 0;

	if (cursor) {
		seen.add(cursor);
	}
	const isCodex = kind === "codex";

	while (true) {
		let page: JsonRecord;
		let rows: unknown;

		try {
			page = await read(cursor);
			rows = kind === "gemini" ? page.models : page.data;

			if (!Array.isArray(rows)) {
				throw createError(isCodex ? "CLI_PROTOCOL_ERROR" : "PROVIDER_ERROR", "无效的模型目录响应", { provider });
			}
		} catch (error) {
			if (pageCount === 0) {
				if (isCommonLlmError(error)) {
					throw error;
				}

				throw createError("PROVIDER_ERROR", "模型目录请求失败", { provider });
			}

			warnings.add("page_failed");
			break;
		}

		pageCount += 1;
		for (const row of rows) {
			if (isRecord(row) && ((row.hidden === true && !options.includeHidden) || row.lifecycle === "retired")) {
				continue;
			}

			const model = isRecord(row) ? readModel(row, kind) : null;

			if (!model) {
				discardedRows += 1;
				continue;
			}

			if (!isCodex && isRecord(row) && hasInvalidDeclaration(row)) {
				warnings.add("invalid_capabilities");
			}

			const methods = model.methods;

			if (methods?.length && !methods.includes("generateContent") && !methods.includes("streamGenerateContent")) {
				continue;
			}

			const previous = models.get(model.id);
			if (previous) {
				mergeDeclarations(previous, model);
			} else {
				models.set(model.id, model);
			}
		}

		const field = kind === "gemini" ? "nextPageToken" : "nextCursor";
		const token = kind === "gemini" || isCodex;
		const more = token ? Boolean(page[field]) : page.has_more === true;
		cursor = null;

		if (!more) {
			break;
		}

		const next = text(page, token ? field : "last_id");

		if (!next) {
			warnings.add("missing_cursor");
		} else if (seen.has(next)) {
			warnings.add("repeated_cursor");
		} else if (pageCount >= (options.maxPages ?? MAX_PAGES)) {
			warnings.add("page_limit");
			cursor = next;
		} else {
			seen.add(next);
			cursor = next;
			continue;
		}

		break;
	}

	return {
		provider,
		sourceType: isCodex ? "cli" : "api",
		source: isCodex ? "model/list" : "models",
		scope,
		status: warnings.size ? "partial" : "complete",
		models: [...models.values()],
		currentModel,
		currentEffort: null,
		ultracode: null,
		nextCursor: cursor,
		warnings: [...warnings],
		...(discardedRows ? { discardedRows } : {}),
	};
}

export async function listApiModels(provider: string, config: ProviderConfig, scope: ModelCatalog["scope"], options: CatalogOptions = {}): Promise<ModelCatalog> {
	const kind = config.type;
	let base = (config.base_url || ENDPOINTS[kind]).replace(/\/+$/, "");
	const key = config.api_key ?? "";
	const headers = new Headers();
	let param = "after";

	if (kind !== "openai" && !/\/v1(beta)?$/.test(base)) {
		base += kind === "gemini" ? "/v1beta" : "/v1";
	}

	if (kind === "anthropic") {
		headers.set("x-api-key", key);
		headers.set("anthropic-version", "2023-06-01");
		param = "after_id";
	} else if (kind === "gemini") {
		headers.set("x-goog-api-key", key);
		param = "pageToken";
	} else {
		headers.set("Authorization", "Bearer " + key);
	}

	const signal = AbortSignal.timeout(Math.max(1, Math.round((options.timeoutSeconds ?? config.timeout_seconds) * 1000)));

	return readPages(provider, kind, scope, config.default_model ?? null, options, async (cursor) => {
		const url = new URL(base + "/models");

		if (cursor) {
			url.searchParams.set(param, cursor);
		}

		if (options.limit) {
			url.searchParams.set(kind === "gemini" ? "pageSize" : "limit", String(options.limit));
		}

		const response = await fetch(url, {
			headers,
			signal,
			redirect: "manual",
		});

		const chunks: Uint8Array[] = [];
		let total = 0;

		for await (const chunk of response.body ?? []) {
			total += chunk.length;

			if (total > (options.maxResponseBytes ?? MAX_BYTES)) {
				if (response.status !== 200) {
					chunks.length = 0;
					break;
				}

				throw createError("PROVIDER_ERROR", "模型目录超过上限", { provider });
			}

			chunks.push(chunk);
		}

		const text = Buffer.concat(chunks).toString("utf8");

		if (response.status === 200) {
			return JSON.parse(text);
		}

		let failure: unknown;

		try {
			const payload: unknown = JSON.parse(text);
			failure = isRecord(payload) ? payload.error ?? payload : null;
		} catch {
			failure = null;
		}

		const vendorCode = readString(failure, "code") ?? readString(failure, "type") ?? readString(failure, "status");
		const isQuota = isQuotaError(response.status, failure) || (response.status === 402 && vendorCode === "billing_error");
		const classification = classifyHttpStatus(response.status, isQuota, false);
		throw createError(classification.category, "模型目录请求失败", {
			provider,
			vendorCode: readIdentifier(vendorCode, key),
			statusCode: response.status,
			requestId: readIdentifier(response.headers.get("x-request-id") ?? response.headers.get("request-id"), key),
			retryHeader: response.headers.get("retry-after"),
			retriable: classification.retriable,
		});
	});
}

type Rpc = (method: string, params: JsonRecord) => Promise<JsonRecord>;

export async function withCodexProbe<T>(config: AgentConfig, environment: NodeJS.ProcessEnv, scope: string, query: (call: Rpc) => Promise<T>): Promise<T> {
	const provider = "codex";
	const executable = await resolveExecutable(config.executable_path, environment.PATH, provider);
	const directory = await mkdtemp(join(tmpdir(), "common-llm-"));
	const env: NodeJS.ProcessEnv = {
		PATH: environment.PATH,
		HOME: directory,
		CODEX_HOME: directory,
	};

	if (scope === "current_account") {
		env.HOME = environment.HOME;
		env.USER = environment.USER;
		env.CODEX_HOME = config.home_directory || environment.CODEX_HOME;
	}

	const child = spawn(executable, ["app-server", "--listen", "stdio://"], {
		cwd: directory,
		env,
		windowsHide: true,
		detached: process.platform !== "win32",
		stdio: ["pipe", "pipe", "ignore"],
	});
	const stop = () => {
		try {
			if (child.pid && process.platform !== "win32") {
				process.kill(-child.pid, "SIGKILL");
			} else {
				child.kill("SIGKILL");
			}
		} catch {
			// 进程可能已经退出
		}
	};
	const exit = new Promise<void>((resolve) => child.once("close", () => resolve()));
	let isTimeout = false;
	const timer = setTimeout(() => {
		isTimeout = true;
		stop();
	}, Math.min(15, config.timeout_seconds) * 1000);
	const lines = createInterface({ input: child.stdout });
	const iterator = lines[Symbol.asyncIterator]();
	let id = 0;
	let total = 0;
	child.on("error", () => lines.close());
	child.stdin.on("error", stop);
	child.stdout.on("data", (chunk: Buffer) => {
		total += chunk.length;

		if (total > config.max_output_bytes) {
			stop();
		}
	});
	const call: Rpc = async (method, params) => {
		id += 1;
		child.stdin.write(JSON.stringify({ method, id, params }) + "\n");

		while (true) {
			const line = await iterator.next();

			if (line.done || Buffer.byteLength(line.value) > config.max_line_bytes || total > config.max_output_bytes) {
				throw createError(isTimeout ? "TIMEOUT" : "CLI_PROTOCOL_ERROR", "Codex 控制请求失败", { provider });
			}

			const reply: unknown = JSON.parse(line.value);

			if (!isRecord(reply) || reply.id !== id || reply.method) {
				continue;
			}

			if (reply.error || !isRecord(reply.result)) {
				throw createError("CLI_PROTOCOL_ERROR", "Codex 控制请求失败", { provider });
			}

			return reply.result;
		}
	};

	try {
		await call("initialize", {
			clientInfo: {
				name: "common_llm",
				version: VERSION,
			},
			capabilities: { experimentalApi: true },
		});
		child.stdin.write('{"method":"initialized"}\n');
		return await query(call);
	} catch (error) {
		if (isCommonLlmError(error)) {
			throw error;
		}

		throw createError("CLI_PROTOCOL_ERROR", "Codex 控制请求失败", { provider });
	} finally {
		clearTimeout(timer);
		lines.close();
		stop();
		await exit;
		await rm(directory, { recursive: true, force: true });
	}
}

export function listCodexModels(config: AgentConfig, environment: NodeJS.ProcessEnv, scope: ModelCatalog["scope"], options: CatalogOptions = {}): Promise<ModelCatalog> {
	return withCodexProbe(config, environment, scope, (call) => readPages("codex", "codex", scope, null, options, (cursor) => {
		const params: JsonRecord = { includeHidden: options.includeHidden ?? false };

		if (options.limit) {
			params.limit = options.limit;
		}

		if (cursor) {
			params.cursor = cursor;
		}

		return call("model/list", params);
	}));
}
