package io.github.charleshyf.commonllm.core;

/**
 * 消息内容片段的类型枚举
 * 创建日期：2026-11-16
 * 修改日期：2026-11-30
 */
public enum ContentPartType {
	TEXT("text"),
	IMAGE("image"),
	FILE("file"),
	TOOL_CALL("tool_call"),
	TOOL_RESULT("tool_result"),
	REASONING("reasoning");

	private final String value;

	ContentPartType(String value) {
		this.value = value;
	}

	public String getValue() {
		return value;
	}
}
