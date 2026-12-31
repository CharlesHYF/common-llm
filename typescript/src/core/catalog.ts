/**
 * 描述模型目录的来源、版本、别名和厂商声明的能力
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */

export interface ModelInfo {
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
	maxInputTokens?: number | null;
	maxOutputTokens?: number | null;
}

export interface ModelCatalog {
	provider: string;
	sourceType: string;
	source: string;
	scope: "isolated" | "current_account";
	status: "complete" | "partial" | "unavailable";
	nextCursor?: string | null;
	warnings?: string[];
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
