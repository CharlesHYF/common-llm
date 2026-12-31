package io.github.charleshyf.commonllm.providers.openai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.openai.client.OpenAIClient;
import com.openai.core.JsonValue;
import com.openai.core.RequestOptions;
import com.openai.core.http.HttpResponseFor;
import com.openai.core.http.StreamResponse;
import com.openai.models.FunctionDefinition;
import com.openai.models.FunctionParameters;
import com.openai.models.ReasoningEffort;
import com.openai.models.ResponseFormatJsonSchema;
import com.openai.models.chat.completions.ChatCompletion;
import com.openai.models.chat.completions.ChatCompletionAssistantMessageParam;
import com.openai.models.chat.completions.ChatCompletionChunk;
import com.openai.models.chat.completions.ChatCompletionContentPart;
import com.openai.models.chat.completions.ChatCompletionContentPartImage;
import com.openai.models.chat.completions.ChatCompletionContentPartText;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.chat.completions.ChatCompletionFunctionTool;
import com.openai.models.chat.completions.ChatCompletionMessageFunctionToolCall;
import com.openai.models.chat.completions.ChatCompletionNamedToolChoice;
import com.openai.models.chat.completions.ChatCompletionStreamOptions;
import com.openai.models.chat.completions.ChatCompletionSystemMessageParam;
import com.openai.models.chat.completions.ChatCompletionToolChoiceOption;
import com.openai.models.chat.completions.ChatCompletionToolMessageParam;
import com.openai.models.chat.completions.ChatCompletionUserMessageParam;
import io.github.charleshyf.commonllm.core.CommonLlmException;
import io.github.charleshyf.commonllm.core.ContentPart;
import io.github.charleshyf.commonllm.core.ContentPartType;
import io.github.charleshyf.commonllm.core.ErrorCategory;
import io.github.charleshyf.commonllm.core.ErrorInfo;
import io.github.charleshyf.commonllm.core.FinishReason;
import io.github.charleshyf.commonllm.core.JsonSupport;
import io.github.charleshyf.commonllm.core.Message;
import io.github.charleshyf.commonllm.core.MessageRole;
import io.github.charleshyf.commonllm.core.ModelEventEmitter;
import io.github.charleshyf.commonllm.core.ModelRequest;
import io.github.charleshyf.commonllm.core.ModelResponse;
import io.github.charleshyf.commonllm.core.ModelStreamSource;
import io.github.charleshyf.commonllm.core.Reasoning;
import io.github.charleshyf.commonllm.core.ResponseFormat;
import io.github.charleshyf.commonllm.core.ToolCall;
import io.github.charleshyf.commonllm.core.ToolChoice;
import io.github.charleshyf.commonllm.core.ToolChoiceType;
import io.github.charleshyf.commonllm.core.ToolDefinition;
import io.github.charleshyf.commonllm.core.Usage;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * OpenAI Chat Completions 的请求组装、响应解析与流式映射
 * 创建日期：2026-11-16
 * 修改日期：2026-12-31
 */
final class OpenAiChatApi {

	static final Set<String> MAPPED_FIELDS = Set.of("model", "messages", "temperature", "max_completion_tokens", "tools", "tool_choice", "response_format", "stream", "stream_options");

	private static final String REASONING_EFFORT_FIELD = "reasoning_effort";
	private static final String REASONING_CONTENT_FIELD = "reasoning_content";

	private OpenAiChatApi() {
	}

	/**
	 * 返回本次请求的已映射字段，reasoning 非空时 reasoning_effort 也算已映射字段
	 */
	static Set<String> resolveMappedFields(ModelRequest request) {
		Set<String> mappedFields = new HashSet<>(MAPPED_FIELDS);

		if (request.hasReasoning()) {
			mappedFields.add(REASONING_EFFORT_FIELD);
		}

		return mappedFields;
	}

