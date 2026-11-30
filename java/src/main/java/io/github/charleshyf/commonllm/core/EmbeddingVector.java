package io.github.charleshyf.commonllm.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 单条输入对应的向量，index 为该输入在 inputs 中的下标
 * 创建日期：2026-11-30
 * 修改日期：2026-11-30
 */
public final class EmbeddingVector {

	private final int index;
	private final List<Double> vector;

	public EmbeddingVector(int index, List<Double> vector) {
		this.index = index;
		this.vector = Collections.unmodifiableList(new ArrayList<>(vector));
	}

	/**
	 * 把 SDK 返回的单精度向量转换为双精度
	 */
	public static EmbeddingVector fromFloats(int index, List<Float> floatValues) {
		List<Double> vector = new ArrayList<>(floatValues.size());

		for (Float floatValue : floatValues) {
			vector.add(floatValue.doubleValue());
		}

		return new EmbeddingVector(index, vector);
	}

	public int getIndex() {
		return index;
	}

	public List<Double> getVector() {
		return vector;
	}

	public Map<String, Object> toContractMap() {
		Map<String, Object> contractMap = new LinkedHashMap<>();
		contractMap.put("index", index);
		contractMap.put("vector", vector);
		return contractMap;
	}

	@Override
	public String toString() {
		return "EmbeddingVector{index=" + index + ", dimensions=" + vector.size() + "}";
	}
}
