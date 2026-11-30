package io.github.charleshyf.commonllm.core;

/**
 * Embedding 任务类型枚举，Gemini 按大写名称发送，OpenAI 不支持
 * 创建日期：2026-11-30
 * 修改日期：2026-11-30
 */
public enum EmbeddingTaskType {
	RETRIEVAL_QUERY("retrieval_query"),
	RETRIEVAL_DOCUMENT("retrieval_document"),
	SEMANTIC_SIMILARITY("semantic_similarity"),
	CLASSIFICATION("classification"),
	CLUSTERING("clustering");

	private final String value;

	EmbeddingTaskType(String value) {
		this.value = value;
	}

	public String getValue() {
		return value;
	}
}
