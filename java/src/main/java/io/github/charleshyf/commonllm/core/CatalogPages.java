package io.github.charleshyf.commonllm.core;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.charleshyf.commonllm.config.ProviderConfig;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * 读取厂商分页，过滤不可生成的模型并保留部分结果
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */
public final class CatalogPages {
	private static final int MAX_BYTES = 4 * 1024 * 1024;
	private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
		.followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build();

	private CatalogPages() {
	}

	public static ModelCatalog listApiModels(ProviderConfig config, String scope) {
		return listApiModels(config, scope, new CatalogOptions());
	}

	public static ModelCatalog listApiModels(ProviderConfig config, String scope, CatalogOptions options) {
		String kind = config.getType();
		String base = config.getBaseUrl();

		if (base == null) {
			base = switch (kind) {
				case "gemini" -> "https://generativelanguage.googleapis.com/v1beta";
				case "anthropic" -> "https://api.anthropic.com/v1";
				default -> "https://api.openai.com/v1";
			};
		}

		base = base.replaceAll("/+$", "");

		if (!"openai".equals(kind) && !base.endsWith("/v1") && !base.endsWith("/v1beta")) {
			base += "gemini".equals(kind) ? "/v1beta" : "/v1";
		}

		String endpoint = base + "/models";
		long deadline = System.nanoTime() + (long) (options.timeout(config.getTimeoutSeconds()) * 1e9);
		return read(config.getInstanceName(), kind, scope, config.getDefaultModel(), options, cursor -> requestPage(config, endpoint, cursor, deadline, options));
	}

