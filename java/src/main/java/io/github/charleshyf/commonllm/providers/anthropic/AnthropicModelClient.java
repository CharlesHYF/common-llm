package io.github.charleshyf.commonllm.providers.anthropic;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.RequestOptions;
import com.anthropic.core.Timeout;
import com.anthropic.core.http.Headers;
import com.anthropic.core.http.HttpResponseFor;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.errors.AnthropicInvalidDataException;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.RawMessageStreamEvent;
import com.fasterxml.jackson.databind.JsonNode;
import io.github.charleshyf.commonllm.config.ProviderConfig;
import io.github.charleshyf.commonllm.core.CommonLlmException;
import io.github.charleshyf.commonllm.core.ContentPart;
import io.github.charleshyf.commonllm.core.ContentPartType;
import io.github.charleshyf.commonllm.core.ErrorCategory;
import io.github.charleshyf.commonllm.core.ErrorInfo;
import io.github.charleshyf.commonllm.core.HttpErrorClassifier;
import io.github.charleshyf.commonllm.core.JsonSupport;
import io.github.charleshyf.commonllm.core.ModelClient;
import io.github.charleshyf.commonllm.core.ModelEventEmitter;
import io.github.charleshyf.commonllm.core.ModelFeature;
import io.github.charleshyf.commonllm.core.ModelRequest;
import io.github.charleshyf.commonllm.core.ModelRequestValidator;
import io.github.charleshyf.commonllm.core.ModelResponse;
import io.github.charleshyf.commonllm.core.ModelStream;
import io.github.charleshyf.commonllm.core.ModelStreamSource;
import io.github.charleshyf.commonllm.core.ProviderCapability;
import io.github.charleshyf.commonllm.core.ProviderOptionsMerger;
import io.github.charleshyf.commonllm.core.Usage;
import io.github.charleshyf.commonllm.observability.CallLogger;
import io.github.charleshyf.commonllm.observability.IdGenerator;

import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 基于官方 Anthropic Java SDK 的 Messages API 模型客户端
 * 创建日期：2026-11-16
 * 修改日期：2026-12-31
 */
public final class AnthropicModelClient implements ModelClient {

	private static final String REQUEST_ID_HEADER = "request-id";

	private final ProviderConfig config;
	private final IdGenerator idGenerator;
	private final AnthropicClient client;
	private volatile boolean isClosed;

	public AnthropicModelClient(ProviderConfig config, IdGenerator idGenerator) {
		this.config = config;
		this.idGenerator = idGenerator;
		AnthropicOkHttpClient.Builder builder = AnthropicOkHttpClient.builder()
			.apiKey(config.getApiKey())
			.maxRetries(config.getMaxRetries())
			.timeout(Timeout.builder().connect(toDuration(config.getConnectTimeoutSeconds())).request(toDuration(config.getTimeoutSeconds())).build());

		if (config.getBaseUrl() != null) {
			builder.baseUrl(config.getBaseUrl());
		}

		this.client = builder.build();
	}

