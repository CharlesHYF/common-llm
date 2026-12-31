package io.github.charleshyf.commonllm.providers.anthropic;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.anthropic.core.JsonValue;
import com.anthropic.core.ObjectMappers;
import com.anthropic.models.messages.Base64ImageSource;
import com.anthropic.models.messages.Base64PdfSource;
import com.anthropic.models.messages.CacheControlEphemeral;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.DocumentBlockParam;
import com.anthropic.models.messages.FileDocumentSource;
import com.anthropic.models.messages.ImageBlockParam;
import com.anthropic.models.messages.JsonOutputFormat;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.RedactedThinkingBlockParam;
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.ThinkingBlockParam;
import com.anthropic.models.messages.ThinkingConfigAdaptive;
import com.anthropic.models.messages.ThinkingConfigDisabled;
import com.anthropic.models.messages.ThinkingConfigEnabled;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolChoiceAny;
import com.anthropic.models.messages.ToolChoiceAuto;
import com.anthropic.models.messages.ToolChoiceNone;
import com.anthropic.models.messages.ToolChoiceTool;
import com.anthropic.models.messages.ToolResultBlockParam;
import com.anthropic.models.messages.ToolUseBlockParam;
import com.anthropic.models.messages.UrlImageSource;
import com.anthropic.models.messages.UrlPdfSource;
import io.github.charleshyf.commonllm.core.CacheControl;
import io.github.charleshyf.commonllm.core.CommonLlmException;
import io.github.charleshyf.commonllm.core.ContentPart;
import io.github.charleshyf.commonllm.core.ContentPartType;
import io.github.charleshyf.commonllm.core.ErrorCategory;
import io.github.charleshyf.commonllm.core.FinishReason;
import io.github.charleshyf.commonllm.core.JsonSupport;
import io.github.charleshyf.commonllm.core.Message;
import io.github.charleshyf.commonllm.core.MessageRole;
import io.github.charleshyf.commonllm.core.ModelRequest;
import io.github.charleshyf.commonllm.core.ModelResponse;
import io.github.charleshyf.commonllm.core.ProviderOptionsMerger;
import io.github.charleshyf.commonllm.core.Reasoning;
import io.github.charleshyf.commonllm.core.ReasoningEffort;
import io.github.charleshyf.commonllm.core.ResponseFormat;
import io.github.charleshyf.commonllm.core.ToolChoice;
import io.github.charleshyf.commonllm.core.ToolChoiceType;
import io.github.charleshyf.commonllm.core.ToolDefinition;
import io.github.charleshyf.commonllm.core.Usage;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Anthropic Messages API 的请求组装与响应解析
 * 创建日期：2026-11-16
 * 修改日期：2026-12-31
 */
final class AnthropicMessagesApi {

	static final Set<String> MAPPED_FIELDS = Set.of("model", "messages", "system", "max_tokens", "tools", "tool_choice", "stream");
	static final String MAX_TOKENS_OPTION = "max_tokens";
	private static final String THINKING_FIELD = "thinking";
	private static final String OUTPUT_CONFIG_FIELD = "output_config";
	private static final String EFFORT_SUB_KEY = "effort";
	private static final String FORMAT_SUB_KEY = "format";

	private AnthropicMessagesApi() {
	}

	/**
	 * 返回本次请求的顶层已映射字段；output_config 按子键合并，不在此列
	 */
	static Set<String> resolveMappedFields(ModelRequest request) {
		Set<String> mappedFields = new HashSet<>(MAPPED_FIELDS);

		if (request.hasReasoning()) {
			mappedFields.add(THINKING_FIELD);
		}

		return mappedFields;
	}

