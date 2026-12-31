/**
 * 定义统一错误分类、ErrorInfo 结构与 CommonLlmError 异常
 * 创建日期：2026-11-16
 * 修改日期：2026-12-31
 */

import { inspect } from "node:util";

import { readString } from "./json.js";
import { retryAfter } from "./recovery.js";
import { redactText } from "./redaction.js";

import type { AgentUsage, Usage } from "./types.js";

export interface ExecutionInfo {
	dispatch: "not_sent" | "sent" | "unknown";
	failureConfirmed: boolean | null;
	usage?: Usage | AgentUsage | null;
	vendorFinishReason?: string | null;
	truncated?: boolean;
	filtered?: boolean;
	requestedServiceTier?: string | null;
	effectiveServiceTier?: string | null;
	effectiveFast?: boolean | null;
	hasOutput?: boolean;
}

export function recordExecution(target: object, execution: ExecutionInfo): void {
	if (!Object.hasOwn(execution, "toJSON")) {
		Object.defineProperty(execution, "toJSON", {
			value: () => {
				const result = { ...execution };
				if (execution.usage) {
					result.usage = {
						...execution.usage,
						cacheWriteTokens: execution.usage.cacheWriteTokens ?? null,
					};
				}

				return result;
			},
		});
	}

	Object.defineProperty(target, "execution", {
		value: execution,
		configurable: true,
	});
}

export function recordTier(execution: ExecutionInfo, value: unknown): void {
	if (typeof value === "string" && ["fast", "priority", "standard", "default", "auto", "flex", "scale"].includes(value)) {
		execution.effectiveServiceTier = value;
		if (!["auto", "scale"].includes(value)) {
			execution.effectiveFast = value === "fast" || value === "priority";
		}
	}
}

export type ErrorCategory =
	| "CONFIG_INVALID"
	| "AUTH_MISSING"
	| "AUTH_FAILED"
	| "PERMISSION_DENIED"
	| "MODEL_UNAVAILABLE"
	| "RATE_LIMITED"
	| "QUOTA_EXCEEDED"
	| "TIMEOUT"
	| "CANCELLED"
	| "NETWORK_ERROR"
	| "PROVIDER_ERROR"
	| "SDK_UNSUPPORTED_FEATURE"
	| "CLI_NOT_FOUND"
	| "CLI_VERSION_UNSUPPORTED"
	| "CLI_PROCESS_FAILED"
	| "CLI_PROTOCOL_ERROR"
	| "AGENT_APPROVAL_REQUIRED"
	| "SANDBOX_DENIED"
	| "INTERNAL_ERROR";

export interface ErrorInfo {
	execution?: ExecutionInfo;
	availableAt?: number;
	limit?: string;
	category: ErrorCategory;
	message: string;
	provider: string | null;
	retriable: boolean;
	requestId: string | null;
	vendorCode: string | null;
	statusCode: number | null;
	cause: string | null;
}

export interface ErrorOptions {
	retryHeader?: string | null;
	provider?: string | null;
	retriable?: boolean;
	requestId?: string | null;
	vendorCode?: string | null;
	statusCode?: number | null;
	cause?: unknown;
	secrets?: readonly (string | null | undefined)[];
}

export interface HttpErrorClassification {
	category: ErrorCategory;
	retriable: boolean;
}

export const ERROR_CATEGORIES: readonly ErrorCategory[] = [
	"CONFIG_INVALID",

	"AUTH_MISSING",

	"AUTH_FAILED",

	"PERMISSION_DENIED",

	"MODEL_UNAVAILABLE",

	"RATE_LIMITED",

	"QUOTA_EXCEEDED",

	"TIMEOUT",

	"CANCELLED",

	"NETWORK_ERROR",

	"PROVIDER_ERROR",

	"SDK_UNSUPPORTED_FEATURE",

	"CLI_NOT_FOUND",

	"CLI_VERSION_UNSUPPORTED",

	"CLI_PROCESS_FAILED",

	"CLI_PROTOCOL_ERROR",

	"AGENT_APPROVAL_REQUIRED",

	"SANDBOX_DENIED",

	"INTERNAL_ERROR",
];

const RETRIABLE_CATEGORIES: ReadonlySet<ErrorCategory> = new Set<ErrorCategory>([
	"RATE_LIMITED",

	"TIMEOUT",

	"NETWORK_ERROR",
]);

export class CommonLlmError extends Error {
	readonly info: ErrorInfo;

