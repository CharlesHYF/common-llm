package io.github.charleshyf.commonllm.core;

/**
 * 校验模型请求的通用必填项并解析实际模型名
 * 创建日期：2026-11-16
 * 修改日期：2026-11-30
 */
public final class ModelRequestValidator {

	private ModelRequestValidator() {
	}

	/**
	 * 校验 messages 非空与 reasoning、file 公共规则，返回请求模型或配置默认模型，两者都没有报 CONFIG_INVALID
	 */
	public static String validateAndResolveModel(ModelRequest request, String defaultModel, String provider) {
		if (request.getMessages().isEmpty()) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "messages 至少需要 1 条", provider);
		}

		for (Message message : request.getMessages()) {
			if (message.getContentParts().isEmpty()) {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "消息内容不能为空", provider);
			}

			validateReasoningParts(message, provider);
			validateFileParts(message, provider);
		}

		validateReasoning(request.getReasoning(), provider);

		if (request.getModel() != null && !request.getModel().isBlank()) {
			return request.getModel();
		}

		if (defaultModel != null && !defaultModel.isBlank()) {
			return defaultModel;
		}

		throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "未指定模型：请求 model 与配置 default_model 均为空", provider);
	}

	/**
	 * 校验 reasoning 公共规则，厂商自身的取值范围不在本地校验
	 */
	private static void validateReasoning(Reasoning reasoning, String provider) {
		if (reasoning == null) {
			return;
		}

		if (reasoning.getEffort() != null && reasoning.getBudgetTokens() != null) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "reasoning.effort 与 reasoning.budgetTokens 不能同时设置", provider);
		}

		if (reasoning.getEffort() == ReasoningEffort.NONE && reasoning.shouldIncludeContent()) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "reasoning.effort 为 none 时不能设置 includeContent", provider);
		}

		if (reasoning.getBudgetTokens() != null && reasoning.getBudgetTokens() < 0) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "reasoning.budgetTokens 不能小于 0", provider);
		}
	}

	private static void validateReasoningParts(Message message, String provider) {
		if (message.getRole() == MessageRole.ASSISTANT) {
			return;
		}

		for (ContentPart contentPart : message.getContentParts()) {
			if (contentPart.getType() == ContentPartType.REASONING) {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "reasoning 片段只能出现在 assistant 消息中", provider);
			}
		}
	}

	/**
	 * 校验 file 片段只出现在 user 消息、mimeType 非空且 base64 / url / fileId 恰好一个非 null 且非空字符串
	 */
	private static void validateFileParts(Message message, String provider) {
		for (ContentPart contentPart : message.getContentParts()) {
			if (contentPart.getType() != ContentPartType.FILE) {
				continue;
			}

			if (message.getRole() != MessageRole.USER) {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "file 片段只能出现在 user 消息中", provider);
			}

			if (contentPart.getMimeType() == null || contentPart.getMimeType().isEmpty()) {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "file 片段的 mimeType 不能为空", provider);
			}

			String selectedSource = null;
			int sourceCount = 0;

			for (String source : new String[] {contentPart.getBase64(), contentPart.getUrl(), contentPart.getFileId()}) {
				if (source != null) {
					selectedSource = source;
					sourceCount++;
				}
			}

			if (sourceCount != 1) {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "file 片段的 base64、url、fileId 必须且只能设置一个", provider);
			}

			if (selectedSource.isEmpty()) {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "file 片段的来源不能为空字符串", provider);
			}
		}
	}

	/**
	 * 返回请求 traceId，缺省时使用传入的新值
	 */
	public static String resolveTraceId(ModelRequest request, String generatedTraceId) {
		if (request.getTraceId() != null && !request.getTraceId().isBlank()) {
			return request.getTraceId();
		}

		return generatedTraceId;
	}
}
