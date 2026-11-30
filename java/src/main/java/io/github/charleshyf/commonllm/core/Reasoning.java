package io.github.charleshyf.commonllm.core;

/**
 * 模型请求的思考配置，包含思考强度、思考 token 预算与是否返回思考内容
 * 创建日期：2026-11-30
 * 修改日期：2026-11-30
 */
public final class Reasoning {

	private final ReasoningEffort effort;
	private final Long budgetTokens;
	private final boolean shouldIncludeContent;

	private Reasoning(Builder builder) {
		this.effort = builder.effort;
		this.budgetTokens = builder.budgetTokens;
		this.shouldIncludeContent = builder.shouldIncludeContent;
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
	 * 三个字段都缺省或 includeContent 为 false 时视为空配置，不发送任何思考参数
	 */
	public boolean isEmpty() {
		return effort == null && budgetTokens == null && !shouldIncludeContent;
	}

	/**
	 * Reasoning 构造器
	 */
	public static final class Builder {

		private ReasoningEffort effort;
		private Long budgetTokens;
		private boolean shouldIncludeContent;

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
