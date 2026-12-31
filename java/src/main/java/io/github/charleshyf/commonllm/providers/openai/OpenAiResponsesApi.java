package io.github.charleshyf.commonllm.providers.openai;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.charleshyf.commonllm.core.HttpErrorClassifier;
import com.openai.client.OpenAIClient;
import com.openai.core.JsonValue;
import com.openai.core.RequestOptions;
import com.openai.core.http.HttpResponseFor;
import com.openai.core.http.StreamResponse;
import com.openai.models.responses.EasyInputMessage;
import com.openai.models.ReasoningEffort;
import com.openai.models.responses.FunctionTool;
import com.openai.models.responses.Response;
import com.openai.models.responses.ResponseCreateParams;
import com.openai.models.responses.ResponseFormatTextJsonSchemaConfig;
import com.openai.models.responses.ResponseFunctionToolCall;
import com.openai.models.responses.ResponseInputContent;
import com.openai.models.responses.ResponseInputFile;
import com.openai.models.responses.ResponseInputImage;
import com.openai.models.responses.ResponseInputItem;
import com.openai.models.responses.ResponseInputText;
import com.openai.models.responses.ResponseReasoningItem;
import com.openai.models.responses.ResponseStreamEvent;
import com.openai.models.responses.ResponseTextConfig;
import com.openai.models.responses.ToolChoiceFunction;
import com.openai.models.responses.ToolChoiceOptions;
import io.github.charleshyf.commonllm.core.CommonLlmException;
import io.github.charleshyf.commonllm.core.ContentPart;
import io.github.charleshyf.commonllm.core.ContentPartType;
import io.github.charleshyf.commonllm.core.ErrorCategory;
import io.github.charleshyf.commonllm.core.ErrorInfo;
import io.github.charleshyf.commonllm.core.FinishReason;
import io.github.charleshyf.commonllm.core.JsonSupport;
import io.github.charleshyf.commonllm.core.ToolCall;
import io.github.charleshyf.commonllm.core.Message;
import io.github.charleshyf.commonllm.core.MessageRole;
import io.github.charleshyf.commonllm.core.ModelEventEmitter;
import io.github.charleshyf.commonllm.core.ModelRequest;
import io.github.charleshyf.commonllm.core.ModelResponse;
import io.github.charleshyf.commonllm.core.ModelStreamSource;
import io.github.charleshyf.commonllm.core.Reasoning;
import io.github.charleshyf.commonllm.core.ResponseFormat;
import io.github.charleshyf.commonllm.core.ToolChoice;
import io.github.charleshyf.commonllm.core.ToolChoiceType;
import io.github.charleshyf.commonllm.core.ToolDefinition;
import io.github.charleshyf.commonllm.core.Usage;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * OpenAI Responses API 的请求组装、响应解析与流式映射
 * 创建日期：2026-11-16
 * 修改日期：2026-12-31
 */
final class OpenAiResponsesApi {

	static final Set<String> MAPPED_FIELDS = Set.of("model", "input", "instructions", "temperature", "max_output_tokens", "tools", "tool_choice", "text", "stream");

	private static final String REASONING_FIELD = "reasoning";
	private static final String SUMMARY_SEPARATOR = "\n\n";

	private OpenAiResponsesApi() {
	}

	/**
	 * 返回本次请求的已映射字段，reasoning 非空时 reasoning 也算已映射字段
	 */
	static Set<String> resolveMappedFields(ModelRequest request) {
		Set<String> mappedFields = new HashSet<>(MAPPED_FIELDS);

		if (request.hasReasoning()) {
			mappedFields.add(REASONING_FIELD);
		}

		return mappedFields;
	}

