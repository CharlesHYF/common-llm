/**
 * 描述模型目录的来源、版本、别名和厂商声明的能力
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */

import { createError } from "./errors.js";

import type { Reasoning } from "./types.js";

export function resolveTier(reasoning: Reasoning | null | undefined, model: ModelInfo | null | undefined, protocol: string, provider: string): string | undefined {
	if (reasoning?.fast == null && reasoning?.serviceTier == null) {
		return;
	}

	const { fast, serviceTier } = reasoning;
	const isFast = fast || serviceTier === "fast" || serviceTier === "priority";

	if ((fast != null && (typeof fast !== "boolean" || serviceTier != null)) || (isFast && (model?.supportsFastMode === false || model?.capabilities?.fast === false))) {
		throw createError("CONFIG_INVALID", "快速模式不可用或与服务等级冲突", { provider });
	}

	if (protocol === "claude_code" && fast != null) {
		return;
	}

	if (protocol === "anthropic" || protocol === "gemini") {
		const accelerated = protocol === "anthropic" ? "fast" : "priority";
		const selected = serviceTier ?? (fast ? accelerated : "standard");

		if (selected !== "standard" && (selected !== accelerated || (model?.serviceTiers?.length && !model.serviceTiers.includes(selected)))) {
			throw createError("CONFIG_INVALID", "模型不支持请求的速度", { provider });
		}

		return selected;
	}

	if (protocol !== "codex" && protocol !== "openai") {
		throw createError("CONFIG_INVALID", "当前协议不支持该服务等级", { provider });
	}

	const tiers = model?.serviceTiers ?? [];
	const fastTier = tiers.includes("fast") || (protocol === "codex" && !tiers.includes("priority")) ? "fast" : "priority";
	const tier = fast == null ? serviceTier : fast ? fastTier : "default";
	const supported = protocol === "codex" ? ["default", "fast", "priority"] : ["default", "auto", "fast", "priority", "flex", "scale"];

	if (!tier || !supported.includes(tier) || (tier !== "default" && tiers.length && !tiers.includes(tier))) {
		throw createError("CONFIG_INVALID", "模型不支持请求的服务等级", { provider });
	}

	return tier;
}

const origins = new WeakMap<object, symbol>();

export function originOf(client: object): symbol {
	const value = origins.get(client) ?? Symbol();
	origins.set(client, value);
	return value;
}

export function bindCatalog(catalog: ModelCatalog, client: object, observedAt = Math.floor(Date.now() / 1000)): ModelCatalog {
	Object.defineProperty(catalog, "observedAt", { value: observedAt, enumerable: false });
	origins.set(catalog, originOf(client));

	for (const model of catalog.models) {
		origins.set(model, originOf(client));
	}

	return catalog;
}

export function validateNativeTier(model: ModelInfo | null | undefined, options: Record<string, unknown>, provider: string): void {
	if (!model) {
		return;
	}

	for (const values of [options, options.turn, options.config, options.settings, options.extraArgs]) {
		if (!values || typeof values !== "object") {
			continue;
		}

		for (const key of ["service_tier", "serviceTier", "serviceTierForTurn", "fastMode", "fast_mode", "speed"]) {
			const value = (values as Record<string, unknown>)[key];
			const isTier = value === "priority" || value === "fast";
			if ((isTier || value === true || value === "true") && (model.supportsFastMode === false || model.capabilities?.fast === false || (isTier && model.serviceTiers?.length && !model.serviceTiers.includes(value)))) {
				throw createError("CONFIG_INVALID", "模型不支持原生快速参数", { provider });
			}
		}
	}
}

export function validateSelection(model: ModelInfo | null | undefined, provider: string, kind: string, name: string | null | undefined, effort: string | null | undefined, client: object): void {
	if (!model) {
		return;
	}

	if ((model.provider && model.provider !== provider) || (model.sourceType && model.sourceType !== kind)
		|| ((model.source || origins.has(model)) && origins.get(model) !== originOf(client))) {
		throw createError("CONFIG_INVALID", "模型能力来源或配置已失效", { provider });
	}

	if (name !== model.id && !model.aliases.includes(name ?? "") && !(name === "default" && model.isDefault)) {
		throw createError("CONFIG_INVALID", "目录模型与请求不一致", { provider });
	}

	for (const levels of [model.declaredEfforts, model.selectableEfforts, model.allowedEfforts]) {
		if (levels && effort && !levels.includes(effort)) {
			throw createError("CONFIG_INVALID", "模型不支持请求的思考档位", { provider });
		}
	}
}

