package io.github.charleshyf.commonllm.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 统一 Embedding 响应，embeddings 按 inputs 顺序排列
 * 创建日期：2026-11-30
 * 修改日期：2026-11-30
 */
public final class EmbeddingResponse {

	private final String provider;
	private final String model;
	private final List<EmbeddingVector> embeddings;
	private final EmbeddingUsage usage;
	private final String traceId;
	private final String requestId;

	public EmbeddingResponse(String provider, String model, List<EmbeddingVector> embeddings, EmbeddingUsage usage, String traceId, String requestId) {
		this.provider = provider;
		this.model = model;
		this.embeddings = Collections.unmodifiableList(new ArrayList<>(embeddings));
		this.usage = usage;
		this.traceId = traceId;
		this.requestId = requestId;
	}

	public String getProvider() {
		return provider;
	}

	public String getModel() {
		return model;
	}

	public List<EmbeddingVector> getEmbeddings() {
		return embeddings;
	}

	public EmbeddingUsage getUsage() {
		return usage;
	}

	public String getTraceId() {
		return traceId;
	}

	public String getRequestId() {
		return requestId;
	}

	public Map<String, Object> toContractMap() {
		Map<String, Object> contractMap = new LinkedHashMap<>();
		contractMap.put("provider", provider);
		contractMap.put("model", model);
		List<Map<String, Object>> embeddingMaps = new ArrayList<>();

		for (EmbeddingVector embedding : embeddings) {
			embeddingMaps.add(embedding.toContractMap());
		}

		contractMap.put("embeddings", embeddingMaps);
		contractMap.put("usage", usage.toContractMap());
		contractMap.put("traceId", traceId);
		contractMap.put("requestId", requestId);
		return contractMap;
	}

	@Override
	public String toString() {
		return "EmbeddingResponse{provider=" + provider + ", model=" + model + ", embeddingCount=" + embeddings.size() + ", usage=" + usage + "}";
	}
}
