package io.github.charleshyf.commonllm.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * 统一模型调用响应
 * 创建日期：2026-11-16
 * 修改日期：2026-12-31
 */
public final class ModelResponse {

	public ModelResponse withActualTier(String value) {
		execution.recordTier(value);
		return this;
	}


	private ExecutionInfo execution = new ExecutionInfo();

	@com.fasterxml.jackson.annotation.JsonIgnore
	public ExecutionInfo getExecution() {
		return execution;
	}


	private final String provider;
	private final String model;
	private final String id;
	private final List<ContentPart> contentParts;
	private final String text;
	private final List<ToolCall> toolCalls;
	private final FinishReason finishReason;
	private final String vendorFinishReason;
	private final Usage usage;
	private final String traceId;
	private final String requestId;
	private final Map<String, Object> rawResponse;

	/**
	 * 由内容片段推导 text 与 toolCalls，保证三者一致
	 */
	public ModelResponse(String provider, String model, String id, List<ContentPart> contentParts, FinishReason finishReason, String vendorFinishReason, Usage usage, String traceId, String requestId, Map<String, Object> rawResponse) {
		this(provider, model, id, contentParts, finishReason, vendorFinishReason, usage, traceId, requestId, rawResponse, null);
	}

	public ModelResponse(String provider, String model, String id, List<ContentPart> contentParts, FinishReason finishReason, String vendorFinishReason, Usage usage, String traceId, String requestId, Map<String, Object> rawResponse, String actualTier) {
		this.provider = provider;
		this.model = model;
		this.id = id;
		this.finishReason = finishReason;
		this.vendorFinishReason = vendorFinishReason;
		execution.recordTerminal(vendorFinishReason, false);
		execution.usage = usage;
		execution.truncated = finishReason == FinishReason.LENGTH;
		execution.filtered = finishReason == FinishReason.CONTENT_FILTER;
		execution.recordTier(actualTier);
		try {
			this.contentParts = validateParts(contentParts, finishReason, provider);
		} catch (CommonLlmException failure) {
			execution.failureConfirmed = null;
			failure.getErrorInfo().withExecution(execution);
			throw failure;
		}

		this.usage = usage;
		this.traceId = traceId;
		this.requestId = requestId;
		this.rawResponse = rawResponse;

		StringBuilder textBuilder = new StringBuilder();
		List<ToolCall> collectedToolCalls = new ArrayList<>();

		for (ContentPart contentPart : this.contentParts) {
			if (contentPart.getType() == ContentPartType.TEXT) {
				textBuilder.append(contentPart.getText());
				continue;
			}

			if (contentPart.getType() == ContentPartType.TOOL_CALL) {
				collectedToolCalls.add(new ToolCall(contentPart.getId(), contentPart.getName(), contentPart.getArguments(), contentPart.getIdSource()));
			}
		}

		this.text = textBuilder.toString();
		this.toolCalls = Collections.unmodifiableList(collectedToolCalls);
	}

	private static List<ContentPart> validateParts(List<ContentPart> parts, FinishReason finish, String provider) {
		List<ContentPart> accepted = new ArrayList<>();
		var identifiers = new HashSet<String>();
		for (ContentPart part : parts) {
			if (part.getType() == ContentPartType.TOOL_CALL) {
				if (finish == FinishReason.LENGTH || finish == FinishReason.CONTENT_FILTER) {
					continue;
				}

				if (finish != FinishReason.TOOL_CALLS || ToolCall.isBlankField(part.getId()) || ToolCall.isBlankField(part.getName()) || !identifiers.add(part.getId()) || !ToolCall.isValidArguments(part.getArguments())) {
					throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "工具调用标识、名称、参数或终止状态无效", provider);
				}
			}

			accepted.add(part);
		}

		if (finish == FinishReason.TOOL_CALLS && (identifiers.isEmpty() || identifiers.size() > 1024)) {
			throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "工具调用数量无效", provider);
		}

		return Collections.unmodifiableList(accepted);
	}

	public List<String> getReasoningParts(boolean includeContent) {
		List<String> texts = new ArrayList<>();

		for (ContentPart part : contentParts) {
			if (includeContent && part.getType() == ContentPartType.REASONING && !part.isRedacted() && part.getText() != null && !part.getText().isEmpty()) {
				texts.add(part.getText());
			}
		}

		return List.copyOf(texts);
	}

	private ModelOrigin origin;
	private String protocol;

	public ModelResponse bindOrigin(Object client, String protocol) {
		this.origin = new ModelOrigin(client);
		this.protocol = protocol;
		return this;
	}

	public Message continuation(String target) {
		if (!provider.equals(target)) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "工具续传必须使用原提供商实例", target);
		}

		String kind = protocol == null ? provider : protocol;
		for (ContentPart part : contentParts) {
			if (part.getType() != ContentPartType.REASONING) {
				continue;
			}
			if (("anthropic".equals(kind) || "gemini".equals(kind)) && (part.getSignature() == null || part.getSignature().isBlank())) {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "思考片段缺少续传签名", target);
			}
			if (("responses".equals(kind) || "openai".equals(kind)) && (part.getId() == null || part.getId().isBlank())) {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "思考片段缺少续传标识", target);
			}
		}

		return new Message(MessageRole.ASSISTANT, contentParts, origin);
	}

	public String getProvider() {
		return provider;
	}

	public String getModel() {
		return model;
	}

	public String getId() {
		return id;
	}

	public List<ContentPart> getContentParts() {
		return contentParts;
	}

	public String getText() {
		return text;
	}

	public List<ToolCall> getToolCalls() {
		return toolCalls;
	}

	public FinishReason getFinishReason() {
		return finishReason;
	}

	public String getVendorFinishReason() {
		return vendorFinishReason;
	}

	public Usage getUsage() {
		return usage;
	}

	public String getTraceId() {
		return traceId;
	}

	public String getRequestId() {
		return requestId;
	}

	public Map<String, Object> getRawResponse() {
		return rawResponse;
	}

	/**
	 * 转换为契约 JSON 结构，rawResponse 仅在存在时输出
	 */
	public Map<String, Object> toContractMap() {
		Map<String, Object> contractMap = new LinkedHashMap<>();
		contractMap.put("provider", provider);
		contractMap.put("model", model);
		contractMap.put("id", id);
		List<Map<String, Object>> contentPartMaps = new ArrayList<>();

		for (ContentPart contentPart : contentParts) {
			contentPartMaps.add(contentPart.toContractMap());
		}

		contractMap.put("contentParts", contentPartMaps);
		contractMap.put("text", text);
		List<Map<String, Object>> toolCallMaps = new ArrayList<>();

		for (ToolCall toolCall : toolCalls) {
			toolCallMaps.add(toolCall.toContractMap());
		}

		contractMap.put("toolCalls", toolCallMaps);
		contractMap.put("finishReason", finishReason.getValue());
		contractMap.put("vendorFinishReason", vendorFinishReason);
		contractMap.put("usage", usage.toContractMap());
		contractMap.put("traceId", traceId);
		contractMap.put("requestId", requestId);

		if (rawResponse != null) {
			contractMap.put("rawResponse", rawResponse);
		}

		return contractMap;
	}

	@Override
	public String toString() {
		return "ModelResponse{provider=" + provider + ", model=" + model + ", id=" + id + ", finishReason=" + finishReason + ", usage=" + usage + "}";
	}
}
