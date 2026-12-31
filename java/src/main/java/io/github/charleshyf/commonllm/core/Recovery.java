package io.github.charleshyf.commonllm.core;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Locale;

/**
 * 解析恢复时间并按错误证据选择操作，不执行重试或付费
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */
public record Recovery(String reason, String action, Long availableAt, boolean autoRetryAllowed) {
	private static final Map<String, String> CATEGORIES = Map.ofEntries(
		Map.entry("AUTH_FAILED", "relogin"),
		Map.entry("AUTH_MISSING", "relogin"),
		Map.entry("PERMISSION_DENIED", "contact_admin"),
		Map.entry("RATE_LIMITED", "retry_later"),
		Map.entry("QUOTA_EXCEEDED", "check_quota"),
		Map.entry("CONFIG_INVALID", "check_config"),
		Map.entry("MODEL_UNAVAILABLE", "choose_model"),
		Map.entry("CLI_NOT_FOUND", "install_cli"),
		Map.entry("CLI_VERSION_UNSUPPORTED", "update_cli"),
		Map.entry("TIMEOUT", "retry_later"),
		Map.entry("NETWORK_ERROR", "retry_later"),
		Map.entry("CANCELLED", "none")
	);

	private static final Map<String, String> CODES = Map.ofEntries(
		Map.entry("credit_balance_exhausted", "check_billing"),
		Map.entry("insufficient_balance", "check_billing"),
		Map.entry("billing_error", "check_billing"),
		Map.entry("organization_spend_limit_exceeded", "check_organization_budget"),
		Map.entry("organization_usage_limit_exceeded", "check_organization_budget"),
		Map.entry("project_spend_limit_exceeded", "check_project_budget"),
		Map.entry("api_key_spend_limit_exceeded", "check_key_budget"),
		Map.entry("context_length_exceeded", "reduce_input"),
		Map.entry("invalid_signature", "check_context"),
		Map.entry("content_filter", "change_input"),
		Map.entry("usage_limit_reached", "wait_for_reset"),
		Map.entry("five_hour", "wait_for_reset"),
		Map.entry("seven_day", "wait_for_reset"),
		Map.entry("seven_day_overage_included", "wait_for_reset"),
		Map.entry("seven_day_opus", "wait_for_reset"),
		Map.entry("seven_day_sonnet", "wait_for_reset")
	);

	public static Long retryAfter(String value) {
		if (value == null) {
			return null;
		}

		try {
			if (value.trim().matches("[0-9]+")) {
				return (long) Integer.parseInt(value.trim());
			}

			var time = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME);
			return Math.max(0L, time.toEpochSecond() - Instant.now().getEpochSecond());
		} catch (NumberFormatException | DateTimeParseException ignored) {
			return null;
		}
	}

	public static boolean isLoginError(String message) {
		for (String phrase : List.of("login expired", "not logged in", "authentication expired", "please run /login", "token expired", "session has expired", "please run codex login")) {
			if (message != null && message.toLowerCase(Locale.ROOT).contains(phrase)) {
				return true;
			}
		}

		return false;
	}

	public static Recovery from(ErrorInfo info, boolean hasOutput) {
		String reason = info.getLimit() == null ? info.getVendorCode() : info.getLimit();
		String category = info.getCategory().name();

		if (reason == null || reason.isBlank()) {
			reason = category.toLowerCase(Locale.ROOT);
		}

		String action = CODES.getOrDefault(reason.toLowerCase(Locale.ROOT), CATEGORIES.getOrDefault(category, "inspect"));

		if ("QUOTA_EXCEEDED".equals(category) && Integer.valueOf(402).equals(info.getStatusCode()) && "check_quota".equals(action)) {
			action = "check_billing";
		}

		boolean canRetry = !hasOutput && !info.getExecution().hasOutput && info.getExecution().usage == null && info.isRetriable() && info.getCategory() == ErrorCategory.RATE_LIMITED
			&& (info.getAvailableAt() == null || info.getAvailableAt() <= Instant.now().getEpochSecond() + 60);
		return new Recovery(reason, action, info.getAvailableAt(), canRetry);
	}
}