	/**
	 * 把统一请求组装为 ResponseCreateParams，extraBody 经 additional body properties 透传
	 */
	static ResponseCreateParams buildParams(ModelRequest request, String model, Map<String, Object> extraBody, String provider) {
		ResponseCreateParams.Builder builder = ResponseCreateParams.builder().model(model);
		List<ResponseInputItem> inputItems = new ArrayList<>();
		List<String> systemTexts = new ArrayList<>();

		for (Message message : request.getMessages()) {
			if (message.getRole() == MessageRole.SYSTEM) {
				appendSystemTexts(message, systemTexts);
				continue;
			}

			appendMessageItems(message, inputItems, provider);
		}

		// instructions 只接受字符串，全部 system text 片段按顺序用空行连接
		if (!systemTexts.isEmpty()) {
			builder.instructions(String.join("\n\n", systemTexts));
		}

		builder.inputOfResponse(inputItems);

		if (request.getTemperature() != null) {
			builder.temperature(request.getTemperature());
		}

		if (request.getMaxOutputTokens() != null) {
			builder.maxOutputTokens(request.getMaxOutputTokens());
		}

		for (ToolDefinition tool : request.getTools()) {
			FunctionTool.Parameters parameters = FunctionTool.Parameters.builder().putAllAdditionalProperties(OpenAiSupport.toJsonValueMap(tool.getParameters())).build();
			FunctionTool.Builder toolBuilder = FunctionTool.builder().name(tool.getName()).parameters(parameters).strict(false);

			if (tool.getDescription() != null) {
				toolBuilder.description(tool.getDescription());
			}

			builder.addTool(toolBuilder.build());
		}

		applyToolChoice(builder, request.getToolChoice());
		applyResponseFormat(builder, request.getResponseFormat());
		applyReasoning(builder, request, provider);

		for (Map.Entry<String, Object> extraEntry : extraBody.entrySet()) {
			builder.putAdditionalBodyProperty(extraEntry.getKey(), JsonValue.from(extraEntry.getValue()));
		}

		return builder.build();
	}

	/**
	 * 按片段顺序收集 system 消息的非空 text 片段，非 text 片段与空文本跳过
	 */
	private static void appendSystemTexts(Message message, List<String> systemTexts) {
		for (ContentPart contentPart : message.getContentParts()) {
			if (contentPart.getType() == ContentPartType.TEXT && contentPart.getText() != null && !contentPart.getText().isEmpty()) {
				systemTexts.add(contentPart.getText());
			}
		}
	}

	/**
	 * 同步调用并映射响应，requestId 取响应头 x-request-id
	 */
	static ModelResponse generate(OpenAIClient client, ResponseCreateParams params, RequestOptions requestOptions, String provider, String traceId, boolean shouldIncludeRaw) {
		try (HttpResponseFor<Response> rawResponse = client.responses().withRawResponse().create(params, requestOptions)) {
			String requestId = OpenAiSupport.readRequestId(rawResponse.headers());
			JsonNode responseNode = OpenAiSupport.toNode(rawResponse.parse());
			return mapResponse(provider, responseNode, requestId, traceId, shouldIncludeRaw);
		} catch (RuntimeException exception) {
			throw OpenAiSupport.mapException(exception, provider);
		}
	}

	/**
	 * 发起流式调用并返回事件来源，HTTP 错误在首次读取时以 error 事件结束
	 */
	static ModelStreamSource stream(OpenAIClient client, ResponseCreateParams params, RequestOptions requestOptions, String provider, String traceId, boolean shouldIncludeRaw) {
		return new ResponsesStreamSource(client, params, requestOptions, provider, traceId, shouldIncludeRaw);
	}