export interface CatalogOptions {
	source?: string;
	cursor?: string;
	limit?: number;
	maxPages?: number;
	includeHidden?: boolean;
	timeoutSeconds?: number;
	maxResponseBytes?: number;
}

export function validateCatalogOptions(kind: string, provider: string, options: CatalogOptions): void {
	const source = kind === "api" ? "models" : provider === "codex" ? "model/list" : "list_models";
	const { limit, cursor, maxPages, includeHidden, timeoutSeconds, maxResponseBytes } = options;

	if ((options.source !== undefined && source !== options.source)
		|| (maxResponseBytes !== undefined && (kind !== "api" || !Number.isInteger(maxResponseBytes) || maxResponseBytes < 1 || maxResponseBytes > 4194304))
		|| (limit !== undefined && (!Number.isInteger(limit) || limit < 1 || limit > 1000))
		|| (maxPages !== undefined && (!Number.isInteger(maxPages) || maxPages < 1 || maxPages > 64))
		|| (includeHidden !== undefined && typeof includeHidden !== "boolean")
		|| (timeoutSeconds !== undefined && (!Number.isFinite(timeoutSeconds) || timeoutSeconds <= 0 || timeoutSeconds > 86400))
		|| (cursor !== undefined && (typeof cursor !== "string" || !cursor.trim()))
		|| (source === "list_models" && (limit || cursor || includeHidden))) {
		throw createError("CONFIG_INVALID", "目录来源或分页选项无效", { provider });
	}
}

export interface ModelInfo {
	allowedEfforts?: string[];
	provider?: string | null;
	sourceType?: string | null;
	source?: string | null;
	requestedModel?: string | null;
	resolvedId?: string | null;
	isPinned?: boolean | null;
	lifecycle?: string | null;
	version?: string | null;
	capabilities?: Record<string, boolean>;
	id: string;
	displayName: string;
	description: string | null;
	aliases: string[];
	isDefault: boolean;
	declaredEfforts: string[] | null;
	supportsFastMode: boolean | null;
	supportsAutoMode: boolean | null;
	defaultEffort?: string | null;
	selectableEfforts?: string[] | null;
	effortDescriptions?: Record<string, string>;
	methods?: string[];
	serviceTiers?: string[];
	contextWindowTokens?: number | null;
	maxInputTokens?: number | null;
	maxOutputTokens?: number | null;
}

export interface ModelCatalog {
	readonly observedAt?: number;
	provider: string;
	sourceType: string;
	source: string;
	scope: "isolated" | "current_account";
	status: "complete" | "partial" | "unavailable";
	nextCursor?: string | null;
	warnings?: string[];
	discardedRows?: number;
	models: ModelInfo[];
	currentModel: string | null;
	currentEffort: string | null;
	ultracode: boolean | null;
}

export function getModel(catalog: ModelCatalog, name: string): ModelInfo | null {
	for (const model of catalog.models) {
		if (model.id === name || model.aliases.includes(name) || (name === "default" && model.isDefault)) {
			return model;
		}
	}

	return null;
}

export function getModelCapabilities(catalog: ModelCatalog, name: string, allowedEfforts?: readonly string[]): ModelInfo | null {
	const model = getModel(catalog, name);

	if (!model) {
		return null;
	}

	const result = structuredClone(model);
	if (origins.has(model)) {
		origins.set(result, originOf(model));
	}

	if (allowedEfforts) {
		result.allowedEfforts = [...allowedEfforts];
	}

	result.requestedModel = name;

	if (name !== result.id) {
		result.isPinned = false;
	}

	if (allowedEfforts && model.selectableEfforts) {
		result.selectableEfforts = [];

		for (const level of model.selectableEfforts) {
			if (allowedEfforts.includes(level)) {
				result.selectableEfforts.push(level);
			}
		}
	}

	return result;
}