	/**
	 * 把统一请求组装为 MessageCreateParams，连续的 tool 消息合并为一条 user 消息
	 */
	static MessageCreateParams buildParams(ModelRequest request, String model, long maxTokens, Map<String, Object> extraBody, String provider) {
		MessageCreateParams.Builder builder = MessageCreateParams.builder().model(model).maxTokens(maxTokens);
		validateSystemCacheControl(request, provider);
		List<TextBlockParam> systemBlocks = new ArrayList<>();
		List<ContentBlockParam> pendingToolResults = new ArrayList<>();

		for (Message message : request.getMessages()) {
			if (message.getRole() == MessageRole.SYSTEM) {
				appendSystemBlocks(message, systemBlocks);
				continue;
			}

			if (message.getRole() == MessageRole.TOOL) {
				appendToolResults(message, pendingToolResults, provider);
				continue;
			}

			flushToolResults(builder, pendingToolResults);
			List<ContentBlockParam> blocks = buildBlocks(message, provider);

			if (message.getRole() == MessageRole.ASSISTANT) {
				builder.addMessage(MessageParam.ofAssistantOfContentBlockParams(blocks));
			} else {
				builder.addMessage(MessageParam.ofUserOfContentBlockParams(blocks));
			}
		}

		flushToolResults(builder, pendingToolResults);

		if (!systemBlocks.isEmpty()) {
			builder.systemOfTextBlockParams(systemBlocks);
		}

		for (ToolDefinition tool : request.getTools()) {
			builder.addTool(buildTool(tool));
		}

		applyToolChoice(builder, request.getToolChoice());
		Map<String, Object> remainingBody = new LinkedHashMap<>(extraBody);
		applyOutputConfig(builder, request, remainingBody, provider);
		applyThinking(builder, request, provider);

		for (Map.Entry<String, Object> extraEntry : remainingBody.entrySet()) {
			builder.putAdditionalBodyProperty(extraEntry.getKey(), JsonValue.from(extraEntry.getValue()));
		}

		return builder.build();
	}

	/**
	 * 按契约规则映射完整 Message 响应
	 */
	static ModelResponse mapMessage(String provider, JsonNode messageNode, String requestId, String traceId, boolean shouldIncludeRaw) {
		List<ContentPart> contentParts = new ArrayList<>();
		JsonNode contentNode = messageNode.get("content");

		if (contentNode != null && contentNode.isArray()) {
			for (JsonNode blockNode : contentNode) {
				String blockType = JsonSupport.textOrNull(blockNode, "type");

				if ("text".equals(blockType)) {
					String text = JsonSupport.textOrNull(blockNode, "text");
					contentParts.add(ContentPart.text(text == null ? "" : text));
				} else if ("thinking".equals(blockType)) {
					contentParts.add(ContentPart.reasoning(null, emptyToNull(JsonSupport.textOrNull(blockNode, "thinking")), emptyToNull(JsonSupport.textOrNull(blockNode, "signature")), false));
				} else if ("redacted_thinking".equals(blockType)) {
					contentParts.add(ContentPart.reasoning(null, null, JsonSupport.textOrNull(blockNode, "data"), true));
				} else if ("tool_use".equals(blockType)) {
					JsonNode inputNode = JsonSupport.fieldOrNull(blockNode, "input");
					String arguments = inputNode == null ? "" : JsonSupport.toJson(inputNode);
					contentParts.add(ContentPart.toolCall(JsonSupport.textOrNull(blockNode, "id"), JsonSupport.textOrNull(blockNode, "name"), arguments));
				}
			}
		}

		String stopReason = JsonSupport.textOrNull(messageNode, "stop_reason");
		Usage usage = mapUsage(JsonSupport.fieldOrNull(messageNode, "usage"));
		Map<String, Object> rawResponse = shouldIncludeRaw ? JsonSupport.toMap(messageNode) : null;
		return new ModelResponse(provider, JsonSupport.textOrNull(messageNode, "model"), JsonSupport.textOrNull(messageNode, "id"), contentParts, mapFinishReason(stopReason), stopReason, usage, traceId, requestId, rawResponse).withActualTier(JsonSupport.textOrNull(messageNode.path("usage"), "speed"));
	}

