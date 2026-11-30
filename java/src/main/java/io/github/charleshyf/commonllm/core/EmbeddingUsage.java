package io.github.charleshyf.commonllm.core;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Embedding 调用的 token 用量，取不到时 inputTokens 为 null
 * 创建日期：2026-11-30
 * 修改日期：2026-11-30
 */
public final class EmbeddingUsage {

	private final Long inputTokens;

	public EmbeddingUsage(Long inputTokens) {
		this.inputTokens = inputTokens;
	}

	public Long getInputTokens() {
		return inputTokens;
	}

	public Map<String, Object> toContractMap() {
		Map<String, Object> contractMap = new LinkedHashMap<>();
		contractMap.put("inputTokens", inputTokens);
		return contractMap;
	}

	@Override
	public String toString() {
		return "EmbeddingUsage" + toContractMap();
	}
}
