package io.github.charleshyf.commonllm.core;

import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;

/**
 * 具体模型及其别名和能力，未声明档位为 null，明确不支持为空列表
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */
public record ModelInfo(
	String id,
	String displayName,
	String description,
	List<String> aliases,
	boolean isDefault,
	List<String> declaredEfforts,
	Boolean supportsFastMode,
	Boolean supportsAutoMode,
	String defaultEffort,
	Map<String, String> effortDescriptions,
	List<String> methods,
	List<String> serviceTiers,
	Long maxInputTokens,
	Long maxOutputTokens,
	List<String> selectableEfforts,
	String lifecycle,
	String version,
	Map<String, Boolean> capabilities,
	String provider,
	String sourceType,
	String source,
	String requestedModel,
	String resolvedId,
	Boolean isPinned,
	@com.fasterxml.jackson.annotation.JsonIgnore ModelOrigin origin,
	@com.fasterxml.jackson.annotation.JsonIgnore List<String> allowedEfforts,
	@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Long contextWindowTokens
) {
	public ModelInfo(
		String id,
		String displayName,
		String description,
		List<String> aliases,
		boolean isDefault,
		List<String> declaredEfforts,
		Boolean supportsFastMode,
		Boolean supportsAutoMode,
		String defaultEffort,
		Map<String, String> effortDescriptions,
		List<String> methods,
		List<String> serviceTiers,
		Long maxInputTokens,
		Long maxOutputTokens,
		List<String> selectableEfforts,
		String lifecycle,
		String version,
		Map<String, Boolean> capabilities,
		String provider,
		String sourceType,
		String source,
		String requestedModel,
		String resolvedId,
		Boolean isPinned,
		ModelOrigin origin,
		List<String> allowedEfforts
	) {
		this(id, displayName, description, aliases, isDefault, declaredEfforts, supportsFastMode, supportsAutoMode, defaultEffort, effortDescriptions, methods, serviceTiers, maxInputTokens, maxOutputTokens, selectableEfforts, lifecycle, version, capabilities, provider, sourceType, source, requestedModel, resolvedId, isPinned, origin, allowedEfforts, null);
	}

	public ModelInfo withContextWindow(Long tokens) {
		return new ModelInfo(id, displayName, description, aliases, isDefault, declaredEfforts, supportsFastMode, supportsAutoMode, defaultEffort, effortDescriptions, methods, serviceTiers, maxInputTokens, maxOutputTokens, selectableEfforts, lifecycle, version, capabilities, provider, sourceType, source, requestedModel, resolvedId, isPinned, origin, allowedEfforts, tokens);
	}

	public ModelInfo(String id, String displayName, String description, List<String> aliases, boolean isDefault, List<String> declaredEfforts, Boolean supportsFastMode, Boolean supportsAutoMode, String defaultEffort, Map<String, String> effortDescriptions, List<String> methods, List<String> serviceTiers, Long maxInputTokens, Long maxOutputTokens, List<String> selectableEfforts) {
		this(id, displayName, description, aliases, isDefault, declaredEfforts, supportsFastMode, supportsAutoMode, defaultEffort, effortDescriptions, methods, serviceTiers, maxInputTokens, maxOutputTokens, selectableEfforts, null, null, Map.of(), null, null, null, null, null, null, null, null);
	}

	ModelInfo withSource(String provider, String sourceType, String source, String requested, ModelOrigin binding) {
		Boolean pinned = null;
		if (!id.equals(requested)) {
			pinned = false;
		} else if ("list_models".equals(source) && !aliases.isEmpty()) {
			pinned = true;
		}

		return new ModelInfo(id, displayName, description, aliases, isDefault, declaredEfforts, supportsFastMode, supportsAutoMode, defaultEffort, effortDescriptions, methods, serviceTiers, maxInputTokens, maxOutputTokens, selectableEfforts, lifecycle, version, capabilities, provider, sourceType, source, requested, id, pinned, binding, allowedEfforts, contextWindowTokens);
	}

	public ModelInfo(String id, String displayName, String description, List<String> aliases, boolean isDefault, List<String> declaredEfforts, Boolean supportsFastMode, Boolean supportsAutoMode) {
		this(id, displayName, description, aliases, isDefault, declaredEfforts, supportsFastMode, supportsAutoMode, null, Map.of(), List.of(), List.of(), null, null, select(declaredEfforts, "claude_code"));
	}

	static List<String> select(List<String> levels, String kind) {
		if (levels == null) {
			return null;
		}

		Set<String> allowed = switch (kind) {
			case "codex" -> Set.of("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra", "persistent");
			case "anthropic" -> Set.of("none", "low", "medium", "high", "xhigh", "max");
			case "openai" -> Set.of("none", "minimal", "low", "medium", "high", "xhigh", "max");
			case "claude_code" -> Set.of("low", "medium", "high", "xhigh", "max");
			default -> Set.of("none", "minimal", "low", "medium", "high");
		};
		List<String> result = new ArrayList<>();

		for (String level : levels) {
			if (allowed.contains(level)) {
				result.add(level);
			}
		}

		return List.copyOf(result);
	}

	public ModelInfo restrictEfforts(List<String> allowed) {
		if (allowed == null) {
			return this;
		}

		List<String> levels = new ArrayList<>();

		for (String level : selectableEfforts == null ? List.<String>of() : selectableEfforts) {
			if (allowed.contains(level)) {
				levels.add(level);
			}
		}

		return new ModelInfo(id, displayName, description, aliases, isDefault, declaredEfforts, supportsFastMode, supportsAutoMode,
			defaultEffort, effortDescriptions, methods, serviceTiers, maxInputTokens, maxOutputTokens, selectableEfforts == null ? null : levels, lifecycle, version, capabilities, provider, sourceType, source, requestedModel, resolvedId, isPinned, origin, List.copyOf(allowed), contextWindowTokens);
	}

	boolean isFastDisabled() {
		return Boolean.FALSE.equals(supportsFastMode) || Boolean.FALSE.equals(capabilities.get("fast"));
	}

	public void validateNativeTier(Map<String, Object> options, String instance) {
		for (Object values : java.util.Arrays.asList(options, options.get("turn"), options.get("config"), options.get("settings"), options.get("extra_args"))) {
			if (!(values instanceof Map<?, ?> entries)) {
				continue;
			}

			for (String key : List.of("service_tier", "serviceTier", "serviceTierForTurn", "fastMode", "fast_mode", "speed")) {
				Object value = entries.get(key);
				boolean isTier = "fast".equals(value) || "priority".equals(value);
				if ((isTier || Boolean.TRUE.equals(value) || "true".equals(value)) && (isFastDisabled() || (isTier && !serviceTiers.isEmpty() && !serviceTiers.contains(value)))) {
					throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "模型不支持原生快速参数", instance);
				}
			}
		}
	}

	public void validateSelection(String instance, String kind, String name, Reasoning reasoning, Object client) {
		if ((provider != null && !provider.equals(instance)) || (sourceType != null && !sourceType.equals(kind))
			|| (source != null && origin == null) || (origin != null && !origin.matches(client))) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "模型能力来源或配置已失效", instance);
		}

		if (name == null || (!id.equals(name) && !aliases.contains(name) && !("default".equals(name) && isDefault))) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "目录模型与请求不一致", instance);
		}

		if (reasoning != null && reasoning.getEffort() != null) {
			for (List<String> levels : java.util.Arrays.asList(declaredEfforts, selectableEfforts, allowedEfforts)) {
				if (levels != null && !levels.contains(reasoning.getEffort().getValue())) {
					throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "模型不支持请求的思考档位", instance);
				}
			}
		}
	}

	public ModelInfo {
		capabilities = capabilities == null ? Map.of() : Map.copyOf(capabilities);
		effortDescriptions = effortDescriptions == null ? Map.of() : Map.copyOf(effortDescriptions);
		methods = methods == null ? List.of() : List.copyOf(methods);
		serviceTiers = serviceTiers == null ? List.of() : List.copyOf(serviceTiers);

		if (selectableEfforts != null) {
			selectableEfforts = List.copyOf(selectableEfforts);
		}

		aliases = aliases == null ? List.of() : List.copyOf(aliases);

		if (declaredEfforts != null) {
			declaredEfforts = List.copyOf(declaredEfforts);
		}
	}
}