	/**
	 * 映射用量：inputTokens 为含缓存创建与缓存命中的总输入量，reasoningTokens 取 output_tokens_details.thinking_tokens
	 */
	static Usage mapUsage(JsonNode usageNode) {
		if (usageNode == null || !usageNode.isObject()) {
			return Usage.empty();
		}

		Long inputTokens = JsonSupport.longOrNull(usageNode, "input_tokens");
		Long cacheCreation = JsonSupport.longOrNull(usageNode, "cache_creation_input_tokens");
		Long cacheRead = JsonSupport.longOrNull(usageNode, "cache_read_input_tokens");
		Long outputTokens = JsonSupport.longOrNull(usageNode, "output_tokens");
		Long totalInput = null;

		if (inputTokens != null) {
			totalInput = inputTokens + zeroIfNull(cacheCreation) + zeroIfNull(cacheRead);
		}

		Long totalTokens = totalInput != null && outputTokens != null ? totalInput + outputTokens : null;
		Long thinkingTokens = JsonSupport.longOrNull(JsonSupport.fieldOrNull(usageNode, "output_tokens_details"), "thinking_tokens");
		return new Usage(totalInput, outputTokens, cacheRead, thinkingTokens, totalTokens, cacheCreation);
	}

	/**
	 * 厂商用空字符串表示未返回思考文本或签名，统一转换为 null
	 */
	static String emptyToNull(String value) {
		return value == null || value.isEmpty() ? null : value;
	}

	static FinishReason mapFinishReason(String stopReason) {
		if ("end_turn".equals(stopReason) || "stop_sequence".equals(stopReason)) {
			return FinishReason.STOP;
		}

		if ("max_tokens".equals(stopReason)) {
			return FinishReason.LENGTH;
		}

		if ("tool_use".equals(stopReason)) {
			return FinishReason.TOOL_CALLS;
		}

		if ("refusal".equals(stopReason)) {
			return FinishReason.CONTENT_FILTER;
		}

		return FinishReason.OTHER;
	}

	/**
	 * 用 SDK 自带的 ObjectMapper 把响应对象转换为 JSON 树
	 */
	static JsonNode toNode(Object sdkObject) {
		return ObjectMappers.jsonMapper().valueToTree(sdkObject);
	}

	/**
	 * 校验 system 消息的 cacheControl，system 只接受 text 块，带 cacheControl 的非 text 片段报 SDK_UNSUPPORTED_FEATURE
	 */
	private static void validateSystemCacheControl(ModelRequest request, String provider) {
		for (Message message : request.getMessages()) {
			if (message.getRole() != MessageRole.SYSTEM) {
				continue;
			}

			for (ContentPart contentPart : message.getContentParts()) {
				if (contentPart.getCacheControl() == null) {
					continue;
				}

				if (contentPart.getType() != ContentPartType.TEXT) {
					throw CommonLlmException.of(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "Anthropic system 不支持带 cacheControl 的 " + contentPart.getType().getValue() + " 片段", provider);
				}
			}
		}
	}

	/**
	 * 每个非空 system text 片段组装为一个 text 块，块之间不插入分隔符，非 text 片段与空文本跳过
	 */
	private static void appendSystemBlocks(Message message, List<TextBlockParam> systemBlocks) {
		for (ContentPart contentPart : message.getContentParts()) {
			if (contentPart.getType() != ContentPartType.TEXT || contentPart.getText() == null || contentPart.getText().isEmpty()) {
				continue;
			}

			systemBlocks.add(buildTextBlock(contentPart));
		}
	}

	private static TextBlockParam buildTextBlock(ContentPart contentPart) {
		TextBlockParam.Builder textBuilder = TextBlockParam.builder().text(contentPart.getText());

		if (contentPart.getCacheControl() != null) {
			textBuilder.cacheControl(buildCacheControl(contentPart.getCacheControl()));
		}

		return textBuilder.build();
	}

	/**
	 * 转换为 CacheControlEphemeral，ttl 为 null 时不发送
	 */
	private static CacheControlEphemeral buildCacheControl(CacheControl cacheControl) {
		CacheControlEphemeral.Builder cacheControlBuilder = CacheControlEphemeral.builder();

		if (cacheControl.getTtl() != null) {
			cacheControlBuilder.ttl(CacheControlEphemeral.Ttl.of(cacheControl.getTtl()));
		}

		return cacheControlBuilder.build();
	}

	private static long zeroIfNull(Long value) {
		return value == null ? 0L : value;
	}

