package io.github.charleshyf.commonllm.core;

/**
 * 模型请求的思考配置，包含思考强度、思考 token 预算与是否返回思考内容
 * 创建日期：2026-11-30
 * 修改日期：2026-12-31
 */
public final class Reasoning {

	private final Boolean fast;
	private final String serviceTier;
	private final String summaryMode;
	private final Boolean ultracode;
	private final ReasoningEffort effort;
	private final Long budgetTokens;
	private final boolean shouldIncludeContent;

	private Reasoning(Builder builder) {
		this.fast = builder.fast;
		this.serviceTier = builder.serviceTier;
		this.summaryMode = builder.summaryMode;
		this.ultracode = builder.ultracode;
		this.effort = builder.effort;
		this.budgetTokens = builder.budgetTokens;
		this.shouldIncludeContent = builder.shouldIncludeContent;
	}

	public Boolean getFast() {
		return fast;
	}

	public String getServiceTier() {
		return serviceTier;
	}

	public String resolveTier(String protocol, ModelInfo model, String provider) {
		if (fast == null && serviceTier == null) {
			return null;
		}

		boolean isFast = Boolean.TRUE.equals(fast) || "fast".equals(serviceTier) || "priority".equals(serviceTier);

		if ((fast != null && serviceTier != null) || (isFast && model != null && Boolean.FALSE.equals(model.supportsFastMode()))) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "快速模式不可用或与服务等级冲突", provider);
		}

		if ("claude_code".equals(protocol) && fast != null) {
			return null;
		}

		if ("anthropic".equals(protocol) || "gemini".equals(protocol)) {
			String accelerated = "anthropic".equals(protocol) ? "fast" : "priority";
			String selected = serviceTier;
			if (fast != null) {
				selected = fast ? accelerated : "standard";
			}

			if (!"standard".equals(selected) && (!accelerated.equals(selected) || (model != null && !model.serviceTiers().isEmpty() && !model.serviceTiers().contains(selected)))) {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "模型不支持请求的速度", provider);
			}

			return selected;
		}

		if (!"codex".equals(protocol) && !"openai".equals(protocol)) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "当前协议不支持该服务等级", provider);
		}

		var tiers = model == null ? java.util.List.<String>of() : model.serviceTiers();
		String fastTier = tiers.contains("fast") || ("codex".equals(protocol) && !tiers.contains("priority")) ? "fast" : "priority";
		String tier = fast == null ? serviceTier : fast ? fastTier : "default";
		var supported = "codex".equals(protocol) ? java.util.List.of("default", "fast", "priority") : java.util.List.of("default", "auto", "fast", "priority", "flex", "scale");

		if (!supported.contains(tier) || (!"default".equals(tier) && !tiers.isEmpty() && !tiers.contains(tier))) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "模型不支持请求的服务等级", provider);
		}
		return tier;
	}

	public Boolean getUltracode() {
		return ultracode;
	}

	public String getSummaryMode() {
		return summaryMode;
	}

	public static Builder builder() {
		return new Builder();
	}

	public ReasoningEffort getEffort() {
		return effort;
	}

	public Long getBudgetTokens() {
		return budgetTokens;
	}

	public boolean shouldIncludeContent() {
		return shouldIncludeContent;
	}

	/**
	 * 所有字段都缺省或 includeContent 为 false 时视为空配置，不发送任何思考参数
	 */
	public boolean isEmpty() {
		return summaryMode == null && ultracode == null && effort == null && budgetTokens == null && !shouldIncludeContent;
	}

	/**
	 * Reasoning 构造器
	 */
	public static final class Builder {

		private ReasoningEffort effort;
		private Long budgetTokens;
		private boolean shouldIncludeContent;

		private Boolean fast;
		private String serviceTier;

		public Builder fast(Boolean fast) {
			this.fast = fast;
			return this;
		}

		public Builder serviceTier(String serviceTier) {
			this.serviceTier = serviceTier;
			return this;
		}

		private Boolean ultracode;

		public Builder ultracode(Boolean ultracode) {
			this.ultracode = ultracode;
			return this;
		}

		private String summaryMode;

		public Builder summaryMode(String summaryMode) {
			this.summaryMode = summaryMode;
			return this;
		}

		private Builder() {
		}

		public Builder effort(ReasoningEffort effort) {
			this.effort = effort;
			return this;
		}

		public Builder budgetTokens(Long budgetTokens) {
			this.budgetTokens = budgetTokens;
			return this;
		}

		public Builder includeContent(boolean shouldIncludeContent) {
			this.shouldIncludeContent = shouldIncludeContent;
			return this;
		}

		public Reasoning build() {
			return new Reasoning(this);
		}
	}
}