	@Override
	public ModelResponse generate(ModelRequest request) {
		String provider = config.getInstanceName();
		if (isClosed) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "客户端已关闭", provider);
		}

		String model = ModelRequestValidator.validateAndResolveModel(request, config.getDefaultModel(), provider);
		request.validateSelection(provider, model, this);
		ModelRequestValidator.validateProtocolReasoning(request.getReasoning(), provider, "anthropic");
		String traceId = ModelRequestValidator.resolveTraceId(request, idGenerator.newTraceId());
		MessageCreateParams params = buildParams(request, model);
		long startNanos = System.nanoTime();

		try (HttpResponseFor<Message> rawResponse = client.messages().withRawResponse().create(params, buildRequestOptions(request))) {
			String requestId = readRequestId(rawResponse.headers());
			ModelResponse response = AnthropicMessagesApi.mapMessage(provider, AnthropicMessagesApi.toNode(rawResponse.parse()), requestId, traceId, request.shouldIncludeRawResponse());
			CallLogger.logModelCall(provider, model, elapsedMillis(startNanos), traceId, response.getUsage(), null);
			response.getExecution().recordRequest(request.getReasoning() == null ? null : request.getReasoning().resolveTier("anthropic", request.getModelInfo(), provider));
			return response.bindOrigin(this, "anthropic");
		} catch (RuntimeException exception) {
			CommonLlmException mappedException = mapException(exception, provider);
			CallLogger.logModelCall(provider, model, elapsedMillis(startNanos), traceId, null, mappedException.getErrorInfo());
			mappedException.getErrorInfo().getExecution().recordRequest(request.getReasoning() == null ? null : request.getReasoning().resolveTier("anthropic", request.getModelInfo(), provider));
			throw mappedException;
		}
	}

	@Override
	public ModelStream stream(ModelRequest request) {
		String provider = config.getInstanceName();
		String traceId = ModelRequestValidator.resolveTraceId(request, idGenerator.newTraceId());

		try {
			if (isClosed) {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "客户端已关闭", provider);
			}

			String model = ModelRequestValidator.validateAndResolveModel(request, config.getDefaultModel(), provider);
			request.validateSelection(provider, model, this);
			ModelRequestValidator.validateProtocolReasoning(request.getReasoning(), provider, "anthropic");
			MessageCreateParams params = buildParams(request, model);
			MessagesStreamSource source = new MessagesStreamSource(params, buildRequestOptions(request), provider, traceId);
			return new ModelStream(new ModelEventEmitter(traceId, provider, this, "anthropic").withRequestTier(request.getReasoning() == null ? null : request.getReasoning().resolveTier("anthropic", request.getModelInfo(), provider)), source);
		} catch (CommonLlmException exception) {
			return ModelStream.failed(traceId, provider, exception.getErrorInfo());
		}
	}

	@Override
	public boolean supports(String feature) {
		return capability().getFeatures().contains(feature);
	}

	@Override
	public ProviderCapability capability() {
		List<String> features = new ArrayList<>();
		features.add(ModelFeature.STREAMING.getValue());
		features.add(ModelFeature.TOOL_CALLS.getValue());
		features.add(ModelFeature.STRUCTURED_OUTPUT.getValue());
		features.add(ModelFeature.VISION.getValue());
		features.add(ModelFeature.REASONING.getValue());
		features.add(ModelFeature.FILE_INPUT.getValue());
		features.add(ModelFeature.PROMPT_CACHING.getValue());
		return new ProviderCapability(config.getInstanceName(), features);
	}

	/**
	 * 返回官方 com.anthropic.client.AnthropicClient
	 */
	@Override
	public Object nativeClient() {
		return client;
	}

	@Override
	public void close() {
		isClosed = true;
		client.close();
	}

	/**
	 * max_tokens 必填：请求 maxOutputTokens 优先，其次取配置 native_options.max_tokens
	 */
	private MessageCreateParams buildParams(ModelRequest request, String model) {
		String provider = config.getInstanceName();

		// Anthropic 已弃用 temperature，anthropic-java 3.8.0 的 MessageCreateParams 也没有该字段
		if (request.getTemperature() != null) {
			throw CommonLlmException.of(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "Anthropic 不支持 temperature，如需传入请使用 providerOptions", provider);
		}

		Map<String, Object> nativeOptions = new LinkedHashMap<>(config.getNativeOptions());
		Object configuredMaxTokens = nativeOptions.remove(AnthropicMessagesApi.MAX_TOKENS_OPTION);
		Long maxTokens = request.getMaxOutputTokens();

		if (maxTokens == null && configuredMaxTokens instanceof Number) {
			maxTokens = ((Number) configuredMaxTokens).longValue();
		}

		if (maxTokens == null) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "Anthropic 需要 max_tokens：请设置 maxOutputTokens 或配置 native_options.max_tokens", provider);
		}

		Map<String, Object> extraBody = ProviderOptionsMerger.merge(nativeOptions, request.getProviderOptions(), AnthropicMessagesApi.resolveMappedFields(request), provider);
		if (request.getModelInfo() != null) {
			request.getModelInfo().validateNativeTier(extraBody, config.getInstanceName());
		}

		if (request.getReasoning() != null) {
			String tier = request.getReasoning().resolveTier("anthropic", request.getModelInfo(), provider);
			if (tier != null) {
				if (extraBody.containsKey("speed")) {
					throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "速度与原生选项冲突", provider);
				}

				extraBody.put("speed", tier);
			}
		}

		return AnthropicMessagesApi.buildParams(request, model, maxTokens, extraBody, provider);
	}

	private RequestOptions buildRequestOptions(ModelRequest request) {
		if (request.getTimeoutSeconds() == null) {
			return RequestOptions.none();
		}

		return RequestOptions.builder().timeout(Timeout.builder().connect(toDuration(config.getConnectTimeoutSeconds())).request(toDuration(request.getTimeoutSeconds())).build()).build();
	}

	private static String readRequestId(Headers headers) {
		List<String> values = headers.values(REQUEST_ID_HEADER);
		return values.isEmpty() ? null : values.get(0);
	}

	/**
	 * 把 SDK 异常映射为统一错误分类，vendorCode 取 error.type
	 */
	static CommonLlmException mapException(RuntimeException exception, String provider) {
		if (exception instanceof CommonLlmException) {
			return (CommonLlmException) exception;
		}

		if (exception instanceof AnthropicServiceException) {
			AnthropicServiceException serviceException = (AnthropicServiceException) exception;
			JsonNode errorNode = JsonSupport.fieldOrNull(AnthropicMessagesApi.toNode(serviceException.body()), "error");
			String vendorCode = JsonSupport.textOrNull(errorNode, "type");
			String vendorMessage = JsonSupport.textOrNull(errorNode, "message");
			ErrorInfo error = HttpErrorClassifier.buildError(provider, serviceException.statusCode(), vendorCode, vendorMessage, readRequestId(serviceException.headers()), "billing_error".equals(vendorCode), false, null).withRetryAfter(serviceException.headers().values("retry-after"));
			return new CommonLlmException(error, exception);
		}

		if (exception instanceof AnthropicIoException) {
			boolean isTimeout = hasTimeoutCause(exception);
			ErrorCategory category = isTimeout ? ErrorCategory.TIMEOUT : ErrorCategory.NETWORK_ERROR;
			String message = isTimeout ? "请求 Anthropic 超时" : "连接 Anthropic 失败";
			return new CommonLlmException(ErrorInfo.builder(category, message).provider(provider).retriable(true).cause(exception.getCause()).build(), exception);
		}

		if (exception instanceof AnthropicInvalidDataException) {
			return new CommonLlmException(ErrorInfo.builder(ErrorCategory.PROVIDER_ERROR, "Anthropic 响应数据不符合预期").provider(provider).cause(exception).build(), exception);
		}

		return new CommonLlmException(ErrorInfo.builder(ErrorCategory.INTERNAL_ERROR, "调用 Anthropic SDK 失败").provider(provider).cause(exception).build(), exception);
	}

	private static boolean hasTimeoutCause(Throwable throwable) {
		Throwable current = throwable;

		while (current != null) {
			if (current instanceof InterruptedIOException) {
				return true;
			}

			current = current.getCause();
		}

		return false;
	}

	private static Duration toDuration(double seconds) {
		return Duration.ofMillis(Math.round(seconds * 1000));
	}

	private static long elapsedMillis(long startNanos) {
		return Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
	}

	/**
	 * Messages API 流式事件来源，message_stop 时发出用量与完成事件
	 */
	private final class MessagesStreamSource implements ModelStreamSource {

		private final MessageCreateParams params;
		private final RequestOptions requestOptions;
		private final String provider;
		private final String traceId;
		private final Map<String, JsonNode> rawUsage = new LinkedHashMap<>();
		private final Map<Integer, PendingBlock> blocks = new TreeMap<>();
		private final Map<Integer, Integer> toolIndexes = new HashMap<>();
		private HttpResponseFor<StreamResponse<RawMessageStreamEvent>> rawResponse;
		private StreamResponse<RawMessageStreamEvent> streamResponse;
		private Iterator<RawMessageStreamEvent> vendorEvents;
		private String requestId;
		private String model;
		private String messageId;
		private String stopReason;

		private MessagesStreamSource(MessageCreateParams params, RequestOptions requestOptions, String provider, String traceId) {
			this.params = params;
			this.requestOptions = requestOptions;
			this.provider = provider;
			this.traceId = traceId;
		}

		@Override
		public boolean readNext(ModelEventEmitter emitter) {
			try {
				if (vendorEvents == null) {
					rawResponse = client.messages().withRawResponse().createStreaming(params, requestOptions);
					requestId = readRequestId(rawResponse.headers());
					emitter.recordRequestId(requestId);
					streamResponse = rawResponse.parse();
					// SDK 流式响应只提供 Stream 接口，这里仅取迭代器逐个读取事件
					vendorEvents = streamResponse.stream().iterator(); // check-ignore
				}

				if (!vendorEvents.hasNext()) {
					return false;
				}

				handleEvent(AnthropicMessagesApi.toNode(vendorEvents.next()), emitter);
				return true;
			} catch (RuntimeException exception) {
				throw mapException(exception, provider);
			}
		}

		private void handleEvent(JsonNode eventNode, ModelEventEmitter emitter) {
			String eventType = JsonSupport.textOrNull(eventNode, "type");

			if (stopReason != null && ("message_start".equals(eventType) || eventType != null && eventType.startsWith("content_block_"))) {
				throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "消息结束后仍有内容", provider);
			}

			if ("message_start".equals(eventType)) {
				JsonNode messageNode = eventNode.get("message");
				model = JsonSupport.textOrNull(messageNode, "model");
				messageId = JsonSupport.textOrNull(messageNode, "id");
				copyUsage(JsonSupport.fieldOrNull(messageNode, "usage"), false);
				emitter.getExecution().recordUsage(AnthropicMessagesApi.mapUsage(JsonSupport.toTree(rawUsage)));
				emitter.emitStarted(model, messageId);
			} else if ("content_block_start".equals(eventType)) {
				handleBlockStart(eventNode, emitter);
			} else if ("content_block_delta".equals(eventType)) {
				handleBlockDelta(eventNode, emitter);
			} else if ("content_block_stop".equals(eventType)) {
				PendingBlock block = blocks.get(eventNode.path("index").asInt());
				if (block != null) {
					if (block.isClosed) {
						throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "工具调用内容块重复结束", provider);
					}

					block.isClosed = true;
				}
			} else if ("message_delta".equals(eventType)) {
				String reason = JsonSupport.textOrNull(JsonSupport.fieldOrNull(eventNode, "delta"), "stop_reason");
				if (reason != null && !reason.isEmpty()) {
					if (stopReason != null) {
						throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "消息重复返回结束原因", provider);
					}

					stopReason = reason;
				}

				copyUsage(JsonSupport.fieldOrNull(eventNode, "usage"), true);
				emitter.getExecution().recordUsage(AnthropicMessagesApi.mapUsage(JsonSupport.toTree(rawUsage)));
			} else if ("message_stop".equals(eventType)) {
				if (vendorEvents.hasNext()) {
					throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "终态之后仍有响应事件", provider);
				}

				emitFinalEvents(emitter);
			}
		}

		private void handleBlockStart(JsonNode eventNode, ModelEventEmitter emitter) {
			JsonNode blockNode = eventNode.get("content_block");
			int blockIndex = eventNode.path("index").asInt();
			String blockType = JsonSupport.textOrNull(blockNode, "type");
			if (blocks.containsKey(blockIndex)) {
				throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "内容块序号重复", provider);
			}

			if ("text".equals(blockType)) {
				String text = JsonSupport.textOrNull(blockNode, "text");
				PendingBlock block = new PendingBlock(ContentPartType.TEXT, null, null);
				block.content.append(text == null ? "" : text);
				blocks.put(blockIndex, block);
				emitter.emitTextDelta(text);
			} else if ("thinking".equals(blockType)) {
				String thinking = JsonSupport.textOrNull(blockNode, "thinking");
				String signature = JsonSupport.textOrNull(blockNode, "signature");
				PendingBlock block = new PendingBlock(ContentPartType.REASONING, null, null);
				block.content.append(thinking == null ? "" : thinking);
				block.signature.append(signature == null ? "" : signature);
				blocks.put(blockIndex, block);
				emitter.emitReasoningDelta(thinking);
			} else if ("redacted_thinking".equals(blockType)) {
				// 已脱敏思考块在 content_block_start 中整块给出，不发增量
				PendingBlock block = new PendingBlock(ContentPartType.REASONING, null, null);
				block.isRedacted = true;
				block.redactedData = JsonSupport.textOrNull(blockNode, "data");
				blocks.put(blockIndex, block);
			} else if ("tool_use".equals(blockType)) {
				int toolIndex = toolIndexes.size();
				toolIndexes.put(blockIndex, toolIndex);
				String toolCallId = JsonSupport.textOrNull(blockNode, "id");
				String toolName = JsonSupport.textOrNull(blockNode, "name");
				if (!blockNode.path("input").isObject() || toolIndex >= 1024) {
					throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "工具输入无效", provider);
				}

				PendingBlock block = new PendingBlock(ContentPartType.TOOL_CALL, toolCallId, toolName);
				block.input = blockNode.path("input").toString();
				blocks.put(blockIndex, block);
				emitter.emitToolCallDelta(toolIndex, toolCallId, toolName, "");
			}
		}

		private void handleBlockDelta(JsonNode eventNode, ModelEventEmitter emitter) {
			int blockIndex = eventNode.path("index").asInt();
			JsonNode deltaNode = eventNode.get("delta");
			String deltaType = JsonSupport.textOrNull(deltaNode, "type");
			PendingBlock block = blocks.get(blockIndex);

			if (block == null) {
				return;
			}

			if ("text_delta".equals(deltaType)) {
				String text = JsonSupport.textOrNull(deltaNode, "text");
				block.content.append(text == null ? "" : text);
				emitter.emitTextDelta(text);
			} else if ("thinking_delta".equals(deltaType)) {
				String thinking = JsonSupport.textOrNull(deltaNode, "thinking");
				block.content.append(thinking == null ? "" : thinking);
				emitter.emitReasoningDelta(thinking);
			} else if ("signature_delta".equals(deltaType)) {
				String signature = JsonSupport.textOrNull(deltaNode, "signature");
				block.signature.append(signature == null ? "" : signature);
			} else if ("input_json_delta".equals(deltaType)) {
				if (block.isClosed || !"{}".equals(block.input) || block.content.length() > 1048576) {
					throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "工具参数增量无效", provider);
				}

				String partialJson = JsonSupport.textOrNull(deltaNode, "partial_json");
				block.content.append(partialJson == null ? "" : partialJson);
				emitter.emitToolCallDelta(toolIndexes.get(blockIndex), null, null, partialJson);
			}
		}

		/**
		 * message_start 的用量整体写入，message_delta 只覆盖非空字段
		 */
		private void copyUsage(JsonNode usageNode, boolean shouldSkipNull) {
			if (usageNode == null || !usageNode.isObject()) {
				return;
			}

			for (Map.Entry<String, JsonNode> field : usageNode.properties()) {
				if (shouldSkipNull && field.getValue().isNull()) {
					continue;
				}

				rawUsage.put(field.getKey(), field.getValue());
			}
		}

		private void emitFinalEvents(ModelEventEmitter emitter) {
			List<ContentPart> contentParts = new ArrayList<>();

			for (PendingBlock block : blocks.values()) {
				if (block.type == ContentPartType.TEXT) {
					contentParts.add(ContentPart.text(block.content.toString()));
					continue;
				}

				if (block.type == ContentPartType.REASONING) {
					contentParts.add(buildReasoningPart(block));
					continue;
				}

				if ("tool_use".equals(stopReason) && !block.isClosed) {
					throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "工具调用内容块不完整", provider);
				}

				String arguments = block.content.length() == 0 ? block.input : block.content.toString();
				contentParts.add(ContentPart.toolCall(block.toolCallId, block.toolName, arguments));
			}

			Usage usage = AnthropicMessagesApi.mapUsage(JsonSupport.toTree(rawUsage));
			emitter.emitUsage(usage);
			emitter.emitCompleted(new ModelResponse(provider, model, messageId, contentParts, AnthropicMessagesApi.mapFinishReason(stopReason), stopReason, usage, traceId, requestId, null, JsonSupport.textOrNull(JsonSupport.toTree(rawUsage), "speed")));
		}

		private ContentPart buildReasoningPart(PendingBlock block) {
			if (block.isRedacted) {
				return ContentPart.reasoning(null, null, block.redactedData, true);
			}

			return ContentPart.reasoning(null, AnthropicMessagesApi.emptyToNull(block.content.toString()), AnthropicMessagesApi.emptyToNull(block.signature.toString()), false);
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
	 * 流式过程中按 block 序号累积的内容，content 为文本、思考文本或工具参数
	 */
	private static final class PendingBlock {

		private final ContentPartType type;
		private final String toolCallId;
		private final String toolName;
		private final StringBuilder content = new StringBuilder();
		private final StringBuilder signature = new StringBuilder();
		private boolean isClosed;
		private String input;
		private boolean isRedacted;
		private String redactedData;

		private PendingBlock(ContentPartType type, String toolCallId, String toolName) {
			this.type = type;
			this.toolCallId = toolCallId;
			this.toolName = toolName;
		}
	}
}
