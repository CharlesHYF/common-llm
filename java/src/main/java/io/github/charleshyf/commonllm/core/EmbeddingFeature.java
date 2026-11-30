package io.github.charleshyf.commonllm.core;

/**
 * Embeddings 能力标识
 * 创建日期：2026-11-30
 * 修改日期：2026-11-30
 */
public enum EmbeddingFeature {
	EMBEDDINGS("embeddings");

	private final String value;

	EmbeddingFeature(String value) {
		this.value = value;
	}

	public String getValue() {
		return value;
	}
}
