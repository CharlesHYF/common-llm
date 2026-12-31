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
	List<String> selectableEfforts
) {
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
		if (allowed == null || selectableEfforts == null) {
			return this;
		}

		List<String> levels = new ArrayList<>();

		for (String level : selectableEfforts) {
			if (allowed.contains(level)) {
				levels.add(level);
			}
		}

		return new ModelInfo(id, displayName, description, aliases, isDefault, declaredEfforts, supportsFastMode, supportsAutoMode,
			defaultEffort, effortDescriptions, methods, serviceTiers, maxInputTokens, maxOutputTokens, levels);
	}

	public ModelInfo {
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
