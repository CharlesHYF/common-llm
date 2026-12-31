/**
 * 区分可展示的思考摘要与同来源工具续传所需的完整消息
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */

import { createError } from "./errors.js";

import type { Message, ModelResponse } from "./types.js";

export function getReasoningParts(response: ModelResponse, includeContent = false): string[] {
	const texts: string[] = [];

	for (const part of response.contentParts) {
		if (includeContent && part.type === "reasoning" && !part.redacted && part.text) {
			texts.push(part.text);
		}
	}

	return texts;
}

export function continuation(response: ModelResponse, provider: string): Message {
	if (provider !== response.provider) {
		throw createError("CONFIG_INVALID", "工具续传必须使用原提供商实例", { provider });
	}

	return {
		role: "assistant",
		content: structuredClone(response.contentParts),
	};
}