	private static JsonNode requestPage(ProviderConfig config, String endpoint, String cursor, long deadline, CatalogOptions options) {
		Request.Builder request = new Request.Builder();
		String param = "after";

		switch (config.getType()) {
			case "anthropic" -> {
				request.header("x-api-key", config.getApiKey()).header("anthropic-version", "2023-06-01");
				param = "after_id";
			}
			case "gemini" -> {
				request.header("x-goog-api-key", config.getApiKey());
				param = "pageToken";
			}
			default -> request.header("Authorization", "Bearer " + config.getApiKey());
		}

		if (cursor != null) {
			endpoint += "?" + param + "=" + URLEncoder.encode(cursor, StandardCharsets.UTF_8);
		}

		if (options.limit() != null) {
			endpoint += (cursor == null ? "?" : "&") + ("gemini".equals(config.getType()) ? "pageSize=" : "limit=") + options.limit();
		}

		String provider = config.getInstanceName();
		var call = CLIENT.newCall(request.url(endpoint).build());
		call.timeout().deadlineNanoTime(deadline);

		try (Response response = call.execute()) {
			int maxBytes = options.maxResponseBytes() == null ? MAX_BYTES : options.maxResponseBytes();
			byte[] body = response.body() == null ? new byte[0] : response.body().byteStream().readNBytes(maxBytes + 1);

			if (response.code() != 200) {
				JsonNode failure = JsonSupport.mapper().createObjectNode();
				if (body.length <= maxBytes) {
					try {
						JsonNode payload = JsonSupport.mapper().readTree(body);
						if (payload != null) {
							failure = payload.has("error") ? payload.path("error") : payload;
						}
					} catch (IOException ignored) {
						// 无结构化错误时沿用状态码
					}
				}

				String code = failure.path("code").asText(failure.path("type").asText(failure.path("status").asText(null)));
				boolean isQuota = HttpErrorClassifier.isQuotaError(response.code(), failure) || (response.code() == 402 && "billing_error".equals(code));
				String requestId = response.header("x-request-id", response.header("request-id"));
				throw new CommonLlmException(HttpErrorClassifier.buildError(provider, response.code(), readIdentifier(code, config.getApiKey()), "模型目录请求失败", readIdentifier(requestId, config.getApiKey()), isQuota, false, null).withRetryAfter(response.headers("retry-after")));
			}

			if (body.length > maxBytes) {
				throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "模型目录超过上限", provider);
			}

			return JsonSupport.mapper().readTree(body);
		} catch (IOException exception) {
			throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "模型目录请求失败", provider);
		}
	}

	private static boolean hasInvalidDeclaration(JsonNode row) {
		JsonNode flags = row.path("capabilities");
		if (!flags.isMissingNode() && !flags.isObject()) {
			return true;
		}

		for (String key : List.of("tools", "reasoning", "vision", "file_input", "fast")) {
			if (row.has("supports_" + key) && !row.path("supports_" + key).isBoolean()) {
				return true;
			}

			JsonNode entry = flags.path(key);
			if (!entry.isMissingNode() && !entry.isBoolean() && !entry.path("supported").isBoolean()) {
				return true;
			}
		}

		if (row.has("reasoning_efforts")) {
			JsonNode levels = row.path("reasoning_efforts");
			if (!levels.isArray()) {
				return true;
			}

			for (JsonNode level : levels) {
				if (!level.isTextual() || level.asText().isBlank()) {
					return true;
				}
			}
		}

		return false;
	}

	public static ModelCatalog read(String provider, String kind, String scope, String current, CatalogOptions options, Function<String, JsonNode> read) {
		boolean isCodex = "codex".equals(kind);
		boolean isGemini = "gemini".equals(kind);
		String cursor = options.cursor();
		Set<String> seen = new HashSet<>();
		if (cursor != null) {
			seen.add(cursor);
		}
		List<String> warnings = new ArrayList<>();
		int discardedRows = 0;
		Map<String, ModelInfo> models = new LinkedHashMap<>();

		for (int count = 1; ; count++) {
			JsonNode page;
			JsonNode rows;

			try {
				page = read.apply(cursor);
				rows = JsonSupport.fieldOrNull(page, isGemini ? "models" : "data");

				if (rows == null || !rows.isArray()) {
					throw CommonLlmException.of(isCodex ? ErrorCategory.CLI_PROTOCOL_ERROR : ErrorCategory.PROVIDER_ERROR, "无效的模型目录响应", provider);
				}
			} catch (CommonLlmException failure) {
				if (count == 1 || failure.getCategory() == ErrorCategory.CANCELLED) {
					throw failure;
				}

				warnings.add("page_failed");
				break;
			}

			for (JsonNode row : rows) {
				if ((row.path("hidden").asBoolean(false) && !options.includeHidden()) || "retired".equals(text(row, "lifecycle"))) {
					continue;
				}

				ModelInfo model = model(row, kind);

				if (model == null) {
					discardedRows++;
					continue;
				}

				if (!isCodex && hasInvalidDeclaration(row) && !warnings.contains("invalid_capabilities")) {
					warnings.add("invalid_capabilities");
				}

				List<String> methods = model.methods();

				if (!methods.isEmpty() && !methods.contains("generateContent") && !methods.contains("streamGenerateContent")) {
					continue;
				}

				ModelInfo previous = models.get(model.id());
				models.put(model.id(), previous == null ? model : mergeDeclarations(previous, model, kind));
			}

			cursor = null;
			String field = isGemini ? "nextPageToken" : "nextCursor";
			String next = text(page, isGemini || isCodex ? field : "last_id");

			if (isGemini || isCodex) {
				if (!page.hasNonNull(field) || "".equals(page.path(field).textValue())) {
					break;
				}
			} else if (!page.path("has_more").asBoolean()) {
				break;
			}

			if (next == null) {
				warnings.add("missing_cursor");
			} else if (seen.contains(next)) {
				warnings.add("repeated_cursor");
			} else if (count >= options.maxPages()) {
				cursor = next;
				warnings.add("page_limit");
			} else {
				seen.add(next);
				cursor = next;
				continue;
			}

			break;
		}

		return new ModelCatalog(provider, isCodex ? "cli" : "api", isCodex ? "model/list" : "models", scope,
			warnings.isEmpty() ? "complete" : "partial", new ArrayList<>(models.values()), current, null, null, cursor, warnings, null, null, discardedRows);
	}

	private static String readIdentifier(String value, String key) {
		if (value == null || !value.matches("[A-Za-z0-9._:-]{1,128}") || (key != null && !key.isEmpty() && value.contains(key))) {
			return null;
		}

		return value;
	}

	private static String text(JsonNode row, String key) {
		String value = row.path(key).textValue();
		return value == null || value.isBlank() ? null : value.trim();
	}

	private static Long limit(JsonNode row, String first, String second) {
		JsonNode value = row.path(first).isIntegralNumber() ? row.path(first) : row.path(second);
		return value.isIntegralNumber() && value.asLong() > 0 ? value.asLong() : null;
	}

	public static Long readContextWindow(JsonNode row) {
		long percent = 100;
		for (String key : List.of("effective_context_window_percent", "effectiveContextWindowPercent")) {
			if (row.has(key)) {
				JsonNode value = row.get(key);
				if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() <= 0 || value.longValue() > 100) {
					return null;
				}

				percent = value.longValue();
				break;
			}
		}

		for (String key : List.of("context_window", "contextWindow", "contextWindowTokens", "max_context_window")) {
			if (row.has(key)) {
				JsonNode value = row.get(key);
				if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() <= 0 || value.longValue() > 9007199254740991L) {
					return null;
				}

				long tokens = value.longValue() * percent / 100;
				return tokens > 0 ? tokens : null;
			}
		}

		return null;
	}

	private static List<String> intersect(List<String> first, List<String> second) {
		if (first == null || second == null) {
			return first == null ? second : first;
		}

		List<String> result = new ArrayList<>(first);
		result.retainAll(second);
		List<String> order = List.of("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra", "persistent");
		result.sort((left, right) -> {
			int comparison = Integer.compare(order.contains(left) ? order.indexOf(left) : order.size(), order.contains(right) ? order.indexOf(right) : order.size());
			return comparison == 0 ? left.compareTo(right) : comparison;
		});
		return result;
	}

	private static Long minimum(Long first, Long second) {
		if (first == null || second == null) {
			return first == null ? second : first;
		}

		return Math.min(first, second);
	}

	public static ModelInfo mergeClaudeLimits(ModelInfo first, ModelInfo second) {
		Boolean fast = first.supportsFastMode();
		if (fast == null || Boolean.FALSE.equals(second.supportsFastMode())) {
			fast = second.supportsFastMode();
		}

		Boolean auto = first.supportsAutoMode();
		if (auto == null || Boolean.FALSE.equals(second.supportsAutoMode())) {
			auto = second.supportsAutoMode();
		}

		return new ModelInfo(first.id(), first.displayName(), first.description(), first.aliases(), first.isDefault(),
			intersect(first.declaredEfforts(), second.declaredEfforts()), fast, auto)
			.withContextWindow(minimum(first.contextWindowTokens(), second.contextWindowTokens()));
	}

	private static ModelInfo mergeDeclarations(ModelInfo first, ModelInfo second, String kind) {
		Map<String, Boolean> flags = new LinkedHashMap<>(first.capabilities());
		for (var entry : second.capabilities().entrySet()) {
			flags.put(entry.getKey(), entry.getValue() && flags.getOrDefault(entry.getKey(), true));
		}

		List<String> levels = intersect(first.declaredEfforts(), second.declaredEfforts());
		String preferred = first.defaultEffort();
		if (preferred != null && (!preferred.equals(second.defaultEffort()) || levels != null && !levels.contains(preferred))) {
			preferred = null;
		}

		Boolean fast = first.supportsFastMode();
		List<String> tiers = first.serviceTiers();
		if (fast == null) {
			fast = second.supportsFastMode();
			tiers = second.serviceTiers();
		} else if (second.supportsFastMode() != null) {
			if (tiers.isEmpty() && fast) {
				tiers = second.serviceTiers();
			} else if (!second.serviceTiers().isEmpty() || !second.supportsFastMode()) {
				tiers = intersect(tiers, second.serviceTiers());
			}

			boolean hasFastTier = tiers.isEmpty() && second.serviceTiers().isEmpty() || tiers.contains("fast") || tiers.contains("priority");
			fast = fast && second.supportsFastMode() && hasFastTier;
		}

		if (Boolean.FALSE.equals(fast) && flags.containsKey("fast")) {
			flags.put("fast", false);
		}

		return new ModelInfo(first.id(), first.displayName(), first.description(), first.aliases(), first.isDefault(), levels, fast, first.supportsAutoMode(),
			preferred, first.effortDescriptions(), first.methods(), tiers, minimum(first.maxInputTokens(), second.maxInputTokens()),
			minimum(first.maxOutputTokens(), second.maxOutputTokens()), ModelInfo.select(levels, kind), first.lifecycle(), first.version(), flags,
			null, null, null, null, null, null, null, null, minimum(first.contextWindowTokens(), second.contextWindowTokens()));
	}

	private static ModelInfo model(JsonNode row, String kind) {
		String id = text(row, "id");
		List<String> methods = new ArrayList<>();

		if ("gemini".equals(kind)) {
			id = row.path("name").asText("").replaceFirst("^models/", "");

			for (JsonNode method : row.path("supportedGenerationMethods")) {
				if (method.isTextual()) {
					methods.add(method.asText());
				}
			}
		} else if ("codex".equals(kind) && text(row, "model") != null) {
			id = text(row, "model");
		}

		String field = "id";
		if ("gemini".equals(kind)) {
			field = "name";
		} else if ("codex".equals(kind) && text(row, "model") != null) {
			field = "model";
		}

		String identity = row.path(field).textValue();
		if (id == null || id.isBlank() || identity == null || !identity.equals(identity.strip()) || !id.equals(id.strip()) || identity.matches("(?s).*[\\p{Cc}\\p{Cf}].*")) {
			return null;
		}

		String label = text(row, "displayName");

		if (label == null) {
			label = text(row, "display_name");
		}

		List<String> tiers = new ArrayList<>();
		Boolean fast = null;

		if (row.path("serviceTiers").isArray()) {
			for (JsonNode tier : row.path("serviceTiers")) {
				String name = tier.isTextual() ? tier.asText() : text(tier, "id");

				if (name != null && !tiers.contains(name)) {
					tiers.add(name);
				}
			}

			fast = tiers.contains("fast") || tiers.contains("priority");
		}

		Map<String, String> descriptions = new LinkedHashMap<>();
		List<String> levels = null;

		if (row.path("supportedReasoningEfforts").isArray()) {
			levels = new ArrayList<>();

			for (JsonNode choice : row.path("supportedReasoningEfforts")) {
				String level = choice.isTextual() ? choice.asText().trim() : text(choice, "reasoningEffort");

				if (level == null || level.isBlank()) {
					levels = null;
					break;
				}

				if (!levels.contains(level)) {
					levels.add(level);
				}

				if (text(choice, "description") != null) {
					descriptions.put(level, text(choice, "description"));
				}
			}
		}

		Map<String, Boolean> capabilities = new LinkedHashMap<>();
		JsonNode features = row.path("capabilities");
		var names = features.fieldNames();
		while (names.hasNext()) {
			String name = names.next();
			JsonNode supported = features.path(name).path("supported");
			if (supported.isBoolean()) {
				capabilities.put(name, supported.asBoolean());
			}
		}

		if ("codex".equals(kind) && row.path("inputModalities").isArray()) {
			boolean hasImage = false;
			for (JsonNode modality : row.path("inputModalities")) {
				if ("image".equals(modality.asText())) {
					hasImage = true;
				}
			}

			capabilities.put("vision", hasImage && capabilities.getOrDefault("vision", true));
		}

		if (!methods.isEmpty()) {
			capabilities.put("embeddings", methods.contains("embedContent") || methods.contains("batchEmbedContents"));
		}

		JsonNode effort = features.path("effort");
		if ("anthropic".equals(kind) && effort.isObject()) {
			if (Boolean.FALSE.equals(capabilities.get("effort"))) {
				levels = List.of();
			} else {
				for (String name : List.of("low", "medium", "high", "xhigh", "max")) {
					JsonNode supported = effort.path(name).path("supported");
					if (supported.isBoolean()) {
						if (levels == null) {
							levels = new ArrayList<>();
						}
						if (supported.asBoolean() && !levels.contains(name)) {
							levels.add(name);
						}
					}
				}
			}
		}

		for (String key : List.of("tools", "reasoning", "vision", "file_input", "fast")) {
			for (JsonNode flag : List.of(features.path(key), row.path("supports_" + key))) {
				if (flag.isBoolean()) {
					capabilities.put(key, flag.booleanValue() && capabilities.getOrDefault(key, true));
				}
			}
		}

		for (String key : List.of("supportsFastMode", "supports_fast_mode")) {
			if (row.path(key).isBoolean()) {
				capabilities.put("fast", row.get(key).booleanValue() && capabilities.getOrDefault("fast", true));
			}
		}

		if (capabilities.containsKey("fast")) {
			fast = capabilities.get("fast") && !Boolean.FALSE.equals(fast);
			capabilities.put("fast", fast);
		}

		if (row.path("reasoning_efforts").isArray()) {
			List<String> alternate = new ArrayList<>();
			for (JsonNode level : row.path("reasoning_efforts")) {
				if (level.isTextual() && !level.asText().isBlank() && !alternate.contains(level.asText().strip())) {
					alternate.add(level.asText().strip());
				}
			}

			levels = intersect(levels, alternate);
		}

		if (Boolean.FALSE.equals(capabilities.get("reasoning"))) {
			levels = List.of();
		}

		return new ModelInfo(id, label == null ? id : label, text(row, "description"), List.of(), row.path("isDefault").asBoolean(),
			levels, fast, null, text(row, "defaultReasoningEffort"), descriptions, methods, tiers, limit(row, "inputTokenLimit", "max_input_tokens"),
			limit(row, "outputTokenLimit", "max_tokens"), ModelInfo.select(levels, kind), text(row, "lifecycle"), text(row, "version"), capabilities, null, null, null, null, null, null, null, null, readContextWindow(row));
	}
}
