package io.github.charleshyf.commonllm.core;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 模型响应中的一次工具调用
 * 创建日期：2026-11-16
 * 修改日期：2026-12-31
 */
public final class ToolCall {

	private static final Pattern BLANK_FIELD = Pattern.compile("[\\p{IsWhite_Space}\\uFEFF]*");

	private final String id;
	private final String idSource;
	private final String name;
	private final String arguments;

	public static boolean isValidArguments(String arguments) {
		if (arguments == null || arguments.length() > 1048576) {
			return false;
		}

		try {
			JsonNode values = JsonSupport.mapper().readerFor(JsonNode.class)
				.with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
				.with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(arguments);
			return values != null && values.isObject() && hasFiniteValues(values);
		} catch (IOException invalid) {
			return false;
		}
	}

	private static boolean hasFiniteValues(JsonNode node) {
		if (node.isFloatingPointNumber()) {
			return Double.isFinite(node.doubleValue());
		}

		for (JsonNode child : node) {
			if (!hasFiniteValues(child)) {
				return false;
			}
		}

		return true;
	}

	public ToolCall(String id, String name, String arguments) {
		this(id, name, arguments, null);
	}

	ToolCall(String id, String name, String arguments, String idSource) {
		this.idSource = idSource == null ? "vendor" : idSource;
		this.id = id;
		this.name = name;
		this.arguments = arguments;
	}

	@com.fasterxml.jackson.annotation.JsonIgnore
	public String getIdSource() {
		return idSource;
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
