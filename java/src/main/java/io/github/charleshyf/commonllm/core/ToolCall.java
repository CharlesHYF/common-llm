package io.github.charleshyf.commonllm.core;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 模型响应中的一次工具调用
 * 创建日期：2026-11-16
 * 修改日期：2026-12-17
 */
public final class ToolCall {

	private static final Pattern BLANK_FIELD = Pattern.compile("[\\p{IsWhite_Space}\\uFEFF]*");

	private final String id;
	private final String name;
	private final String arguments;

	public ToolCall(String id, String name, String arguments) {
		this.id = id;
		this.name = name;
		this.arguments = arguments;
	}

	public String getId() {
		return id;
	}

	public String getName() {
		return name;
	}

	public String getArguments() {
		return arguments;
	}

	/**
	 * 判断工具调用字段是否为空，统一按 Unicode 空白字符和字节顺序标记判断
	 */
	public static boolean isBlankField(String value) {
		return value == null || BLANK_FIELD.matcher(value).matches();
	}

	public Map<String, Object> toContractMap() {
		Map<String, Object> contractMap = new LinkedHashMap<>();
		contractMap.put("id", id);
		contractMap.put("name", name);
		contractMap.put("arguments", arguments);
		return contractMap;
	}
}
