package io.github.charleshyf.commonllm.core;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 记录可验证的额度证据并按模型族和重置时间计算可用性
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */
public record QuotaSnapshot(String provider, String sourceType, String status, long observedAt, List<QuotaWindow> windows,
	String balance, String balanceUnit, String overageStatus, Boolean isUsingOverage, String error, Boolean unlimited) {

	public QuotaSnapshot(String provider, String sourceType, String status, long observedAt, List<QuotaWindow> windows,
		String balance, String balanceUnit, String overageStatus, Boolean isUsingOverage, String error) {
		this(provider, sourceType, status, observedAt, windows, balance, balanceUnit, overageStatus, isUsingOverage, error, null);
	}

	public record QuotaWindow(String name, int minutes, String scope, String status, Double usedPercent, Long resetAt, String limitId) {
		public QuotaWindow(String name, int minutes, String scope, String status, Double usedPercent, Long resetAt) {
			this(name, minutes, scope, status, usedPercent, resetAt, null);
		}
	}

	public record Availability(String status, Long availableAt) {
	}

	public QuotaSnapshot {
		windows = List.copyOf(windows);
	}

	public static QuotaSnapshot empty(String provider, String sourceType, String error) {
		return new QuotaSnapshot(provider, sourceType, error == null ? "unknown" : "unavailable",
			Instant.now().getEpochSecond(), List.of(), null, null, null, null, error);
	}

	public Availability getAvailability(String model) {
		String state = "unknown";
		Long reset = null;
		long now = Instant.now().getEpochSecond();
		List<String> families = Arrays.asList((model == null ? "" : model.toLowerCase(Locale.ROOT)).split("[.-]"));

		for (QuotaWindow window : windows) {
			if (window.scope.startsWith("model:")) {
				if (!window.scope.substring(6).equals(model)) {
					continue;
				}
			} else if (!window.scope.equals("account") && !families.contains(window.scope)) {
				continue;
			}

			if (window.resetAt != null && window.resetAt <= now) {
				continue;
			}

			if (window.status.equals("blocked")) {
				if (!state.equals("blocked")) {
					reset = window.resetAt;
				} else if (reset == null || window.resetAt == null) {
					reset = null;
				} else {
					reset = Math.max(reset, window.resetAt);
				}

				state = "blocked";
			} else if (!state.equals("blocked") && window.status.equals("warning")) {
				state = "warning";
			} else if (state.equals("unknown") && window.status.equals("available")) {
				state = "available";
			}
		}

		return new Availability(state, reset);
	}
}
