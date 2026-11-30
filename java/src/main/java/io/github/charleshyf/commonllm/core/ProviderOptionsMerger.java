package io.github.charleshyf.commonllm.core;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 合并配置 native_options 与请求 providerOptions 并检查字段冲突
 * 创建日期：2026-11-16
 * 修改日期：2026-11-30
 */
public final class ProviderOptionsMerger {

	private ProviderOptionsMerger() {
	}

	/**
	 * 请求级覆盖配置级；与已映射字段重名时报 CONFIG_INVALID，不做静默覆盖
	 */
	public static Map<String, Object> merge(Map<String, Object> nativeOptions, Map<String, Object> providerOptions, Set<String> mappedFields, String provider) {
		Map<String, Object> merged = new LinkedHashMap<>();

		if (nativeOptions != null) {
			merged.putAll(nativeOptions);
		}

		if (providerOptions != null) {
			merged.putAll(providerOptions);
		}

		for (String key : merged.keySet()) {
			if (mappedFields.contains(key)) {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "providerOptions 字段与已映射字段冲突：" + key, provider);
			}
		}

		return merged;
	}

	/**
	 * 取出按子键合并的对象字段，与本库写入的子键重名或本库需要写入时不是对象报 CONFIG_INVALID，返回其余子键
	 */
	public static Map<String, Object> takeNestedOptions(Map<String, Object> mergedOptions, String key, Set<String> ownedSubKeys, String provider) {
		Object nestedValue = mergedOptions.remove(key);
		Map<String, Object> nestedOptions = new LinkedHashMap<>();

		if (nestedValue == null) {
			return nestedOptions;
		}

		// 本库不写入任何子键时，非对象的值按普通透传字段原样保留
		if (!(nestedValue instanceof Map) && ownedSubKeys.isEmpty()) {
			mergedOptions.put(key, nestedValue);
			return nestedOptions;
		}

		if (!(nestedValue instanceof Map)) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "providerOptions 字段必须是对象：" + key, provider);
		}

		for (Map.Entry<?, ?> nestedEntry : ((Map<?, ?>) nestedValue).entrySet()) {
			String subKey = String.valueOf(nestedEntry.getKey());

			if (ownedSubKeys.contains(subKey)) {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "providerOptions 字段与已映射字段冲突：" + key + "." + subKey, provider);
			}

			nestedOptions.put(subKey, nestedEntry.getValue());
		}

		return nestedOptions;
	}
}