	/**
	 * 按契约规则映射 Responses API 的完整响应
	 */
	static ModelResponse mapResponse(String provider, JsonNode responseNode, String requestId, String traceId, boolean shouldIncludeRaw) {
		List<ContentPart> contentParts = new ArrayList<>();
		boolean hasToolCall = false;
		JsonNode outputNode = responseNode.get("output");

		if (outputNode != null && outputNode.isArray()) {
			for (JsonNode outputItem : outputNode) {
				String itemType = JsonSupport.textOrNull(outputItem, "type");

				if ("message".equals(itemType)) {
					appendOutputText(outputItem, contentParts);
				} else if ("reasoning".equals(itemType)) {
					contentParts.add(ContentPart.reasoning(JsonSupport.textOrNull(outputItem, "id"), joinSummary(outputItem), JsonSupport.textOrNull(outputItem, "encrypted_content"), false));
				} else if ("function_call".equals(itemType)) {
					hasToolCall = true;
					String arguments = outputItem.path("arguments").textValue();
					if (outputItem.hasNonNull("status") && !"completed".equals(outputItem.path("status").textValue())) {
						arguments = null;
					}

					contentParts.add(ContentPart.toolCall(outputItem.path("call_id").textValue(), outputItem.path("name").textValue(), arguments == null ? "" : arguments));
				}
			}
		}

		String status = JsonSupport.textOrNull(responseNode, "status");
		String vendorFinishReason = status;
		FinishReason finishReason = FinishReason.OTHER;

		if (hasToolCall && "completed".equals(status) && !responseNode.hasNonNull("error") && !responseNode.path("incomplete_details").hasNonNull("reason")) {
			finishReason = FinishReason.TOOL_CALLS;
		} else if ("completed".equals(status)) {
			finishReason = FinishReason.STOP;
		} else if ("incomplete".equals(status)) {
			String incompleteReason = JsonSupport.textOrNull(JsonSupport.fieldOrNull(responseNode, "incomplete_details"), "reason");
			vendorFinishReason = incompleteReason;
			finishReason = mapIncompleteReason(incompleteReason);
		}

		Usage usage = OpenAiSupport.mapResponsesUsage(responseNode.get("usage"));
		Map<String, Object> rawResponse = shouldIncludeRaw ? JsonSupport.toMap(responseNode) : null;
		return new ModelResponse(provider, JsonSupport.textOrNull(responseNode, "model"), JsonSupport.textOrNull(responseNode, "id"), contentParts, finishReason, vendorFinishReason, usage, traceId, requestId, rawResponse, JsonSupport.textOrNull(responseNode, "service_tier"));
	}

	private static FinishReason mapIncompleteReason(String incompleteReason) {
		if ("max_output_tokens".equals(incompleteReason)) {
			return FinishReason.LENGTH;
		}

		if ("content_filter".equals(incompleteReason)) {
			return FinishReason.CONTENT_FILTER;
		}

		return FinishReason.OTHER;
	}

	/**
	 * 多段 summary 以空行连接为一段文本，summary 为空时返回 null
	 */
	private static String joinSummary(JsonNode reasoningItem) {
		JsonNode summaryNode = reasoningItem.get("summary");
		List<String> summaryTexts = new ArrayList<>();

		if (summaryNode == null || !summaryNode.isArray()) {
			return null;
		}

		for (JsonNode summary : summaryNode) {
			if (!"summary_text".equals(JsonSupport.textOrNull(summary, "type"))) {
				continue;
			}

			String text = JsonSupport.textOrNull(summary, "text");
			summaryTexts.add(text == null ? "" : text);
		}

		if (summaryTexts.isEmpty()) {
			return null;
		}

		return String.join(SUMMARY_SEPARATOR, summaryTexts);
	}

	private static void appendOutputText(JsonNode messageItem, List<ContentPart> contentParts) {
		JsonNode contentNode = messageItem.get("content");

		if (contentNode == null || !contentNode.isArray()) {
			return;
		}

		for (JsonNode content : contentNode) {
			if (!"output_text".equals(JsonSupport.textOrNull(content, "type"))) {
				continue;
			}

			String text = JsonSupport.textOrNull(content, "text");
			contentParts.add(ContentPart.text(text == null ? "" : text));
		}
	}

	private static void appendMessageItems(Message message, List<ResponseInputItem> inputItems, String provider) {
		if (message.getRole() == MessageRole.TOOL) {
			for (ContentPart contentPart : message.getContentParts()) {
				if (contentPart.getType() != ContentPartType.TOOL_RESULT) {
					throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "tool 消息只能包含 tool_result", provider);
				}

				ResponseInputItem.FunctionCallOutput output = ResponseInputItem.FunctionCallOutput.builder().callId(contentPart.getToolCallId()).output(contentPart.getContent()).build();
				inputItems.add(ResponseInputItem.ofFunctionCallOutput(output));
			}

			return;
		}

