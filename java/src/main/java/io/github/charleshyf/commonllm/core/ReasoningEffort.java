package io.github.charleshyf.commonllm.core;

/**
 * 统一的思考强度档位，实际可用值由模型声明与适配器共同决定
 * 创建日期：2026-11-30
 * 修改日期：2026-12-31
 */
public enum ReasoningEffort {
	NONE("none"),
	MINIMAL("minimal"),
	LOW("low"),
	MEDIUM("medium"),
	HIGH("high"),
	XHIGH("xhigh"),
	MAX("max"),
	ULTRA("ultra"),
	PERSISTENT("persistent");

	private final String value;

	ReasoningEffort(String value) {
		this.value = value;
	}

	public String getValue() {
		return value;
	}
}
