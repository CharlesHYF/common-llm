package io.github.charleshyf.commonllm.core;

import java.util.HashSet;
import java.util.Set;

/**
 * 校验模型请求的通用必填项并解析实际模型名
 * 创建日期：2026-11-16
 * 修改日期：2026-12-31
 */
public final class ModelRequestValidator {

	private ModelRequestValidator() {
	}

	private static void validateToolIds(Message message, Set<String> pending, String provider) {
		if (!pending.isEmpty() && message.getRole() != MessageRole.TOOL) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "工具调用缺少结果", provider);
		}

		for (ContentPart part : message.getContentParts()) {
			if (part.getType() == ContentPartType.TOOL_RESULT) {
				if (message.getRole() != MessageRole.TOOL || !pending.remove(part.getToolCallId())) {
					throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "工具调用与结果不匹配", provider);
				}

				continue;
			}

			if (part.getType() != ContentPartType.TOOL_CALL) {
				continue;
			}

			if (message.getRole() != MessageRole.ASSISTANT || !ToolCall.isValidArguments(part.getArguments())) {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "工具调用角色或参数无效", provider);
			}

			if (ToolCall.isBlankField(part.getId()) || ToolCall.isBlankField(part.getName()) || !pending.add(part.getId())) {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "工具调用标识或名称为空，或标识重复", provider);
			}
		}
	}

	/**
	 * 校验 messages 非空与 reasoning、file、cacheControl 公共规则，返回请求模型或配置默认模型，两者都没有报 CONFIG_INVALID
	 */
	public static String validateAndResolveModel(ModelRequest request, String defaultModel, String provider) {
		if (request.getMessages().isEmpty()) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "messages 至少需要 1 条", provider);
		}

		ModelInfo model = request.getModelInfo();
		if (model != null && !request.getTools().isEmpty() && !model.capabilities().getOrDefault("tools", true)) {
			throw CommonLlmException.of(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "所选模型不支持工具调用", provider);
		}

		Set<String> pending = new HashSet<>();
		for (Message message : request.getMessages()) {
			if (message.getContentParts().isEmpty()) {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "消息内容不能为空", provider);
			}

			if (model != null) {
				for (ContentPart part : message.getContentParts()) {
					if (part.getType() == ContentPartType.IMAGE && !model.capabilities().getOrDefault("vision", true)) {
						throw CommonLlmException.of(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "所选模型不支持图片输入", provider);
					}

					if (part.getType() == ContentPartType.FILE && !model.capabilities().getOrDefault("file_input", true)) {
						throw CommonLlmException.of(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "所选模型不支持文件输入", provider);
					}
				}
			}

			validateToolIds(message, pending, provider);
			validateReasoningParts(message, provider);
			validateFileParts(message, provider);
			validatePartCacheControls(message, provider);
		}

		for (ToolDefinition tool : request.getTools()) {
			validateCacheControl(tool.getCacheControl(), provider);
		}

		if (!pending.isEmpty()) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "工具调用缺少结果", provider);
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
	public static void validateProtocolReasoning(Reasoning reasoning, String provider, String protocol) {
		if (reasoning == null) {
			return;
		}

		if (reasoning.getUltracode() != null || "none".equals(reasoning.getSummaryMode()) || (reasoning.getSummaryMode() != null && !"responses".equals(protocol))) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "该协议不支持请求的思考选项", provider);
		}

		ReasoningEffort effort = reasoning.getEffort();

		if (effort == ReasoningEffort.ULTRA || effort == ReasoningEffort.PERSISTENT
			|| ("gemini".equals(protocol) && (effort == ReasoningEffort.XHIGH || effort == ReasoningEffort.MAX))) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "该协议不支持请求的思考档位", provider);
		}
	}

	static void validateReasoning(Reasoning reasoning, String provider) {
		if (reasoning == null) {
			return;
		}

		if (reasoning.getSummaryMode() != null && (!java.util.List.of("none", "auto", "concise", "detailed").contains(reasoning.getSummaryMode())
			|| reasoning.getEffort() == ReasoningEffort.NONE)) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "摘要参数无效", provider);
		}

		if (reasoning.getEffort() != null && reasoning.getBudgetTokens() != null) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "reasoning.effort 与 reasoning.budgetTokens 不能同时设置", provider);
		}

		if (reasoning.getEffort() == ReasoningEffort.NONE && reasoning.shouldIncludeContent()) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "reasoning.effort 为 none 时不能设置 includeContent", provider);
		}

		if (reasoning.getBudgetTokens() != null && reasoning.getBudgetTokens() <= 0) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "reasoning.budgetTokens 必须大于 0", provider);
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
	 * 校验 Provider 不支持缓存断点：任一片段或工具定义带 cacheControl 时报 SDK_UNSUPPORTED_FEATURE
	 */
	public static void validateCacheControlUnsupported(ModelRequest request, String provider) {
		for (Message message : request.getMessages()) {
			for (ContentPart contentPart : message.getContentParts()) {
				if (contentPart.getCacheControl() != null) {
					throw CommonLlmException.of(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "当前 Provider 不支持 cacheControl 缓存断点", provider);
				}
			}
		}

		for (ToolDefinition tool : request.getTools()) {
			if (tool.getCacheControl() != null) {
				throw CommonLlmException.of(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "当前 Provider 不支持 cacheControl 缓存断点", provider);
			}
		}
	}

	/**
	 * 校验 cacheControl 不出现在 reasoning 片段上，并校验其取值
	 */
	private static void validatePartCacheControls(Message message, String provider) {
		for (ContentPart contentPart : message.getContentParts()) {
			if (contentPart.getCacheControl() == null) {
				continue;
			}

			ContentPartType partType = contentPart.getType();

			if (partType == ContentPartType.REASONING) {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, partType.getValue() + " 片段不支持 cacheControl", provider);
			}

			validateCacheControl(contentPart.getCacheControl(), provider);

			// 空文本的 system 片段会被跳过，不能承载缓存断点
			if (message.getRole() == MessageRole.SYSTEM && partType == ContentPartType.TEXT && (contentPart.getText() == null || contentPart.getText().isEmpty())) {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "空文本的 system 片段不能设置 cacheControl", provider);
			}
		}
	}

	/**
	 * 校验 cacheControl.type 为 ephemeral、ttl 为 null 或 5m / 1h，断点数量等厂商规则不在本地校验
	 */
	private static void validateCacheControl(CacheControl cacheControl, String provider) {
		if (cacheControl == null) {
			return;
		}

		if (!CacheControl.TYPE_EPHEMERAL.equals(cacheControl.getType())) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "cacheControl.type 只允许 ephemeral：" + cacheControl.getType(), provider);
		}

		String ttl = cacheControl.getTtl();

		if (ttl != null && !CacheControl.TTL_5M.equals(ttl) && !CacheControl.TTL_1H.equals(ttl)) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "cacheControl.ttl 只允许 5m 或 1h：" + ttl, provider);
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
