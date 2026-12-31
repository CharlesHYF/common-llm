/**
 * 校验 Agent 思考参数及其与模型目录和原生选项之间的冲突
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */

import { createError } from "./errors.js";
import { validateReasoning } from "./model-support.js";

import type { AgentRequest } from "./types.js";

export function validateAgentReasoning(request: AgentRequest, config: Record<string, unknown>): void {
	const reasoning = request.reasoning;

	if (!reasoning) {
		return;
	}

	const provider = request.agent;
	const invalid = (message: string): never => {
		throw createError("CONFIG_INVALID", message, { provider });
	};

	validateReasoning(reasoning, provider);
	const { effort, ultracode, summaryMode, budgetTokens } = reasoning;
	const model = request.modelInfo;
	const isClaude = provider === "claude_code";

	if (model) {
		if (request.model !== model.id && !model.aliases.includes(request.model ?? "")) {
			invalid("目录模型与请求不一致");
		}

		for (const levels of [model.declaredEfforts, model.selectableEfforts]) {
			if (levels && effort && !levels.includes(effort)) {
				invalid("模型不支持请求的思考档位");
			}
		}
	}

	if (isClaude) {
		if (summaryMode || ["none", "minimal", "ultra", "persistent"].includes(effort ?? "") || (ultracode && effort !== "xhigh")) {
			invalid("Claude Code 思考参数无效");
		}
	} else if (budgetTokens != null || ultracode != null) {
		invalid("Codex 不支持该思考参数");
	}

	const reserved: string[] = [];

	if (effort || budgetTokens) {
		reserved.push("effort", "effortLevel", "modelReasoningEffort", "model_reasoning_effort", "thinking", "maxThinkingTokens");
	}

	if (ultracode != null) {
		reserved.push("settings", "ultracode");
	}

	if (summaryMode || (reasoning.includeContent && !isClaude)) {
		reserved.push("summary", "model_reasoning_summary");
	}

	const options = {
		...config,
		...request.nativeOptions,
	};

	for (const values of [options, options.turn, options.config, options.settings, options.extraArgs]) {
		if (values && typeof values === "object" && reserved.some((key) => Object.hasOwn(values, key))) {
			invalid("思考参数与原生选项冲突");
		}
	}
}
