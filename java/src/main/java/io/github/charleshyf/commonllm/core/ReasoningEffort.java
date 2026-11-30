package io.github.charleshyf.commonllm.core;

/**
 * 思考强度档位枚举，只保留四个 Provider 共同的五档
 * 创建日期：2026-11-30
 * 修改日期：2026-11-30
 */
public enum ReasoningEffort {
	NONE("none"),
	MINIMAL("minimal"),
	LOW("low"),
	MEDIUM("medium"),
	HIGH("high");

	private final String value;

	ReasoningEffort(String value) {
		this.value = value;
	}

	public String getValue() {
		return value;
	}
}
