package io.github.charleshyf.commonllm.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 统一 Embedding 请求，每条 input 生成一个向量
 * 创建日期：2026-11-30
 * 修改日期：2026-11-30
 */
public final class EmbeddingRequest {

	private final String provider;
	private final String model;
	private final List<String> inputs;
	private final Integer dimensions;
	private final EmbeddingTaskType taskType;
	private final Map<String, Object> providerOptions;
	private final Double timeoutSeconds;
	private final String traceId;

	private EmbeddingRequest(Builder builder) {
		this.provider = builder.provider;
		this.model = builder.model;
		this.inputs = builder.inputs == null ? null : Collections.unmodifiableList(new ArrayList<>(builder.inputs));
		this.dimensions = builder.dimensions;
		this.taskType = builder.taskType;
		this.providerOptions = Collections.unmodifiableMap(new LinkedHashMap<>(builder.providerOptions));
		this.timeoutSeconds = builder.timeoutSeconds;
		this.traceId = builder.traceId;
	}

	public static Builder builder() {
		return new Builder();
	}

	public String getProvider() {
		return provider;
	}

	public String getModel() {
		return model;
	}

	/**
	 * 未设置时为 null，由校验报 CONFIG_INVALID
	 */
	public List<String> getInputs() {
		return inputs;
	}

	public Integer getDimensions() {
		return dimensions;
	}

	public EmbeddingTaskType getTaskType() {
		return taskType;
	}

	public Map<String, Object> getProviderOptions() {
		return providerOptions;
	}

	public Double getTimeoutSeconds() {
		return timeoutSeconds;
	}

	public String getTraceId() {
		return traceId;
	}

	@Override
	public String toString() {
		int inputCount = inputs == null ? 0 : inputs.size();
		return "EmbeddingRequest{provider=" + provider + ", model=" + model + ", inputCount=" + inputCount + ", dimensions=" + dimensions + ", taskType=" + taskType + ", traceId=" + traceId + "}";
	}

	/**
	 * EmbeddingRequest 构造器
	 */
	public static final class Builder {

		private String provider;
		private String model;
		private List<String> inputs;
		private Integer dimensions;
		private EmbeddingTaskType taskType;
		private Map<String, Object> providerOptions = new LinkedHashMap<>();
		private Double timeoutSeconds;
		private String traceId;

		private Builder() {
		}

		public Builder provider(String provider) {
			this.provider = provider;
			return this;
		}

		public Builder model(String model) {
			this.model = model;
			return this;
		}

		public Builder inputs(List<String> inputs) {
			this.inputs = inputs == null ? null : new ArrayList<>(inputs);
			return this;
		}

		public Builder addInput(String input) {
			if (this.inputs == null) {
				this.inputs = new ArrayList<>();
			}

			this.inputs.add(input);
			return this;
		}

		public Builder dimensions(Integer dimensions) {
			this.dimensions = dimensions;
			return this;
		}

		public Builder taskType(EmbeddingTaskType taskType) {
			this.taskType = taskType;
			return this;
		}

		public Builder providerOptions(Map<String, Object> providerOptions) {
			this.providerOptions = new LinkedHashMap<>(providerOptions);
			return this;
		}

		public Builder putProviderOption(String key, Object value) {
			this.providerOptions.put(key, value);
			return this;
		}

		public Builder timeoutSeconds(Double timeoutSeconds) {
			this.timeoutSeconds = timeoutSeconds;
			return this;
		}

		public Builder traceId(String traceId) {
			this.traceId = traceId;
			return this;
		}

		public EmbeddingRequest build() {
			return new EmbeddingRequest(this);
		}
	}
}
