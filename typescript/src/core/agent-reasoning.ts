/**
 * 校验 Agent 思考参数及其与模型目录和原生选项之间的冲突
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */

import { resolveTier, validateNativeTier, validateSelection } from "./catalog.js";
import { createError } from "./errors.js";
import { validateReasoning } from "./model-support.js";

import type { AgentRequest } from "./types.js";

export function validateAgentReasoning(request: AgentRequest, config: Record<string, unknown>, client: object = request): void {
	const reasoning = request.reasoning;
	validateSelection(request.modelInfo, request.agent, "cli", request.model, reasoning?.effort, client);
	const options = {
		...config,
		...request.nativeOptions,
	};
	validateNativeTier(request.modelInfo, options, request.agent);

	if (!reasoning) {
		return;
	}

	const provider = request.agent;
	const invalid = (message: string): never => {
		throw createError("CONFIG_INVALID", message, { provider });
	};

	validateReasoning(reasoning, provider);
	const { effort, ultracode, summaryMode, budgetTokens } = reasoning;
	const isClaude = provider === "claude_code";

	if (isClaude) {
		if (summaryMode || ["none", "minimal", "ultra", "persistent"].includes(effort ?? "") || (ultracode && effort !== "xhigh")) {
			invalid("Claude Code 思考参数无效");
		}
	} else if (budgetTokens != null || ultracode != null) {
		invalid("Codex 不支持该思考参数");
	}

	resolveTier(reasoning, request.modelInfo, provider, provider);
	const reserved: string[] = [];

	if (reasoning.fast != null || reasoning.serviceTier != null) {
		reserved.push("service_tier", "serviceTier", "serviceTierForTurn", "fastMode", "fast_mode", "settings");
	}

	if (effort || budgetTokens) {
		reserved.push("effort", "effortLevel", "modelReasoningEffort", "model_reasoning_effort", "thinking", "maxThinkingTokens");
	}

	if (ultracode != null) {
		reserved.push("settings", "ultracode");
	}

	if (summaryMode || (reasoning.includeContent && !isClaude)) {
		reserved.push("summary", "model_reasoning_summary");
	}

	for (const values of [options, options.turn, options.config, options.settings, options.extraArgs]) {
		if (values && typeof values === "object" && reserved.some((key) => Object.hasOwn(values, key))) {
			invalid("思考参数与原生选项冲突");
		}
	}
}