	constructor(info: ErrorInfo) {
		super(info.message);
		this.name = "CommonLlmError";
		this.info = info;
		if (!info.execution) {
			const isLocal = ["CONFIG_INVALID", "AUTH_MISSING", "CLI_NOT_FOUND", "CLI_VERSION_UNSUPPORTED", "SDK_UNSUPPORTED_FEATURE"].includes(info.category);
			const execution: ExecutionInfo = {
				dispatch: isLocal ? "not_sent" : "unknown",
				failureConfirmed: isLocal ? true : null,
			};

			if (info.statusCode) {
				execution.dispatch = "sent";
				execution.failureConfirmed = true;
			}

			recordExecution(info, execution);
		}
	}

	get category(): ErrorCategory {
		return this.info.category;
	}

	get retriable(): boolean {
		return this.info.retriable;
	}

	toJSON(): ErrorInfo {
		return {
			...this.info,
		};
	}

	[inspect.custom](): string {
		return `CommonLlmError ${JSON.stringify(this.info)}`;
	}
}

/**
 * 按分类创建 CommonLlmError，消息与底层原因都会做密钥脱敏
 */
export function createError(category: ErrorCategory, message: string, options: ErrorOptions = {}): CommonLlmError {
	const secrets = options.secrets ?? [];
	let retriable = RETRIABLE_CATEGORIES.has(category);

	if (options.retriable !== undefined) {
		retriable = options.retriable;
	}

	const delay = category === "RATE_LIMITED" ? retryAfter(options.retryHeader) : null;
	return new CommonLlmError({
		...(delay !== null ? { availableAt: Math.floor(Date.now() / 1000) + delay } : {}),
		category,
		message: redactText(message, secrets),
		provider: options.provider ?? null,
		retriable,
		requestId: options.requestId ? redactText(options.requestId, secrets) : null,
		vendorCode: options.vendorCode ? redactText(options.vendorCode, secrets) : null,
		statusCode: options.statusCode ?? null,
		cause: describeCause(options.cause, secrets),
	});
}

export function isCommonLlmError(value: unknown): value is CommonLlmError {
	return value instanceof CommonLlmError;
}

/**
 * 把底层异常转为脱敏后的 "类型: 消息" 文本
 */
export function describeCause(cause: unknown, secrets: readonly (string | null | undefined)[] = []): string | null {
	if (cause === undefined || cause === null) {
		return null;
	}

	if (cause instanceof Error) {
		return redactText(`${cause.name}: ${cause.message}`, secrets);
	}

	return redactText(String(cause), secrets);
}

/**
 * 按 HTTP 状态码与厂商错误码判定统一分类，规则见 api-contract 5.2
 */
export function classifyHttpStatus(statusCode: number, isQuotaExceeded: boolean, isAuthFailure: boolean): HttpErrorClassification {
	if (statusCode === 401 || isAuthFailure) {
		return {
			category: "AUTH_FAILED",
			retriable: false,
		};
	}

	if (statusCode === 403) {
		return {
			category: "PERMISSION_DENIED",
			retriable: false,
		};
	}

	if (statusCode === 404) {
		return {
			category: "MODEL_UNAVAILABLE",
			retriable: false,
		};
	}

	if (statusCode === 408) {
		return {
			category: "TIMEOUT",
			retriable: true,
		};
	}

	if ((statusCode === 402 || statusCode === 429) && isQuotaExceeded) {
		return {
			category: "QUOTA_EXCEEDED",
			retriable: false,
		};
	}

	if (statusCode === 429) {
		return {
			category: "RATE_LIMITED",
			retriable: true,
		};
	}

	if (statusCode >= 500) {
		return {
			category: "PROVIDER_ERROR",
			retriable: true,
		};
	}

	return {
		category: "PROVIDER_ERROR",
		retriable: false,
	};
}

const QUOTA_CODES = new Set([
	"insufficient_quota",
	"insufficient_balance",
	"credit_balance_exhausted",
	"organization_spend_limit_exceeded",
	"organization_usage_limit_exceeded",
	"project_spend_limit_exceeded",
	"api_key_spend_limit_exceeded",
]);

/**
 * 核对结构化额度错误，兼容服务仅在 HTTP 402 时匹配余额不足的固定文案
 */
export function isQuotaError(status: number, body: unknown): boolean {
	for (const key of ["code", "type"]) {
		const value = readString(body, key);

		if (value && QUOTA_CODES.has(value)) {
			return true;
		}
	}

	if (status === 402) {
		for (const key of ["code", "type", "message"]) {
			if (readString(body, key)?.trim().toLowerCase() === "insufficient balance") {
				return true;
			}
		}
	}

	return false;
}