	/**
	 * 把统一请求组装为 ChatCompletionCreateParams，system 消息保留为 system 角色
	 */
	static ChatCompletionCreateParams buildParams(ModelRequest request, String model, Map<String, Object> extraBody, boolean isStreaming, String provider) {
		ChatCompletionCreateParams.Builder builder = ChatCompletionCreateParams.builder().model(model);

		for (Message message : request.getMessages()) {
			appendMessage(builder, message, provider);
		}

		if (request.getTemperature() != null) {
			builder.temperature(request.getTemperature());
		}

		if (request.getMaxOutputTokens() != null) {
			builder.maxCompletionTokens(request.getMaxOutputTokens());
		}

		for (ToolDefinition tool : request.getTools()) {
			FunctionParameters parameters = FunctionParameters.builder().putAllAdditionalProperties(OpenAiSupport.toJsonValueMap(tool.getParameters())).build();
			FunctionDefinition.Builder functionBuilder = FunctionDefinition.builder().name(tool.getName()).parameters(parameters);

			if (tool.getDescription() != null) {
				functionBuilder.description(tool.getDescription());
			}

			builder.addTool(ChatCompletionFunctionTool.builder().function(functionBuilder.build()).build());
		}

		applyToolChoice(builder, request.getToolChoice());
		applyResponseFormat(builder, request.getResponseFormat());
		applyReasoning(builder, request, provider);

		// 流式请求附带 include_usage，末尾 chunk 才会带回用量
		if (isStreaming) {
			builder.streamOptions(ChatCompletionStreamOptions.builder().includeUsage(true).build());
		}

		for (Map.Entry<String, Object> extraEntry : extraBody.entrySet()) {
			builder.putAdditionalBodyProperty(extraEntry.getKey(), JsonValue.from(extraEntry.getValue()));
		}

		return builder.build();
	}