		if (message.getRole() == MessageRole.ASSISTANT) {
			appendAssistantItems(message, inputItems, provider);
			return;
		}

		List<ResponseInputContent> contents = new ArrayList<>();

		for (ContentPart contentPart : message.getContentParts()) {
			if (contentPart.getType() == ContentPartType.TEXT) {
				contents.add(ResponseInputContent.ofInputText(ResponseInputText.builder().text(contentPart.getText()).build()));
			} else if (contentPart.getType() == ContentPartType.IMAGE) {
				ResponseInputImage image = ResponseInputImage.builder().detail(ResponseInputImage.Detail.AUTO).imageUrl(buildImageUrl(contentPart)).build();
				contents.add(ResponseInputContent.ofInputImage(image));
			} else if (contentPart.getType() == ContentPartType.FILE) {
				contents.add(ResponseInputContent.ofInputFile(buildInputFile(contentPart, provider)));
			} else {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, message.getRole().getValue() + " 消息不支持 " + contentPart.getType().getValue() + " 内容", provider);
			}
		}

		if (!contents.isEmpty()) {
			EasyInputMessage.Content content = EasyInputMessage.Content.ofResponseInputMessageContentList(contents);
			inputItems.add(ResponseInputItem.ofEasyInputMessage(EasyInputMessage.builder().role(EasyInputMessage.Role.USER).content(content).build()));
		}
	}

	/**
	 * 校验 base64 文件的 filename，OpenAI 缺少 filename 时返回 400，因此在本地报 CONFIG_INVALID
	 */
	static String validateBase64Filename(ContentPart contentPart, String provider) {
		String filename = contentPart.getFilename();

		if (filename == null || filename.isEmpty()) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "base64 文件必须提供非空 filename", provider);
		}

		return filename;
	}

	/**
	 * base64 转为 data URL 并只在此时发送 filename，filename 必须非空，mimeType 不在本地拦截
	 */
	private static ResponseInputFile buildInputFile(ContentPart contentPart, String provider) {
		ResponseInputFile.Builder fileBuilder = ResponseInputFile.builder();

		if (contentPart.getBase64() != null) {
			fileBuilder.fileData("data:" + contentPart.getMimeType() + ";base64," + contentPart.getBase64());
			fileBuilder.filename(validateBase64Filename(contentPart, provider));
		} else if (contentPart.getUrl() != null) {
			fileBuilder.fileUrl(contentPart.getUrl());
		} else {
			fileBuilder.fileId(contentPart.getFileId());
		}

		return fileBuilder.build();
	}

	/**
	 * assistant 消息按 part 顺序转为条目，相邻的 text 合并为一条消息，图片沿用原行为只占位不发送
	 */
	private static void appendAssistantItems(Message message, List<ResponseInputItem> inputItems, String provider) {
		StringBuilder pendingText = new StringBuilder();
		boolean hasPendingMessage = false;

		for (ContentPart contentPart : message.getContentParts()) {
			if (contentPart.getType() == ContentPartType.TEXT || contentPart.getType() == ContentPartType.IMAGE) {
				hasPendingMessage = true;

				if (contentPart.getType() == ContentPartType.TEXT && contentPart.getText() != null) {
					pendingText.append(contentPart.getText());
				}

				continue;
			}

			if (hasPendingMessage) {
				inputItems.add(buildAssistantMessageItem(pendingText.toString()));
				pendingText.setLength(0);
				hasPendingMessage = false;
			}

			if (contentPart.getType() == ContentPartType.TOOL_CALL) {
				ResponseFunctionToolCall toolCall = ResponseFunctionToolCall.builder().callId(contentPart.getId()).name(contentPart.getName()).arguments(contentPart.getArguments()).build();
				inputItems.add(ResponseInputItem.ofFunctionCall(toolCall));
			} else if (contentPart.getType() == ContentPartType.REASONING) {
				appendReasoningItem(contentPart, inputItems);
			} else {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "assistant 消息不支持 " + contentPart.getType().getValue() + " 内容", provider);
			}
		}

		if (hasPendingMessage) {
			inputItems.add(buildAssistantMessageItem(pendingText.toString()));
		}
	}

	private static ResponseInputItem buildAssistantMessageItem(String text) {
		EasyInputMessage assistantMessage = EasyInputMessage.builder().role(EasyInputMessage.Role.ASSISTANT).content(EasyInputMessage.Content.ofTextInput(text)).build();
		return ResponseInputItem.ofEasyInputMessage(assistantMessage);
	}

	/**
	 * 回传 reasoning 条目时 id 必填，缺少 id 的 reasoning part 跳过
	 */
	private static void appendReasoningItem(ContentPart contentPart, List<ResponseInputItem> inputItems) {
		if (contentPart.getId() == null) {
			return;
		}

		List<ResponseReasoningItem.Summary> summaries = new ArrayList<>();

		if (contentPart.getText() != null) {
			summaries.add(ResponseReasoningItem.Summary.builder().text(contentPart.getText()).build());
		}

		ResponseReasoningItem.Builder reasoningBuilder = ResponseReasoningItem.builder().id(contentPart.getId()).summary(summaries);

		if (contentPart.getSignature() != null) {
			reasoningBuilder.encryptedContent(contentPart.getSignature());
		}

		inputItems.add(ResponseInputItem.ofReasoning(reasoningBuilder.build()));
	}

	private static String buildImageUrl(ContentPart contentPart) {
		if (contentPart.getUrl() != null) {
			return contentPart.getUrl();
		}

		return "data:" + contentPart.getMimeType() + ";base64," + contentPart.getBase64();
	}

	private static void applyToolChoice(ResponseCreateParams.Builder builder, ToolChoice toolChoice) {
		if (toolChoice == null) {
			return;
		}

		if (toolChoice.getType() == ToolChoiceType.AUTO) {
			builder.toolChoice(ToolChoiceOptions.AUTO);
		} else if (toolChoice.getType() == ToolChoiceType.NONE) {
			builder.toolChoice(ToolChoiceOptions.NONE);
		} else if (toolChoice.getType() == ToolChoiceType.REQUIRED) {
			builder.toolChoice(ToolChoiceOptions.REQUIRED);
		} else {
			builder.toolChoice(ToolChoiceFunction.builder().name(toolChoice.getName()).build());
		}
	}

	/**
	 * 映射 reasoning：effort 写入 reasoning.effort，includeContent 写入 reasoning.summary=auto，不支持 budgetTokens
	 */
	private static void applyReasoning(ResponseCreateParams.Builder builder, ModelRequest request, String provider) {
		if (!request.hasReasoning()) {
			return;
		}

		Reasoning reasoning = request.getReasoning();

		if (reasoning.getBudgetTokens() != null) {
			throw CommonLlmException.of(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "OpenAI Responses 不支持 reasoning.budgetTokens", provider);
		}

		com.openai.models.Reasoning.Builder reasoningBuilder = com.openai.models.Reasoning.builder();

		if (reasoning.getEffort() != null) {
			reasoningBuilder.effort(ReasoningEffort.of(reasoning.getEffort().getValue()));
		}

		if (reasoning.getSummaryMode() != null) {
			reasoningBuilder.summary(com.openai.models.Reasoning.Summary.of(reasoning.getSummaryMode()));
		} else if (reasoning.shouldIncludeContent()) {
			reasoningBuilder.summary(com.openai.models.Reasoning.Summary.AUTO);
		}

		builder.reasoning(reasoningBuilder.build());
	}

	private static void applyResponseFormat(ResponseCreateParams.Builder builder, ResponseFormat responseFormat) {
		if (responseFormat == null || !responseFormat.isJsonSchema()) {
			return;
		}

		ResponseFormatTextJsonSchemaConfig.Schema schema = ResponseFormatTextJsonSchemaConfig.Schema.builder().putAllAdditionalProperties(OpenAiSupport.toJsonValueMap(responseFormat.getSchema())).build();
		ResponseFormatTextJsonSchemaConfig.Builder formatBuilder = ResponseFormatTextJsonSchemaConfig.builder().name(responseFormat.getName()).schema(schema);

		if (responseFormat.getStrict() != null) {
			formatBuilder.strict(responseFormat.getStrict());
		}

		builder.text(ResponseTextConfig.builder().format(formatBuilder.build()).build());
	}

	/**
	 * Responses API 流式事件来源
	 */
	private static final class ResponsesStreamSource implements ModelStreamSource {

		private final OpenAIClient client;
		private final ResponseCreateParams params;
		private final RequestOptions requestOptions;
		private final String provider;
		private final String traceId;
		private final boolean shouldIncludeRaw;
		private final Map<String, StringBuilder> deltas = new HashMap<>();
		private final Map<String, JsonNode> pending = new HashMap<>();
		private final Map<String, String> snapshots = new HashMap<>();
		private final Map<String, JsonNode> closed = new HashMap<>();
		private final Map<String, Integer> positions = new HashMap<>();
		private JsonNode terminal;
		private final Map<String, Integer> toolIndexes = new HashMap<>();
		private final Set<String> startedSummaries = new HashSet<>();
		private HttpResponseFor<StreamResponse<ResponseStreamEvent>> rawResponse;
		private StreamResponse<ResponseStreamEvent> streamResponse;
		private Iterator<ResponseStreamEvent> vendorEvents;
		private String requestId;

		private ResponsesStreamSource(OpenAIClient client, ResponseCreateParams params, RequestOptions requestOptions, String provider, String traceId, boolean shouldIncludeRaw) {
			this.client = client;
			this.params = params;
			this.requestOptions = requestOptions;
			this.provider = provider;
			this.traceId = traceId;
			this.shouldIncludeRaw = shouldIncludeRaw;
		}

		@Override
		public boolean readNext(ModelEventEmitter emitter) {
			try {
				if (vendorEvents == null) {
					rawResponse = client.responses().withRawResponse().createStreaming(params, requestOptions);
					requestId = OpenAiSupport.readRequestId(rawResponse.headers());
					emitter.recordRequestId(requestId);
					streamResponse = rawResponse.parse();
					// SDK 流式响应只提供 Stream 接口，这里仅取迭代器逐个读取事件
					vendorEvents = streamResponse.stream().iterator(); // check-ignore
				}

				if (!vendorEvents.hasNext()) {
					return false;
				}

				handleEvent(OpenAiSupport.toNode(vendorEvents.next()), emitter);
				return true;
			} catch (RuntimeException exception) {
				throw OpenAiSupport.mapException(exception, provider);
			}
		}

		private void handleEvent(JsonNode eventNode, ModelEventEmitter emitter) {
			String eventType = JsonSupport.textOrNull(eventNode, "type");

			if (eventNode.hasNonNull("output_index")) {
				JsonNode item = eventNode.path("item");
				String identity = item.path("id").asText(eventNode.path("item_id").asText(""));
				if (!identity.isEmpty() && (item.isMissingNode() || "function_call".equals(item.path("type").asText()))) {
					int position = eventNode.path("output_index").asInt(-1);
					if (positions.getOrDefault(identity, position) != position) {
						position = -1;
					}

					positions.put(identity, position);
				}
			}

			if ("response.created".equals(eventType)) {
				JsonNode responseNode = eventNode.get("response");
				emitter.emitStarted(JsonSupport.textOrNull(responseNode, "model"), JsonSupport.textOrNull(responseNode, "id"));
			} else if ("response.output_text.delta".equals(eventType)) {
				emitter.emitTextDelta(JsonSupport.textOrNull(eventNode, "delta"));
			} else if ("response.reasoning_summary_text.delta".equals(eventType)) {
				emitter.emitReasoningDelta(buildSummaryDelta(eventNode));
			} else if ("response.output_item.added".equals(eventType)) {
				JsonNode itemNode = eventNode.get("item");

				if ("function_call".equals(JsonSupport.textOrNull(itemNode, "type"))) {
					int toolIndex = toolIndexes.size();
					String identity = itemNode.path("id").asText("");
					if (identity.isBlank() || pending.putIfAbsent(identity, itemNode) != null || toolIndex >= 1024) {
						throw invalidArguments();
					}

					deltas.put(identity, new StringBuilder(itemNode.path("arguments").asText("")));
					toolIndexes.put(identity, toolIndex);
					String arguments = JsonSupport.textOrNull(itemNode, "arguments");
					emitter.emitToolCallDelta(toolIndex, JsonSupport.textOrNull(itemNode, "call_id"), JsonSupport.textOrNull(itemNode, "name"), arguments == null ? "" : arguments);
				}
			} else if ("response.function_call_arguments.delta".equals(eventType)) {
				String identity = eventNode.path("item_id").asText("");
				Integer toolIndex = toolIndexes.get(identity);
				if (toolIndex == null || snapshots.containsKey(identity) || closed.containsKey(identity) || deltas.get(identity).append(eventNode.path("delta").asText("")).length() > 1048576) {
					throw invalidArguments();
				}

				if (toolIndex != null) {
					emitter.emitToolCallDelta(toolIndex, null, null, JsonSupport.textOrNull(eventNode, "delta"));
				}
			} else if ("response.function_call_arguments.done".equals(eventType) || "response.output_item.done".equals(eventType)) {
				boolean isOutput = "response.output_item.done".equals(eventType);
				JsonNode row = isOutput ? eventNode.path("item") : eventNode;
				if (isOutput && !"function_call".equals(row.path("type").asText())) {
					return;
				}

				String identity = row.path(isOutput ? "id" : "item_id").asText("");
				String snapshot = row.path("arguments").asText("");
				if (identity.isBlank() || snapshot.isEmpty() || snapshot.length() > 1048576) {
					throw invalidArguments();
				}

				if (isOutput) {
					if (closed.size() >= 1024 || closed.putIfAbsent(identity, row) != null) {
						throw invalidArguments();
					}
				} else if (snapshots.size() >= 1024 || snapshots.putIfAbsent(identity, snapshot) != null) {
					throw invalidArguments();
				}
			} else if ("response.completed".equals(eventType) || "response.incomplete".equals(eventType)) {
				JsonNode responseNode = eventNode.get("response");
				terminal = responseNode;
				if (!eventType.equals("response." + responseNode.path("status").asText())) {
					throw invalidArguments();
				}

				if ("response.completed".equals(eventType) && (!pending.isEmpty() || !snapshots.isEmpty() || !closed.isEmpty())) {
					verifyCalls(responseNode);
				}

				ModelResponse response = mapResponse(provider, responseNode, requestId, traceId, shouldIncludeRaw);
				JsonNode usageNode = JsonSupport.fieldOrNull(responseNode, "usage");

				if (usageNode != null) {
					emitter.emitUsage(response.getUsage());
				}

				if (vendorEvents.hasNext()) {
					throw invalidTerminal("终态之后仍有响应事件");
				}

				emitter.emitCompleted(response);
			} else if ("response.failed".equals(eventType) || "error".equals(eventType)) {
				ErrorInfo failure = buildStreamError(eventNode);
				JsonNode failed = eventNode.path("response");
				failure.getExecution().recordTerminal(JsonSupport.textOrNull(failed, "status"), true);
				failure.getExecution().recordTier(JsonSupport.textOrNull(failed, "service_tier"));
				if (failed.hasNonNull("usage")) {
					failure.getExecution().recordUsage(OpenAiSupport.mapResponsesUsage(failed.get("usage")));
				}

				emitter.emitError(failure);
			}
		}

		private CommonLlmException invalidArguments() {
			return invalidTerminal("工具参数增量与终态不一致");
		}

		private CommonLlmException invalidTerminal(String message) {
			CommonLlmException failure = CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, message, provider);
			if (terminal != null) {
				var execution = failure.getErrorInfo().getExecution();
				execution.recordTerminal(JsonSupport.textOrNull(terminal, "status"), null);
				execution.recordTier(JsonSupport.textOrNull(terminal, "service_tier"));
				if (terminal.hasNonNull("usage")) {
					execution.recordUsage(OpenAiSupport.mapResponsesUsage(terminal.get("usage")));
				}
			}

			return failure;
		}

		private void verifyCalls(JsonNode response) {
			Set<String> seen = new HashSet<>();
			int position = -1;
			for (JsonNode row : response.path("output")) {
				position++;
				if (!"function_call".equals(row.path("type").asText())) {
					continue;
				}

				String identity = row.path("id").asText("");
				JsonNode done = closed.remove(identity);
				if (!seen.add(identity) || positions.getOrDefault(identity, position) != position ||
					done != null && (!done.path("call_id").equals(row.path("call_id")) || !done.path("name").equals(row.path("name"))
						|| done.hasNonNull("status") && !"completed".equals(done.path("status").asText()))) {
					throw invalidArguments();
				}

				JsonNode added = pending.remove(identity);
				if (added != null && (!added.path("call_id").equals(row.path("call_id")) || !added.path("name").equals(row.path("name")))) {
					throw invalidArguments();
				}

				String actual = row.path("arguments").asText("");
				for (String sample : new String[]{deltas.getOrDefault(identity, new StringBuilder()).toString(), snapshots.remove(identity), JsonSupport.textOrNull(done, "arguments")}) {
					if (sample == null || sample.isEmpty()) {
						continue;
					}

					try {
						if (!ToolCall.isValidArguments(sample) || !JsonSupport.mapper().readTree(sample).equals(JsonSupport.mapper().readTree(actual))) {
							throw invalidArguments();
						}
					} catch (java.io.IOException invalid) {
						throw invalidArguments();
					}
				}
			}

			if (!pending.isEmpty() || !snapshots.isEmpty() || !closed.isEmpty()) {
				throw invalidArguments();
			}
		}

		/**
		 * 同一条目第二段及之后的 summary 在首个非空增量前加空行，与完整响应的连接方式一致
		 */
		private String buildSummaryDelta(JsonNode eventNode) {
			String delta = JsonSupport.textOrNull(eventNode, "delta");

			if (delta == null || delta.isEmpty()) {
				return delta;
			}

			long summaryIndex = eventNode.path("summary_index").asLong();
			String summaryKey = JsonSupport.textOrNull(eventNode, "item_id") + ":" + summaryIndex;

			if (!startedSummaries.add(summaryKey) || summaryIndex == 0) {
				return delta;
			}

			return SUMMARY_SEPARATOR + delta;
		}

		private ErrorInfo buildStreamError(JsonNode eventNode) {
			JsonNode errorNode = JsonSupport.fieldOrNull(JsonSupport.fieldOrNull(eventNode, "response"), "error");

			if (errorNode == null) {
				errorNode = eventNode.has("error") ? eventNode.path("error") : eventNode;
			}

			String message = JsonSupport.textOrNull(errorNode, "message");
			return ErrorInfo.builder(HttpErrorClassifier.isQuotaError(200, errorNode) ? ErrorCategory.QUOTA_EXCEEDED : ErrorCategory.PROVIDER_ERROR, message == null ? "OpenAI 流式响应失败" : message)
				.provider(provider)
				.vendorCode(JsonSupport.textOrNull(errorNode, "code"))
				.requestId(requestId)
				.build();
		}

		@Override
		public void close() {
			if (streamResponse != null) {
				streamResponse.close();
			}

			if (rawResponse != null) {
				rawResponse.close();
			}
		}
	}
}