	private static List<ContentBlockParam> buildBlocks(Message message, String provider) {
		List<ContentBlockParam> blocks = new ArrayList<>();

		for (ContentPart contentPart : message.getContentParts()) {
			if (contentPart.getType() == ContentPartType.TEXT) {
				blocks.add(ContentBlockParam.ofText(buildTextBlock(contentPart)));
			} else if (contentPart.getType() == ContentPartType.IMAGE && message.getRole() == MessageRole.USER) {
				blocks.add(buildImageBlock(contentPart));
			} else if (contentPart.getType() == ContentPartType.FILE && message.getRole() == MessageRole.USER) {
				blocks.add(buildDocumentBlock(contentPart, provider));
			} else if (contentPart.getType() == ContentPartType.TOOL_CALL && message.getRole() == MessageRole.ASSISTANT) {
				ToolUseBlockParam.Input input = ToolUseBlockParam.Input.builder().putAllAdditionalProperties(parseArguments(contentPart.getArguments(), provider)).build();
				ToolUseBlockParam.Builder toolUseBuilder = ToolUseBlockParam.builder().id(contentPart.getId()).name(contentPart.getName()).input(input);

				if (contentPart.getCacheControl() != null) {
					toolUseBuilder.cacheControl(buildCacheControl(contentPart.getCacheControl()));
				}

				blocks.add(ContentBlockParam.ofToolUse(toolUseBuilder.build()));
			} else if (contentPart.getType() == ContentPartType.REASONING && message.getRole() == MessageRole.ASSISTANT) {
				appendThinkingBlock(contentPart, blocks);
			} else {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, message.getRole().getValue() + " 消息不支持 " + contentPart.getType().getValue() + " 内容", provider);
			}
		}

