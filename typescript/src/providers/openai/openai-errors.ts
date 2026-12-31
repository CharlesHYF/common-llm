/**
 * 把 OpenAI SDK 抛出的异常转换为统一错误分类
 * 创建日期：2026-11-16
 * 修改日期：2026-12-31
 */

import {
	APIConnectionError,
	APIConnectionTimeoutError,
	APIError,
	APIUserAbortError,
} from "openai";

import { retryAfter } from "../../core/recovery.js";
import { classifyHttpStatus, createError, isQuotaError } from "../../core/errors.js";
import { isRecord, readString } from "../../core/json.js";

import type { CommonLlmError } from "../../core/errors.js";

/**
 * 在 SDK 决定是否重试前核对错误体，保留原始响应供异常映射使用
 */
export const fetchOpenAi: typeof fetch = async (input, init) => {
	const response = await fetch(input, init);

	if (response.status !== 402 && response.status !== 429) {
		return response;
	}

	const delay = retryAfter(response.headers.get("retry-after"));
	let payload: unknown;

	try {
		payload = await response.clone().json();
	} catch {
		// 纯文本或空响应仍需遵守服务端的等待时间
		payload = null;
	}

	const body = isRecord(payload) && isRecord(payload.error) ? payload.error : payload;

	if (!isQuotaError(response.status, body) && delay === null) {
		return response;
	}

	const headers = new Headers(response.headers);
	if (delay !== null) {
		headers.set("retry-after", String(delay));
	}

	if (isQuotaError(response.status, body) || (delay !== null && delay > 60)) {
		headers.set("x-should-retry", "false");
	}

	return new Response(response.body, {
		status: response.status,
		statusText: response.statusText,
		headers,
	});
};

/**
 * 按 SDK 异常类型与 HTTP 状态码映射错误，vendorCode 取 error.code，为空时取 error.type
 */
export function convertOpenAiError(error: unknown, provider: string, secrets: readonly (string | undefined)[]): CommonLlmError {
	if (error instanceof APIUserAbortError) {
		return createError("CANCELLED", "请求已被取消", {
			provider,
			cause: error,
			secrets,
		});
	}

	if (error instanceof APIConnectionTimeoutError) {
		return createError("TIMEOUT", "请求超时", {
			provider,
			cause: error,
			secrets,
		});
	}

	if (error instanceof APIConnectionError) {
		return createError("NETWORK_ERROR", "连接 OpenAI 服务失败", {
			provider,
			cause: error,
			secrets,
		});
	}

	if (error instanceof APIError && typeof error.status === "number") {
		const vendorCode = error.code ?? error.type ?? readString(error.error, "code") ?? readString(error.error, "type");
		const classification = classifyHttpStatus(error.status, isQuotaError(error.status, error.error ?? error), false);

		return createError(classification.category, error.message, {
			provider,
			retriable: classification.retriable,
			requestId: error.requestID ?? null,
			vendorCode: vendorCode ?? null,
			statusCode: error.status,
			retryHeader: error.headers?.get("retry-after"),
			cause: error,
			secrets,
		});
	}

	return createError("PROVIDER_ERROR", "OpenAI SDK 调用失败", {
		provider,
		cause: error,
		secrets,
	});
}
