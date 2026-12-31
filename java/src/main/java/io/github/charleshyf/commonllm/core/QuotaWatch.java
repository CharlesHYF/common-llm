package io.github.charleshyf.commonllm.core;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.charleshyf.commonllm.core.QuotaSnapshot.Availability;
import io.github.charleshyf.commonllm.core.QuotaSnapshot.QuotaWindow;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * 合并同一配置下的额度事件，按窗口和可用性去重
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */
public final class QuotaWatch {
	private final BooleanSupplier isCurrent;
	private QuotaSnapshot current;
	private Availability availability = new Availability("unknown", null);

	public QuotaWatch(String provider, BooleanSupplier isCurrent) {
		this.isCurrent = isCurrent;
		this.current = QuotaSnapshot.empty(provider, "cli", null);
	}

	public synchronized QuotaSnapshot snapshot() {
		if (!isCurrent.getAsBoolean()) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "额度查询配置已失效", current.provider());
		}

		return current;
	}

	private static Long reset(JsonNode row) {
		long value = row.path("resetsAt").asLong();

		if (value <= 0) {
			return null;
		}

		return value > 100_000_000_000L ? value / 1000 : value;
	}

	public synchronized List<String> observe(Map<String, ?> payload, String model) {
		snapshot();
		JsonNode values = JsonSupport.mapper().valueToTree(payload);

		if (values.has("params")) {
			values = values.path("params");
		}

		QuotaSnapshot candidate = current.provider().equals("codex") ? readCodex(values.path("rateLimits")) : readClaude(values);
		List<String> events = new ArrayList<>();
		Availability next = candidate.getAvailability(model);

		if (!candidate.equals(current)) {
			events.add("quota_updated");

			if (next.status().equals("blocked")) {
				events.add("quota_exhausted");
			} else if (next.status().equals("warning")) {
				events.add("quota_warning");
			}

			current = new QuotaSnapshot(candidate.provider(), "cli", candidate.status(), Instant.now().getEpochSecond(),
				candidate.windows(), candidate.balance(), candidate.balanceUnit(), candidate.overageStatus(), candidate.isUsingOverage(), null);
		}

		if (!next.equals(availability)) {
			events.add("availability_changed");
			availability = next;
		}

		return events;
	}

	private QuotaSnapshot readClaude(JsonNode payload) {
		JsonNode info = payload.has("rate_limit_info") ? payload.path("rate_limit_info") : payload;
		String overage = info.path("overageStatus").asText(current.overageStatus());
		Boolean using = current.isUsingOverage();

		if (info.path("isUsingOverage").isBoolean()) {
			using = info.path("isUsingOverage").asBoolean();
		}

		Map<String, QuotaWindow> windows = new LinkedHashMap<>();

		for (QuotaWindow window : current.windows()) {
			windows.put(window.name(), window);
		}

		for (String name : List.of("five_hour", "seven_day", "seven_day_opus", "seven_day_sonnet", "overage")) {
			JsonNode row = name.equals(info.path("rateLimitType").asText()) ? info : info.path("unifiedWindows").path(name);

			if (!row.isObject()) {
				continue;
			}

			if (name.equals("overage")) {
				overage = row.path("status").textValue();
				continue;
			}

			String state = switch (row.path("status").asText()) {
				case "allowed" -> "available";
				case "allowed_warning" -> "warning";
				case "rejected" -> "blocked";
				default -> "unknown";
			};
			Double used = row.path("utilization").isNumber() ? row.path("utilization").asDouble() * 100 : null;
			windows.put(name, new QuotaWindow(name, name.equals("five_hour") ? 300 : 10080, name.startsWith("seven_day_") ? name.substring(10) : "account", state, used, reset(row)));
		}

		String status = windows.isEmpty() && overage == null ? "unknown" : "known";
		return new QuotaSnapshot(current.provider(), "cli", status, current.observedAt(), List.copyOf(windows.values()), null, null, overage, using, null);
	}

	private QuotaSnapshot readCodex(JsonNode limits) {
		if (!limits.isObject()) {
			return current;
		}

		List<QuotaWindow> windows = new ArrayList<>();
		String balance = limits.path("credits").path("balance").asText(current.balance());

		for (String key : List.of("primary", "secondary")) {
			JsonNode row = limits.path(key);
			int minutes = row.path("windowDurationMins").asInt();

			if (minutes <= 0 || !row.path("usedPercent").isNumber()) {
				continue;
			}

			String name = switch (minutes) {
				case 300 -> "five_hour";
				case 10080 -> "seven_day";
				default -> key;
			};
			double used = row.path("usedPercent").asDouble();
			windows.add(new QuotaWindow(name, minutes, "account", used >= 100 ? "blocked" : "available", used, reset(row)));
		}

		return new QuotaSnapshot(current.provider(), "cli", windows.isEmpty() && balance == null ? "unknown" : "known",
			current.observedAt(), windows, balance, balance == null ? null : "credits", null, null, null);
	}
}