		return blocks;
	}

	/**
	 * 已脱敏片段回传为 redacted_thinking，其余带签名的回传为 thinking，没有签名的跳过
	 */
	private static void appendThinkingBlock(ContentPart contentPart, List<ContentBlockParam> blocks) {
		if (contentPart.getSignature() == null) {
			return;
		}

		if (contentPart.isRedacted()) {
			blocks.add(ContentBlockParam.ofRedactedThinking(RedactedThinkingBlockParam.builder().data(contentPart.getSignature()).build()));
			return;
		}

		String thinking = contentPart.getText() == null ? "" : contentPart.getText();
		blocks.add(ContentBlockParam.ofThinking(ThinkingBlockParam.builder().thinking(thinking).signature(contentPart.getSignature()).build()));
	}

	private static ContentBlockParam buildImageBlock(ContentPart contentPart) {
		ImageBlockParam.Builder imageBuilder = ImageBlockParam.builder();

		if (contentPart.getUrl() != null) {
			imageBuilder.source(UrlImageSource.of(contentPart.getUrl()));
		} else {
			imageBuilder.source(Base64ImageSource.builder().data(contentPart.getBase64()).mediaType(Base64ImageSource.MediaType.of(contentPart.getMimeType())).build());
		}

		if (contentPart.getCacheControl() != null) {
			imageBuilder.cacheControl(buildCacheControl(contentPart.getCacheControl()));
		}

		return ContentBlockParam.ofImage(imageBuilder.build());
	}

	/**
	 * 文件映射为 document 块：base64 与 url 只接受 PDF，fileId 另接受 text/plain，filename 不发送
	 */
	private static ContentBlockParam buildDocumentBlock(ContentPart contentPart, String provider) {
		String mimeType = contentPart.getMimeType();
		boolean isPdf = "application/pdf".equals(mimeType);
		DocumentBlockParam.Builder documentBuilder = DocumentBlockParam.builder();

		if (contentPart.getFileId() != null) {
			if (!isPdf && !"text/plain".equals(mimeType)) {
				throw CommonLlmException.of(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "Anthropic 的 fileId 文件只支持 application/pdf 与 text/plain：" + mimeType, provider);
			}

			documentBuilder.source(FileDocumentSource.of(contentPart.getFileId()));
		} else if (!isPdf) {
			throw CommonLlmException.of(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "Anthropic 的 base64 与 url 文件只支持 application/pdf：" + mimeType, provider);
		} else if (contentPart.getUrl() != null) {
			documentBuilder.source(UrlPdfSource.of(contentPart.getUrl()));
		} else {
			documentBuilder.source(Base64PdfSource.of(contentPart.getBase64()));
		}

		if (contentPart.getCacheControl() != null) {
			documentBuilder.cacheControl(buildCacheControl(contentPart.getCacheControl()));
		}

		return ContentBlockParam.ofDocument(documentBuilder.build());
	}

	private static void appendToolResults(Message message, List<ContentBlockParam> pendingToolResults, String provider) {
		for (ContentPart contentPart : message.getContentParts()) {
			if (contentPart.getType() != ContentPartType.TOOL_RESULT) {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "tool 消息只能包含 tool_result", provider);
			}

			ToolResultBlockParam.Builder resultBuilder = ToolResultBlockParam.builder().toolUseId(contentPart.getToolCallId()).content(contentPart.getContent());

			if (contentPart.isError()) {
				resultBuilder.isError(true);
			}

			if (contentPart.getCacheControl() != null) {
				resultBuilder.cacheControl(buildCacheControl(contentPart.getCacheControl()));
			}

			pendingToolResults.add(ContentBlockParam.ofToolResult(resultBuilder.build()));
		}
	}

	private static void flushToolResults(MessageCreateParams.Builder builder, List<ContentBlockParam> pendingToolResults) {
		if (pendingToolResults.isEmpty()) {
			return;
		}

		builder.addMessage(MessageParam.ofUserOfContentBlockParams(new ArrayList<>(pendingToolResults)));
		pendingToolResults.clear();
	}

	private static Tool buildTool(ToolDefinition tool) {
		Tool.InputSchema.Builder schemaBuilder = Tool.InputSchema.builder();

		for (Map.Entry<String, Object> schemaEntry : tool.getParameters().entrySet()) {
			String key = schemaEntry.getKey();

			if ("type".equals(key)) {
				continue;
			}

			if ("properties".equals(key) && schemaEntry.getValue() instanceof Map) {
				Tool.InputSchema.Properties.Builder propertiesBuilder = Tool.InputSchema.Properties.builder();

				for (Map.Entry<?, ?> propertyEntry : ((Map<?, ?>) schemaEntry.getValue()).entrySet()) {
					propertiesBuilder.putAdditionalProperty(String.valueOf(propertyEntry.getKey()), JsonValue.from(propertyEntry.getValue()));
				}

				schemaBuilder.properties(propertiesBuilder.build());
			} else if ("required".equals(key) && schemaEntry.getValue() instanceof List) {
				List<String> requiredFields = new ArrayList<>();

				for (Object requiredField : (List<?>) schemaEntry.getValue()) {
					requiredFields.add(String.valueOf(requiredField));
				}

				schemaBuilder.required(requiredFields);
			} else {
				schemaBuilder.putAdditionalProperty(key, JsonValue.from(schemaEntry.getValue()));
			}
		}

		Tool.Builder toolBuilder = Tool.builder().name(tool.getName()).inputSchema(schemaBuilder.build());

		if (tool.getDescription() != null) {
			toolBuilder.description(tool.getDescription());
		}

		if (tool.getCacheControl() != null) {
			toolBuilder.cacheControl(buildCacheControl(tool.getCacheControl()));
		}

		return toolBuilder.build();
	}

	private static void applyToolChoice(MessageCreateParams.Builder builder, ToolChoice toolChoice) {
		if (toolChoice == null) {
			return;
		}

		if (toolChoice.getType() == ToolChoiceType.AUTO) {
			builder.toolChoice(ToolChoiceAuto.builder().build());
		} else if (toolChoice.getType() == ToolChoiceType.NONE) {
			builder.toolChoice(ToolChoiceNone.builder().build());
		} else if (toolChoice.getType() == ToolChoiceType.REQUIRED) {
			builder.toolChoice(ToolChoiceAny.builder().build());
		} else {
			builder.toolChoice(ToolChoiceTool.of(toolChoice.getName()));
		}
	}

	/**
	 * output_config 按子键合并：本库写入 effort 与 format，providerOptions 中的其余子键原样合并
	 */
	private static void applyOutputConfig(MessageCreateParams.Builder builder, ModelRequest request, Map<String, Object> remainingBody, String provider) {
		OutputConfig.Builder outputConfigBuilder = OutputConfig.builder();
		Set<String> ownedSubKeys = new HashSet<>();
		ReasoningEffort effort = request.hasReasoning() ? request.getReasoning().getEffort() : null;

		if (effort == ReasoningEffort.MINIMAL) {
			throw CommonLlmException.of(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "Anthropic 不支持 reasoning.effort=minimal", provider);
		}

		if (effort != null && effort != ReasoningEffort.NONE) {
			outputConfigBuilder.effort(OutputConfig.Effort.of(effort.getValue()));
			ownedSubKeys.add(EFFORT_SUB_KEY);
		}

		ResponseFormat responseFormat = request.getResponseFormat();

		if (responseFormat != null && responseFormat.isJsonSchema()) {
			Map<String, JsonValue> schemaProperties = new LinkedHashMap<>();

			for (Map.Entry<String, Object> schemaEntry : responseFormat.getSchema().entrySet()) {
				schemaProperties.put(schemaEntry.getKey(), JsonValue.from(schemaEntry.getValue()));
			}

			JsonOutputFormat.Schema schema = JsonOutputFormat.Schema.builder().putAllAdditionalProperties(schemaProperties).build();
			outputConfigBuilder.format(JsonOutputFormat.builder().schema(schema).build());
			ownedSubKeys.add(FORMAT_SUB_KEY);
		}

		Map<String, Object> extraOutputConfig = ProviderOptionsMerger.takeNestedOptions(remainingBody, OUTPUT_CONFIG_FIELD, ownedSubKeys, provider);

		for (Map.Entry<String, Object> extraEntry : extraOutputConfig.entrySet()) {
			outputConfigBuilder.putAdditionalProperty(extraEntry.getKey(), JsonValue.from(extraEntry.getValue()));
		}

		if (!ownedSubKeys.isEmpty() || !extraOutputConfig.isEmpty()) {
			builder.outputConfig(outputConfigBuilder.build());
		}
	}

	/**
	 * 映射 thinking：none 为 disabled，budgetTokens 为 enabled；includeContent 加 display=summarized，没有 thinking 对象时使用 adaptive
	 */
	private static void applyThinking(MessageCreateParams.Builder builder, ModelRequest request, String provider) {
		if (!request.hasReasoning()) {
			return;
		}

		Reasoning reasoning = request.getReasoning();

		if (reasoning.getEffort() == ReasoningEffort.NONE) {
			builder.thinking(ThinkingConfigDisabled.builder().build());
			return;
		}

		if (reasoning.getBudgetTokens() != null) {
			ThinkingConfigEnabled.Builder enabledBuilder = ThinkingConfigEnabled.builder().budgetTokens(reasoning.getBudgetTokens());

			if (reasoning.shouldIncludeContent()) {
				enabledBuilder.display(ThinkingConfigEnabled.Display.SUMMARIZED);
			}

			builder.thinking(enabledBuilder.build());
			return;
		}

		if (reasoning.shouldIncludeContent()) {
			builder.thinking(ThinkingConfigAdaptive.builder().display(ThinkingConfigAdaptive.Display.SUMMARIZED).build());
		}
	}

	private static Map<String, JsonValue> parseArguments(String arguments, String provider) {
		Map<String, JsonValue> input = new LinkedHashMap<>();

		if (arguments == null || arguments.isBlank()) {
			return input;
		}

		Map<String, Object> parsedArguments;

		try {
			parsedArguments = JsonSupport.parseMap(arguments);
		} catch (JsonProcessingException exception) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "tool_call.arguments 不是合法的 JSON 对象", provider);
		}

		for (Map.Entry<String, Object> argumentEntry : parsedArguments.entrySet()) {
			input.put(argumentEntry.getKey(), JsonValue.from(argumentEntry.getValue()));
		}

		return input;
	}
}
