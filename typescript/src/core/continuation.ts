/**
 * 区分可展示的思考摘要与同来源工具续传所需的完整消息
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */

import { originOf } from "./catalog.js";
import { createError } from "./errors.js";

import type { Message, ModelResponse } from "./types.js";

const binding = Symbol("modelOrigin");

interface BoundContext {
	[binding]?: { origin: symbol; protocol: string };
}

export function bindResponse(response: ModelResponse & BoundContext, client: object, protocol: string): void {
	response[binding] = { origin: originOf(client), protocol };
}

export function validateContinuation(messages: (Message & BoundContext)[], client: object, provider: string): void {
	for (const message of messages) {
		if (message[binding] && message[binding].origin !== originOf(client)) {
			throw createError("CONFIG_INVALID", "续传消息来自不同的配置实例", { provider });
		}
	}
}

export function getReasoningParts(response: ModelResponse, includeContent = false): string[] {
	const texts: string[] = [];

	for (const part of response.contentParts) {
		if (includeContent && part.type === "reasoning" && !part.redacted && part.text) {
			texts.push(part.text);
		}
	}

	return texts;
}

export function continuation(response: ModelResponse & BoundContext, provider: string): Message {
	if (provider !== response.provider) {
		throw createError("CONFIG_INVALID", "工具续传必须使用原提供商实例", { provider });
	}

	const protocol = response[binding]?.protocol ?? provider;

	for (const part of response.contentParts) {
		if (part.type !== "reasoning") {
			continue;
		}

		if ((protocol === "anthropic" || protocol === "gemini") && !part.signature?.trim()) {
			throw createError("CONFIG_INVALID", "思考片段缺少续传签名", { provider });
		}

		if ((protocol === "responses" || protocol === "openai") && !part.id?.trim()) {
			throw createError("CONFIG_INVALID", "思考片段缺少续传标识", { provider });
		}
	}

	const message: Message & BoundContext = {
		role: "assistant",
		content: structuredClone(response.contentParts),
	};

	if (response[binding]) {
		message[binding] = response[binding];
	}

	return message;
}
