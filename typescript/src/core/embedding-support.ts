/**
 * 提供各 Provider 共用的 EmbeddingRequest 校验、模型名解析与调用编排
 * 创建日期：2026-11-30
 * 修改日期：2026-11-30
 */

import { createError, isCommonLlmError } from "./errors.js";
import { createLinkedAbortController } from "./model-support.js";

import type { CommonLlmLogger } from "../observability/logger.js";
import type { CommonLlmError } from "./errors.js";
import type { EmbeddingRequest, EmbeddingResponse } from "./types.js";

export interface EmbeddingCallRun {
	provider: string;
	traceId: string;
	model: string | null;
	signal?: AbortSignal | undefined;
	logger: CommonLlmLogger;
	convertError: (error: unknown) => CommonLlmError;
	call: (signal: AbortSignal) => Promise<EmbeddingResponse>;
}

const EMBEDDING_TASK_TYPES: ReadonlySet<string> = new Set([
	"retrieval_query",

	"retrieval_document",

	"semantic_similarity",

	"classification",

	"clustering",
]);

/**
 * 校验与 Provider 无关的公共字段：inputs 非空且每条为非空字符串、dimensions 不小于 1、taskType 为五个契约值之一
 */
export function validateEmbeddingRequest(request: EmbeddingRequest, provider: string): void {
	const inputs: unknown = request.inputs;

	if (!Array.isArray(inputs) || inputs.length === 0) {
		throw createError("CONFIG_INVALID", "EmbeddingRequest.inputs 至少需要 1 条文本", {
			provider,
		});
	}

	for (const input of inputs) {
		if (typeof input !== "string" || input === "") {
			throw createError("CONFIG_INVALID", "EmbeddingRequest.inputs 的每条文本必须是非空字符串", {
				provider,
			});
		}
	}

	if (request.dimensions !== undefined && request.dimensions !== null && request.dimensions < 1) {
		throw createError("CONFIG_INVALID", "EmbeddingRequest.dimensions 必须大于等于 1", {
			provider,
		});
	}

	if (request.taskType !== undefined && request.taskType !== null && !EMBEDDING_TASK_TYPES.has(String(request.taskType))) {
		throw createError("CONFIG_INVALID", `不支持的 EmbeddingRequest.taskType：${String(request.taskType)}`, {
			provider,
		});
	}
}

/**
 * 取请求模型名，为 null 或空字符串时使用配置的 default_embedding_model
 */
export function resolveEmbeddingModel(request: EmbeddingRequest, defaultEmbeddingModel: string | undefined, provider: string): string {
	if (request.model) {
		return request.model;
	}

	if (!defaultEmbeddingModel) {
		throw createError("CONFIG_INVALID", "请求未指定 model，且配置中没有 default_embedding_model", {
			provider,
		});
	}

	return defaultEmbeddingModel;
}

/**
 * 创建向量数量或下标与 inputs 不符时的错误，不可重试
 */
export function buildEmbeddingMismatchError(provider: string, reason: string): CommonLlmError {
	return createError("PROVIDER_ERROR", `厂商返回的向量与 inputs 不符：${reason}`, {
		provider,
		retriable: false,
	});
}

/**
 * 执行一次 embedding 调用，统一处理取消、错误转换与调用日志
 */
export async function runEmbeddingCall(run: EmbeddingCallRun): Promise<EmbeddingResponse> {
	const controller = createLinkedAbortController(run.signal);
	const startedAt = Date.now();

	try {
		const response = await run.call(controller.signal);
		run.logger.info("embedding 调用完成", {
			provider: run.provider,
			model: response.model,
			durationMs: Date.now() - startedAt,
			traceId: run.traceId,
			embeddingCount: response.embeddings.length,
			usage: response.usage,
		});

		return response;
	} catch (caught) {
		let error: CommonLlmError;

		if (run.signal?.aborted === true) {
			error = createError("CANCELLED", "调用方取消了 embedding 请求", {
				provider: run.provider,
			});
		} else if (isCommonLlmError(caught)) {
			error = caught;
		} else {
			error = run.convertError(caught);
		}

		run.logger.warn("embedding 调用失败", {
			provider: run.provider,
			model: run.model,
			durationMs: Date.now() - startedAt,
			traceId: run.traceId,
			category: error.category,
		});
		throw error;
	} finally {
		controller.abort();
	}
}