	/**
	 * 同步调用并映射响应，requestId 取响应头 x-request-id
	 */
	static ModelResponse generate(OpenAIClient client, ChatCompletionCreateParams params, RequestOptions requestOptions, String provider, String traceId, boolean shouldIncludeRaw) {
		try (HttpResponseFor<ChatCompletion> rawResponse = client.chat().completions().withRawResponse().create(params, requestOptions)) {
			String requestId = OpenAiSupport.readRequestId(rawResponse.headers());
			// SDK 解析枚举时会把空对象转成空值，先读取原始字段类型。
			JsonNode completionNode = JsonSupport.mapper().readTree(rawResponse.body());
			if (completionNode == null || !completionNode.isObject()) {
				throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "模型响应必须为对象", provider);
			}

			return mapCompletion(provider, completionNode, requestId, traceId, shouldIncludeRaw);
		} catch (JsonProcessingException exception) {
			throw new CommonLlmException(ErrorInfo.builder(ErrorCategory.PROVIDER_ERROR, "模型响应不是有效的 JSON").provider(provider).cause(exception).build(), exception);
		} catch (IOException exception) {
			ErrorCategory category = exception instanceof InterruptedIOException ? ErrorCategory.TIMEOUT : ErrorCategory.NETWORK_ERROR;
			throw new CommonLlmException(ErrorInfo.builder(category, "读取模型响应失败").provider(provider).retriable(true).cause(exception).build(), exception);
		} catch (RuntimeException exception) {
			throw OpenAiSupport.mapException(exception, provider);
		}
	}

	static ModelStreamSource stream(OpenAIClient client, ChatCompletionCreateParams params, RequestOptions requestOptions, String provider, String traceId) {
		return new ChatStreamSource(client, params, requestOptions, provider, traceId);
	}

	/**
	 * 按契约规则映射 Chat Completions 完整响应，只取第一个 choice
	 */
	static ModelResponse mapCompletion(String provider, JsonNode completionNode, String requestId, String traceId, boolean shouldIncludeRaw) {
		List<ContentPart> contentParts = new ArrayList<>();
		JsonNode choicesNode = completionNode.get("choices");
		if (choicesNode == null || !choicesNode.isArray() || choicesNode.isEmpty()) {
			throw new CommonLlmException(ErrorInfo.builder(ErrorCategory.PROVIDER_ERROR, "Chat Completions 响应没有 choices")
				.provider(provider)
				.requestId(requestId)
				.build());
		}

		JsonNode choiceNode = choicesNode.get(0);
		validateChatHeader(completionNode, provider);
		validateChatChoice(choiceNode, provider);
		JsonNode messageNode = JsonSupport.fieldOrNull(choiceNode, "message");
		String content = JsonSupport.textOrNull(messageNode, "content");
		String reasoningContent = JsonSupport.textOrNull(messageNode, REASONING_CONTENT_FIELD);

		if (reasoningContent != null && !reasoningContent.isEmpty()) {
			contentParts.add(ContentPart.reasoning(null, reasoningContent, null, false));
		}

		if (content != null && !content.isEmpty()) {
			contentParts.add(ContentPart.text(content));
		}

		JsonNode toolCallsNode = JsonSupport.fieldOrNull(messageNode, "tool_calls");

		if (toolCallsNode != null && !toolCallsNode.isNull() && !toolCallsNode.isArray()) {
			throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "工具调用列表无效", provider);
		}

		if (toolCallsNode != null && toolCallsNode.isArray()) {
			Set<String> ids = new HashSet<>();
			for (JsonNode toolCallNode : toolCallsNode) {
				if (!isValidTool(toolCallNode)) {
					throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "工具调用或参数类型无效", provider);
				}

				JsonNode functionNode = toolCallNode.get("function");
				String arguments = JsonSupport.textOrNull(functionNode, "arguments");
				String id = JsonSupport.textOrNull(toolCallNode, "id");
				String name = JsonSupport.textOrNull(functionNode, "name");
				if (!toolCallNode.path("id").isTextual() || !toolCallNode.path("function").path("name").isTextual() || ToolCall.isBlankField(id) || ToolCall.isBlankField(name) || !ids.add(id)) {
					throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "工具调用标识重复或标识、名称为空", provider);
				}

				contentParts.add(ContentPart.toolCall(id, name, arguments == null ? "" : arguments));
			}
		}

		String vendorFinishReason = JsonSupport.textOrNull(choiceNode, "finish_reason");
		Usage usage = OpenAiSupport.mapChatUsage(completionNode.get("usage"));
		Map<String, Object> rawResponse = shouldIncludeRaw ? JsonSupport.toMap(completionNode) : null;
		return new ModelResponse(provider, JsonSupport.textOrNull(completionNode, "model"), JsonSupport.textOrNull(completionNode, "id"), contentParts, mapFinishReason(vendorFinishReason), vendorFinishReason, usage, traceId, requestId, rawResponse, JsonSupport.textOrNull(completionNode, "service_tier"));
	}

	static FinishReason mapFinishReason(String vendorFinishReason) {
		if ("stop".equals(vendorFinishReason)) {
			return FinishReason.STOP;
		}

		if ("length".equals(vendorFinishReason)) {
			return FinishReason.LENGTH;
		}

		if ("tool_calls".equals(vendorFinishReason) || "function_call".equals(vendorFinishReason)) {
			return FinishReason.TOOL_CALLS;
		}

		if ("content_filter".equals(vendorFinishReason)) {
			return FinishReason.CONTENT_FILTER;
		}

		return FinishReason.OTHER;
	}

	private static void appendMessage(ChatCompletionCreateParams.Builder builder, Message message, String provider) {
		// 没有非空文本的 system 消息不发送
		if (message.getRole() == MessageRole.SYSTEM) {
			String systemText = message.joinText();

			if (!systemText.isEmpty()) {
				builder.addMessage(ChatCompletionSystemMessageParam.builder().content(systemText).build());
			}

			return;
		}

		if (message.getRole() == MessageRole.TOOL) {
			for (ContentPart contentPart : message.getContentParts()) {
				if (contentPart.getType() != ContentPartType.TOOL_RESULT) {
					throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "tool 消息只能包含 tool_result", provider);
				}

				builder.addMessage(ChatCompletionToolMessageParam.builder().toolCallId(contentPart.getToolCallId()).content(contentPart.getContent()).build());
			}

			return;
		}

		if (message.getRole() == MessageRole.ASSISTANT) {
			appendAssistantMessage(builder, message, provider);
			return;
		}

		List<ChatCompletionContentPart> userParts = new ArrayList<>();

		for (ContentPart contentPart : message.getContentParts()) {
			if (contentPart.getType() == ContentPartType.TEXT) {
				userParts.add(ChatCompletionContentPart.ofText(ChatCompletionContentPartText.builder().text(contentPart.getText()).build()));
			} else if (contentPart.getType() == ContentPartType.IMAGE) {
				ChatCompletionContentPartImage.ImageUrl imageUrl = ChatCompletionContentPartImage.ImageUrl.builder().url(buildImageUrl(contentPart)).build();
				userParts.add(ChatCompletionContentPart.ofImageUrl(ChatCompletionContentPartImage.builder().imageUrl(imageUrl).build()));
			} else if (contentPart.getType() == ContentPartType.FILE) {
				userParts.add(ChatCompletionContentPart.ofFile(buildFilePart(contentPart, provider)));
			} else {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "user 消息不支持 " + contentPart.getType().getValue() + " 内容", provider);
			}
		}

		builder.addMessage(ChatCompletionUserMessageParam.builder().contentOfArrayOfContentParts(userParts).build());
	}

	private static void appendAssistantMessage(ChatCompletionCreateParams.Builder builder, Message message, String provider) {
		ChatCompletionAssistantMessageParam.Builder assistantBuilder = ChatCompletionAssistantMessageParam.builder();
		String text = message.joinText();
		StringBuilder reasoningContent = new StringBuilder();
		boolean hasReasoningContent = false;

		if (!text.isEmpty()) {
			assistantBuilder.content(text);
		}

		for (ContentPart contentPart : message.getContentParts()) {
			if (contentPart.getType() == ContentPartType.TOOL_CALL) {
				ChatCompletionMessageFunctionToolCall.Function function = ChatCompletionMessageFunctionToolCall.Function.builder().name(contentPart.getName()).arguments(contentPart.getArguments()).build();
				assistantBuilder.addToolCall(ChatCompletionMessageFunctionToolCall.builder().id(contentPart.getId()).function(function).build());
			} else if (contentPart.getType() == ContentPartType.REASONING) {
				// 只回传带文本的 reasoning part，SDK 参数没有 reasoning_content 字段，经附加属性发送
				if (contentPart.getText() != null) {
					reasoningContent.append(contentPart.getText());
					hasReasoningContent = true;
				}
			} else if (contentPart.getType() != ContentPartType.TEXT) {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "assistant 消息不支持 " + contentPart.getType().getValue() + " 内容", provider);
			}
		}

		if (hasReasoningContent) {
			assistantBuilder.putAdditionalProperty(REASONING_CONTENT_FIELD, JsonValue.from(reasoningContent.toString()));
		}

		builder.addMessage(assistantBuilder.build());
	}

	private static String buildImageUrl(ContentPart contentPart) {
		if (contentPart.getUrl() != null) {
			return contentPart.getUrl();
		}

		return "data:" + contentPart.getMimeType() + ";base64," + contentPart.getBase64();
	}

	/**
	 * Chat Completions 只接受 PDF 的 base64 与 fileId，filename 只在 base64 时发送且必须非空
	 */
	private static ChatCompletionContentPart.File buildFilePart(ContentPart contentPart, String provider) {
		if (contentPart.getUrl() != null) {
			throw CommonLlmException.of(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "OpenAI Chat Completions 不支持 url 文件来源", provider);
		}

		if (!"application/pdf".equals(contentPart.getMimeType())) {
			throw CommonLlmException.of(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "OpenAI Chat Completions 的文件只支持 application/pdf：" + contentPart.getMimeType(), provider);
		}

		ChatCompletionContentPart.File.FileObject.Builder fileBuilder = ChatCompletionContentPart.File.FileObject.builder();

		if (contentPart.getBase64() != null) {
			fileBuilder.fileData("data:" + contentPart.getMimeType() + ";base64," + contentPart.getBase64());
			fileBuilder.filename(OpenAiResponsesApi.validateBase64Filename(contentPart, provider));
		} else {
			fileBuilder.fileId(contentPart.getFileId());
		}

		return ChatCompletionContentPart.File.builder().file(fileBuilder.build()).build();
	}

	private static void applyToolChoice(ChatCompletionCreateParams.Builder builder, ToolChoice toolChoice) {
		if (toolChoice == null) {
			return;
		}

		if (toolChoice.getType() == ToolChoiceType.AUTO) {
			builder.toolChoice(ChatCompletionToolChoiceOption.Auto.AUTO);
		} else if (toolChoice.getType() == ToolChoiceType.NONE) {
			builder.toolChoice(ChatCompletionToolChoiceOption.Auto.NONE);
		} else if (toolChoice.getType() == ToolChoiceType.REQUIRED) {
			builder.toolChoice(ChatCompletionToolChoiceOption.Auto.REQUIRED);
		} else {
			ChatCompletionNamedToolChoice.Function function = ChatCompletionNamedToolChoice.Function.builder().name(toolChoice.getName()).build();
			builder.toolChoice(ChatCompletionNamedToolChoice.builder().function(function).build());
		}
	}

	/**
	 * 映射 reasoning：effort 写入 reasoning_effort，budgetTokens 与 includeContent=true 没有对应参数
	 */
	private static void applyReasoning(ChatCompletionCreateParams.Builder builder, ModelRequest request, String provider) {
		if (!request.hasReasoning()) {
			return;
		}

		Reasoning reasoning = request.getReasoning();

		if (reasoning.getBudgetTokens() != null) {
			throw CommonLlmException.of(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "OpenAI Chat Completions 不支持 reasoning.budgetTokens", provider);
		}

		if (reasoning.shouldIncludeContent()) {
			throw CommonLlmException.of(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "OpenAI Chat Completions 不支持 reasoning.includeContent", provider);
		}

		if (reasoning.getEffort() != null) {
			builder.reasoningEffort(ReasoningEffort.of(reasoning.getEffort().getValue()));
		}
	}

	private static void applyResponseFormat(ChatCompletionCreateParams.Builder builder, ResponseFormat responseFormat) {
		if (responseFormat == null || !responseFormat.isJsonSchema()) {
			return;
		}

		ResponseFormatJsonSchema.JsonSchema.Schema schema = ResponseFormatJsonSchema.JsonSchema.Schema.builder().putAllAdditionalProperties(OpenAiSupport.toJsonValueMap(responseFormat.getSchema())).build();
		ResponseFormatJsonSchema.JsonSchema.Builder schemaBuilder = ResponseFormatJsonSchema.JsonSchema.builder().name(responseFormat.getName()).schema(schema);

		if (responseFormat.getStrict() != null) {
			schemaBuilder.strict(responseFormat.getStrict());
		}

		builder.responseFormat(ResponseFormatJsonSchema.builder().jsonSchema(schemaBuilder.build()).build());
	}

	/**
	 * Chat Completions 流式事件来源，流结束后发出用量与完成事件
	 */
	private static final class ChatStreamSource implements ModelStreamSource {

		private final OpenAIClient client;
		private final ChatCompletionCreateParams params;
		private final RequestOptions requestOptions;
		private final String provider;
		private final String traceId;
		private final StringBuilder textBuilder = new StringBuilder();
		private final StringBuilder reasoningBuilder = new StringBuilder();
		private final Set<String> assignedIds = new HashSet<>();
		private final Map<Integer, PendingToolCall> toolCalls = new LinkedHashMap<>();
		private HttpResponseFor<StreamResponse<ChatCompletionChunk>> rawResponse;
		private StreamResponse<ChatCompletionChunk> streamResponse;
		private Iterator<ChatCompletionChunk> vendorChunks;
		private String requestId;
		private String model;
		private String responseId;
		private boolean hasStarted;
		private String vendorFinishReason;
		private Usage usage;
		private String actualTier;

		private ChatStreamSource(OpenAIClient client, ChatCompletionCreateParams params, RequestOptions requestOptions, String provider, String traceId) {
			this.client = client;
			this.params = params;
			this.requestOptions = requestOptions;
			this.provider = provider;
			this.traceId = traceId;
		}

		@Override
		public boolean readNext(ModelEventEmitter emitter) {
			try {
				if (vendorChunks == null) {
					rawResponse = client.chat().completions().withRawResponse().createStreaming(params, requestOptions);
					requestId = OpenAiSupport.readRequestId(rawResponse.headers());
					emitter.recordRequestId(requestId);
					streamResponse = rawResponse.parse();
					// SDK 流式响应只提供 Stream 接口，这里仅取迭代器逐个读取 chunk
					vendorChunks = streamResponse.stream().iterator(); // check-ignore
				}

				if (!vendorChunks.hasNext()) {
					emitFinalEvents(emitter);
					return false;
				}

				handleChunk(OpenAiSupport.toNode(vendorChunks.next()), emitter);
				return true;
			} catch (CommonLlmException exception) {
				throw exception;
			} catch (RuntimeException exception) {
				throw OpenAiSupport.mapException(exception, provider);
			}
		}

		private void handleChunk(JsonNode chunkNode, ModelEventEmitter emitter) {
			if (chunkNode.hasNonNull("service_tier")) {
				actualTier = JsonSupport.textOrNull(chunkNode, "service_tier");
			}

			validateChatHeader(chunkNode, provider);
			if (!hasStarted) {
				hasStarted = true;
				model = JsonSupport.textOrNull(chunkNode, "model");
				responseId = JsonSupport.textOrNull(chunkNode, "id");
				emitter.emitStarted(model, responseId);
			}

			JsonNode usageNode = JsonSupport.fieldOrNull(chunkNode, "usage");

			if (usageNode != null && usageNode.isObject()) {
				usage = OpenAiSupport.mapChatUsage(usageNode);
				emitter.getExecution().recordUsage(usage);
			}

			JsonNode choicesNode = chunkNode.get("choices");

			if (choicesNode == null || choicesNode.isNull()) {
				return;
			}

			Set<Integer> indexes = new HashSet<>();
			for (JsonNode choiceNode : choicesNode) {
				validateChatChoice(choiceNode, provider);
				if (!indexes.add(choiceNode.path("index").asInt())) {
					throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "模型候选序号重复", provider);
				}
			}

			for (JsonNode choiceNode : choicesNode) {
				if (choiceNode.path("index").asInt() == 0) {
					handleChoice(choiceNode, emitter);
				}
			}
		}

		private void handleChoice(JsonNode choiceNode, ModelEventEmitter emitter) {
			JsonNode deltaNode = JsonSupport.fieldOrNull(choiceNode, "delta");
			if (vendorFinishReason != null) {
				if (!choiceNode.path("finish_reason").asText("").isBlank()) {
					throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "模型候选重复结束", provider);
				}

				if (deltaNode != null) {
					for (JsonNode value : deltaNode) {
						if (!value.isNull() && !(value.isTextual() && value.textValue().isEmpty())) {
							throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "模型候选结束后仍有响应", provider);
						}
					}
				}

				return;
			}

			String reasoningContent = JsonSupport.textOrNull(deltaNode, REASONING_CONTENT_FIELD);

			if (reasoningContent != null && !reasoningContent.isEmpty()) {
				reasoningBuilder.append(reasoningContent);
				emitter.emitReasoningDelta(reasoningContent);
			}

			String content = JsonSupport.textOrNull(deltaNode, "content");

			if (content != null && !content.isEmpty()) {
				textBuilder.append(content);
				emitter.emitTextDelta(content);
			}

			JsonNode toolDeltas = JsonSupport.fieldOrNull(deltaNode, "tool_calls");

			if (toolDeltas != null && !toolDeltas.isNull() && !toolDeltas.isArray()) {
				throw invalidTool("工具调用列表无效", false);
			}

			if (toolDeltas != null && toolDeltas.isArray()) {
				for (JsonNode toolDelta : toolDeltas) {
					if (!isValidTool(toolDelta)) {
						throw invalidTool("工具调用或参数类型无效", false);
					}

					JsonNode indexNode = toolDelta.path("index");
					if (toolDelta.hasNonNull("index") && (!indexNode.isNumber() || !indexNode.canConvertToExactIntegral() || !indexNode.canConvertToInt() || indexNode.intValue() < 0)) {
						throw invalidTool("工具调用序号无效", false);
					}

					JsonNode function = toolDelta.path("function");
					if ((toolDelta.hasNonNull("id") && !toolDelta.path("id").isTextual()) || (function.hasNonNull("name") && !function.path("name").isTextual())) {
						throw invalidTool("工具调用标识或名称类型无效", false);
					}

					int toolIndex = indexNode.asInt();
					JsonNode functionNode = JsonSupport.fieldOrNull(toolDelta, "function");
					String toolCallId = JsonSupport.textOrNull(toolDelta, "id");
					String toolName = JsonSupport.textOrNull(functionNode, "name");
					String argumentsDelta = JsonSupport.textOrNull(functionNode, "arguments");
					String safeDelta = argumentsDelta == null ? "" : argumentsDelta;
					PendingToolCall toolCall = toolCalls.computeIfAbsent(toolIndex, index -> new PendingToolCall(toolCalls.size()));
					boolean wasReady = toolCall.isReady();
					if (toolCallId != null && !toolCallId.isEmpty()) {
						if (toolCall.toolCallId != null && !toolCall.toolCallId.equals(toolCallId)) {
							throw invalidTool("同一工具调用的标识冲突", false);
						}

						toolCall.toolCallId = toolCallId;
					}

					if (toolName != null && !toolName.isEmpty()) {
						if (toolCall.toolName != null && !toolCall.toolName.equals(toolName)) {
							throw invalidTool("同一工具调用的名称冲突", false);
						}

						toolCall.toolName = toolName;
					}

					toolCall.arguments.append(safeDelta);
					if (wasReady) {
						emitter.emitToolCallDelta(toolCall.ordinal, null, null, safeDelta);
					} else if (toolCall.isReady()) {
						if (ToolCall.isBlankField(toolCall.toolCallId) || ToolCall.isBlankField(toolCall.toolName) || !assignedIds.add(toolCall.toolCallId)) {
							throw invalidTool("工具调用标识重复或标识、名称为空", false);
						}

						emitter.emitToolCallDelta(toolCall.ordinal, toolCall.toolCallId, toolCall.toolName, toolCall.arguments.toString());
					}
				}
			}

			String finishReason = JsonSupport.textOrNull(choiceNode, "finish_reason");

			if (finishReason != null && !finishReason.isBlank()) {
				vendorFinishReason = finishReason;
			}
		}

		private CommonLlmException invalidTool(String message, boolean isRetriable) {
			return new CommonLlmException(ErrorInfo.builder(ErrorCategory.PROVIDER_ERROR, message)
				.provider(provider)
				.requestId(requestId)
				.retriable(isRetriable)
				.build());
		}

		private void emitFinalEvents(ModelEventEmitter emitter) {
			if (vendorFinishReason == null || vendorFinishReason.isBlank()) {
				emitter.emitError(ErrorInfo.builder(ErrorCategory.PROVIDER_ERROR, "Chat Completions 流缺少结束原因")
					.provider(provider)
					.requestId(requestId)
					.retriable(true)
					.build());
				return;
			}

			List<ContentPart> contentParts = new ArrayList<>();

			if (reasoningBuilder.length() > 0) {
				contentParts.add(ContentPart.reasoning(null, reasoningBuilder.toString(), null, false));
			}

			if (textBuilder.length() > 0) {
				contentParts.add(ContentPart.text(textBuilder.toString()));
			}

			for (PendingToolCall toolCall : toolCalls.values()) {
				if (!toolCall.isReady()) {
					throw invalidTool("工具调用缺少标识或名称", true);
				}

				contentParts.add(ContentPart.toolCall(toolCall.toolCallId, toolCall.toolName, toolCall.arguments.toString()));
			}

			if (usage != null) {
				emitter.emitUsage(usage);
			}

			Usage finalUsage = usage == null ? Usage.empty() : usage;
			emitter.emitCompleted(new ModelResponse(provider, model, responseId, contentParts, mapFinishReason(vendorFinishReason), vendorFinishReason, finalUsage, traceId, requestId, null, actualTier));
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

	/**
	 * 流式过程中按序号累积的工具调用
	 */
	private static final class PendingToolCall {

		private final int ordinal;
		private String toolCallId;
		private String toolName;
		private final StringBuilder arguments = new StringBuilder();

		private PendingToolCall(int ordinal) {
			this.ordinal = ordinal;
		}

		private boolean isReady() {
			return toolCallId != null && toolName != null;
		}
	}

	private static void validateChatHeader(JsonNode payload, String provider) {
		if (!payload.isObject() || (payload.hasNonNull("id") && !payload.path("id").isTextual())
			|| (payload.hasNonNull("model") && !payload.path("model").isTextual())) {
			throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "响应标识或模型类型无效", provider);
		}

		JsonNode choices = payload.path("choices");
		if (payload.hasNonNull("choices") && !choices.isArray()) {
			throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "模型候选列表无效", provider);
		}

		for (JsonNode choice : choices) {
			if (choice.isNull()) {
				throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "模型候选列表无效", provider);
			}
		}

		JsonNode usage = payload.path("usage");
		validateChatCounts(usage, provider, "prompt_tokens", "completion_tokens", "total_tokens");
		validateChatCounts(usage.path("prompt_tokens_details"), provider, "cached_tokens");
		validateChatCounts(usage.path("completion_tokens_details"), provider, "reasoning_tokens");
	}

	private static void validateChatCounts(JsonNode fields, String provider, String... names) {
		if (fields.isMissingNode() || fields.isNull()) {
			return;
		}

		if (!fields.isObject()) {
			throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "模型用量必须为对象", provider);
		}

		for (String name : names) {
			JsonNode count = fields.path(name);
			if (fields.hasNonNull(name) && (!count.isNumber() || !count.canConvertToExactIntegral() || count.asDouble() < 0 || count.asDouble() > 9007199254740991L)) {
				throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "模型用量必须为非负整数", provider);
			}
		}
	}

	private static void validateChatChoice(JsonNode choice, String provider) {
		JsonNode index = choice.path("index");
		if (!choice.isObject() || (choice.hasNonNull("index") && (!index.isNumber() || !index.canConvertToExactIntegral() || !index.canConvertToInt() || index.intValue() < 0))
			|| (choice.hasNonNull("finish_reason") && !choice.path("finish_reason").isTextual())) {
			throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "候选序号或结束原因无效", provider);
		}

		for (String key : List.of("message", "delta")) {
			JsonNode message = choice.path(key);
			if (choice.hasNonNull(key) && (!message.isObject() || (message.hasNonNull("content") && !message.path("content").isTextual())
				|| (message.hasNonNull(REASONING_CONTENT_FIELD) && !message.path(REASONING_CONTENT_FIELD).isTextual()))) {
				throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "候选内容类型无效", provider);
			}
		}
	}

	private static boolean isValidTool(JsonNode tool) {
		JsonNode function = tool.path("function");
		return tool.isObject() && (!tool.hasNonNull("function") || function.isObject())
			&& (!function.hasNonNull("arguments") || function.path("arguments").isTextual());
	}
}
