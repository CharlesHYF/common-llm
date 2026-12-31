/**
 * 解析恢复时间并按错误证据选择操作，不执行重试或付费
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */

import type { ErrorInfo } from "./errors.js";

const CATEGORIES: ReadonlyMap<string, string> = new Map([
	["AUTH_FAILED", "relogin"],

	["AUTH_MISSING", "relogin"],

	["PERMISSION_DENIED", "contact_admin"],

	["RATE_LIMITED", "retry_later"],

	["QUOTA_EXCEEDED", "check_quota"],

	["CONFIG_INVALID", "check_config"],

	["MODEL_UNAVAILABLE", "choose_model"],

	["CLI_NOT_FOUND", "install_cli"],

	["CLI_VERSION_UNSUPPORTED", "update_cli"],

	["TIMEOUT", "retry_later"],

	["NETWORK_ERROR", "retry_later"],

	["CANCELLED", "none"],
]);

const CODES: ReadonlyMap<string, string> = new Map([
	["credit_balance_exhausted", "check_billing"],

	["insufficient_balance", "check_billing"],

	["billing_error", "check_billing"],

	["organization_spend_limit_exceeded", "check_organization_budget"],

	["organization_usage_limit_exceeded", "check_organization_budget"],

	["project_spend_limit_exceeded", "check_project_budget"],

	["api_key_spend_limit_exceeded", "check_key_budget"],

	["context_length_exceeded", "reduce_input"],

	["invalid_signature", "check_context"],

	["content_filter", "change_input"],

	["usage_limit_reached", "wait_for_reset"],

	["five_hour", "wait_for_reset"],

	["seven_day", "wait_for_reset"],

	["seven_day_overage_included", "wait_for_reset"],

	["seven_day_opus", "wait_for_reset"],

	["seven_day_sonnet", "wait_for_reset"],
]);

export interface Recovery {
	reason: string;
	action: string;
	availableAt: number | null;
	autoRetryAllowed: boolean;
}

export function retryAfter(value: string | null | undefined): number | null {
	if (!value) {
		return null;
	}

	if (/^\d+$/.test(value.trim())) {
		const seconds = Number(value);
		return seconds <= 2147483647 ? seconds : null;
	}

	if (!value.includes("GMT")) {
		return null;
	}

	const date = Date.parse(value);
	return Number.isFinite(date) ? Math.max(0, Math.floor(date / 1000) - Math.floor(Date.now() / 1000)) : null;
}

export function getRecovery(info: ErrorInfo, hasOutput = false): Recovery {
	const reason = info.limit || info.vendorCode || info.category.toLowerCase();
	let action = CODES.get(reason.toLowerCase()) ?? CATEGORIES.get(info.category) ?? "inspect";

	if (info.category === "QUOTA_EXCEEDED" && info.statusCode === 402 && action === "check_quota") {
		action = "check_billing";
	}

	return {
		reason,
		action,
		availableAt: info.availableAt ?? null,
		autoRetryAllowed: !hasOutput && !info.execution?.hasOutput && !info.execution?.usage && info.retriable && info.category === "RATE_LIMITED"
			&& (info.availableAt == null || info.availableAt <= Date.now() / 1000 + 60),
	};
}

export function isLoginError(message: string): boolean {
	return /login expired|not logged in|authentication expired|please run \/login|token expired|session has expired|please run codex login/i.test(message);
}
