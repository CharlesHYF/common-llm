package io.github.charleshyf.commonllm.core;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 模型可调用的工具定义
 * 创建日期：2026-11-16
 * 修改日期：2026-11-30
 */
public final class ToolDefinition {

	private final String name;
	private final String description;
	private final Map<String, Object> parameters;
	private final CacheControl cacheControl;

	public ToolDefinition(String name, String description, Map<String, Object> parameters) {
		this(name, description, parameters, null);
	}

	/**
	 * 组装带缓存断点的工具定义，cacheControl 为 null 表示不设断点
	 */
	public ToolDefinition(String name, String description, Map<String, Object> parameters, CacheControl cacheControl) {
		this.name = name;
		this.description = description;
		this.parameters = Collections.unmodifiableMap(new LinkedHashMap<>(parameters));
		this.cacheControl = cacheControl;
	}

	public String getName() {
		return name;
	}

	public String getDescription() {
		return description;
	}

	public Map<String, Object> getParameters() {
		return parameters;
	}

	public CacheControl getCacheControl() {
		return cacheControl;
	}
}
