package io.github.charleshyf.commonllm.providers.gemini;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.genai.Client;
import com.google.genai.JsonSerializable;
import com.google.genai.ResponseStream;
import com.google.genai.errors.ApiException;
import com.google.genai.errors.GenAiIOException;
import com.google.genai.types.ClientOptions;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionCallingConfig;
import com.google.genai.types.FunctionCallingConfigMode;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.HttpRetryOptions;
import com.google.genai.types.Part;
import com.google.genai.types.ThinkingConfig;
import com.google.genai.types.ThinkingLevel;
import com.google.genai.types.Tool;
import com.google.genai.types.ToolConfig;
import io.github.charleshyf.commonllm.config.ProviderConfig;
import io.github.charleshyf.commonllm.core.CommonLlmException;
import io.github.charleshyf.commonllm.core.ContentPart;
import io.github.charleshyf.commonllm.core.ContentPartType;
import io.github.charleshyf.commonllm.core.ErrorCategory;
import io.github.charleshyf.commonllm.core.ErrorInfo;
import io.github.charleshyf.commonllm.core.FinishReason;
import io.github.charleshyf.commonllm.core.HttpErrorClassifier;
import io.github.charleshyf.commonllm.core.JsonSupport;
import io.github.charleshyf.commonllm.core.Message;
import io.github.charleshyf.commonllm.core.MessageRole;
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
import io.github.charleshyf.commonllm.core.Reasoning;
import io.github.charleshyf.commonllm.core.ReasoningEffort;
import io.github.charleshyf.commonllm.core.ToolChoice;
import io.github.charleshyf.commonllm.core.ToolChoiceType;
import io.github.charleshyf.commonllm.core.ToolDefinition;
import io.github.charleshyf.commonllm.core.Usage;
import io.github.charleshyf.commonllm.observability.CallLogger;
import io.github.charleshyf.commonllm.observability.IdGenerator;

import java.io.InterruptedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 基于官方 Google GenAI Java SDK 的 Gemini 模型客户端
 * 创建日期：2026-11-16
 * 修改日期：2026-12-31
 */
public final class GeminiModelClient implements ModelClient {

	private static final Set<String> MAPPED_FIELDS = Set.of("contents", "systemInstruction", "generationConfig", "tools", "toolConfig");
	private static final Set<String> CONTENT_FILTER_REASONS = Set.of("SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII", "IMAGE_SAFETY");
	private static final String GENERATED_CALL_ID_PREFIX = "gemini_call_";

	// 仅在副本中保留工具参数对象的空值，不修改 SDK 的全局序列化配置。
	private static final ObjectMapper RESPONSE_MAPPER = JsonSerializable.objectMapper().copy()
		.setDefaultPropertyInclusion(JsonInclude.Value.construct(JsonInclude.Include.NON_ABSENT, JsonInclude.Include.ALWAYS));

	private final ProviderConfig config;
	private final IdGenerator idGenerator;
	private final Client client;
	private volatile boolean isClosed;

	/**
	 * 重试交给 SDK：attempts 含首次请求，因此为 max_retries + 1
	 */
	public GeminiModelClient(ProviderConfig config, IdGenerator idGenerator) {
		this.config = config;
		this.idGenerator = idGenerator;
		HttpOptions.Builder httpOptions = HttpOptions.builder()
			.timeout(toMillis(config.getTimeoutSeconds()))
			.retryOptions(HttpRetryOptions.builder().attempts(config.getMaxRetries() + 1).build());

		if (config.getBaseUrl() != null) {
			httpOptions.baseUrl(config.getBaseUrl());
		}

		ClientOptions options = ClientOptions.builder().customHttpClient(GeminiResponseSource.createClient()).build();
		this.client = Client.builder().apiKey(config.getApiKey()).vertexAI(false).httpOptions(httpOptions.build()).clientOptions(options).build();
	}

	@Override
	public ModelResponse generate(ModelRequest request) {
		String provider = config.getInstanceName();
		if (isClosed) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "客户端已关闭", provider);
		}

		String model = ModelRequestValidator.validateAndResolveModel(request, config.getDefaultModel(), provider);
		request.validateSelection(provider, model, this);
		ModelRequestValidator.validateProtocolReasoning(request.getReasoning(), provider, "gemini");
		ModelRequestValidator.validateCacheControlUnsupported(request, provider);
		String traceId = ModelRequestValidator.resolveTraceId(request, idGenerator.newTraceId());
		List<Content> contents = buildContents(request);
		GenerateContentConfig generateConfig = buildConfig(request);
		long startNanos = System.nanoTime();

		try {
			GenerateContentResponse vendorResponse = client.models.generateContent(model, contents, generateConfig);
			ModelResponse response = mapResponse(provider, toNode(vendorResponse), traceId, request.shouldIncludeRawResponse());
			CallLogger.logModelCall(provider, model, elapsedMillis(startNanos), traceId, response.getUsage(), null);
			response.getExecution().recordRequest(request.getReasoning() == null ? null : request.getReasoning().resolveTier("gemini", request.getModelInfo(), provider));
			return response.bindOrigin(this, "gemini");
		} catch (RuntimeException exception) {
			CommonLlmException mappedException = mapException(exception, provider);
			CallLogger.logModelCall(provider, model, elapsedMillis(startNanos), traceId, null, mappedException.getErrorInfo());
			mappedException.getErrorInfo().getExecution().recordRequest(request.getReasoning() == null ? null : request.getReasoning().resolveTier("gemini", request.getModelInfo(), provider));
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
			ModelRequestValidator.validateProtocolReasoning(request.getReasoning(), provider, "gemini");
			ModelRequestValidator.validateCacheControlUnsupported(request, provider);
			GeminiStreamSource source = new GeminiStreamSource(model, buildContents(request), buildConfig(request), provider, traceId);
			return new ModelStream(new ModelEventEmitter(traceId, provider, this, "gemini").withRequestTier(request.getReasoning() == null ? null : request.getReasoning().resolveTier("gemini", request.getModelInfo(), provider)), source);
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
		return new ProviderCapability(config.getInstanceName(), features);
	}

	/**
	 * 返回官方 com.google.genai.Client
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

	private List<Content> buildContents(ModelRequest request) {
		String provider = config.getInstanceName();
		List<Content> contents = new ArrayList<>();
		Map<String, ContentPart> callsById = new HashMap<>();

		for (Message message : request.getMessages()) {
			if (message.getRole() == MessageRole.SYSTEM) {
				continue;
			}

			List<Part> parts = new ArrayList<>();

			if (message.getRole() == MessageRole.ASSISTANT) {
				appendAssistantParts(message, parts, callsById, provider);
			} else {
				for (ContentPart contentPart : message.getContentParts()) {
					parts.add(buildPart(message.getRole(), contentPart, callsById, provider));
				}
			}

			String role = message.getRole() == MessageRole.ASSISTANT ? "model" : "user";
			contents.add(Content.builder().role(role).parts(parts).build());
		}

		return contents;
	}

	/**
	 * 带文本的 reasoning part 回传为 thought 片段；只有签名的挂到其后的 text 或 tool_call 片段上，后面没有时发送空文本片段
	 */
	private void appendAssistantParts(Message message, List<Part> parts, Map<String, ContentPart> callsById, String provider) {
		byte[] pendingSignature = null;

		for (ContentPart contentPart : message.getContentParts()) {
			if (contentPart.getType() != ContentPartType.REASONING) {
				Part part = buildPart(MessageRole.ASSISTANT, contentPart, callsById, provider);

				if (pendingSignature != null) {
					part = part.toBuilder().thoughtSignature(pendingSignature).build();
					pendingSignature = null;
				}

				parts.add(part);
				continue;
			}

			if (contentPart.getText() != null) {
				Part.Builder thoughtBuilder = Part.builder().text(contentPart.getText()).thought(true);

				if (contentPart.getSignature() != null) {
					thoughtBuilder.thoughtSignature(decodeSignature(contentPart.getSignature(), provider));
				}

				parts.add(thoughtBuilder.build());
				continue;
			}

			if (contentPart.getSignature() == null) {
				continue;
			}

			// 连续出现两个只有签名的片段时，前一个签名单独发送，避免被覆盖
			if (pendingSignature != null) {
				parts.add(Part.builder().text("").thoughtSignature(pendingSignature).build());
			}

			pendingSignature = decodeSignature(contentPart.getSignature(), provider);
		}

		if (pendingSignature != null) {
			parts.add(Part.builder().text("").thoughtSignature(pendingSignature).build());
		}
	}

	private static byte[] decodeSignature(String signature, String provider) {
		try {
			return Base64.getDecoder().decode(signature);
		} catch (IllegalArgumentException exception) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "Gemini 的 reasoning.signature 不是合法的 base64", provider);
		}
	}

	/**
	 * 本地生成的 gemini_call_<序号> 回传时为空，其余标识原样回传
	 */
	private static String resolveVendorCallId(ContentPart part) {
		String id = part.getId();
		if (part.getIdSource() != null) {
			return part.getVendorId();
		}

		if (id == null || id.isEmpty() || id.matches(GENERATED_CALL_ID_PREFIX + "[0-9]+")) {
			return null;
		}

		return id;
	}

	private Part buildPart(MessageRole role, ContentPart contentPart, Map<String, ContentPart> callsById, String provider) {
		if (contentPart.getType() == ContentPartType.TEXT) {
			return Part.fromText(contentPart.getText());
		}

		if (contentPart.getType() == ContentPartType.IMAGE && role == MessageRole.USER) {
			if (contentPart.getBase64() != null) {
				return Part.fromBytes(Base64.getDecoder().decode(contentPart.getBase64()), contentPart.getMimeType());
			}

			return Part.fromUri(contentPart.getUrl(), resolveImageMimeType(contentPart, provider));
		}

		if (contentPart.getType() == ContentPartType.FILE && role == MessageRole.USER) {
			return buildFilePart(contentPart, provider);
		}

		if (contentPart.getType() == ContentPartType.TOOL_CALL && role == MessageRole.ASSISTANT) {
			callsById.put(contentPart.getId(), contentPart);
			FunctionCall.Builder call = FunctionCall.builder().name(contentPart.getName()).args(parseArguments(contentPart.getArguments(), provider));
			String vendorId = resolveVendorCallId(contentPart);
			if (vendorId != null) {
				call.id(vendorId);
			}

			return Part.builder().functionCall(call).build();
		}

		if (contentPart.getType() == ContentPartType.TOOL_RESULT && role == MessageRole.TOOL) {
			ContentPart matched = callsById.remove(contentPart.getToolCallId());

			if (matched == null) {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "Gemini 的 tool_result 需要在之前的 assistant 消息中找到同 id 的 tool_call：" + contentPart.getToolCallId(), provider);
			}

			Map<String, Object> response = new LinkedHashMap<>();
			response.put(contentPart.isError() ? "error" : "output", contentPart.getContent());
			FunctionResponse.Builder result = FunctionResponse.builder().name(matched.getName()).response(response);
			String vendorId = resolveVendorCallId(matched);
			if (vendorId != null) {
				result.id(vendorId);
			}

			return Part.builder().functionResponse(result).build();
		}

		throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, role.getValue() + " 消息不支持 " + contentPart.getType().getValue() + " 内容", provider);
	}

	/**
	 * base64 解码后作为 inlineData 发送，url 与 fileId 作为 fileData.fileUri 发送，mimeType 不在本地拦截
	 */
	private static Part buildFilePart(ContentPart contentPart, String provider) {
		if (contentPart.getBase64() == null) {
			String fileUri = contentPart.getUrl() != null ? contentPart.getUrl() : contentPart.getFileId();
			return Part.fromUri(fileUri, contentPart.getMimeType());
		}

		try {
			return Part.fromBytes(Base64.getDecoder().decode(contentPart.getBase64()), contentPart.getMimeType());
		} catch (IllegalArgumentException exception) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "Gemini 的 file.base64 不是合法的 base64", provider);
		}
	}

	/**
	 * Gemini 的 URL 图片必须带 mimeType，未提供时按扩展名推断
	 */
	private static String resolveImageMimeType(ContentPart contentPart, String provider) {
		if (contentPart.getMimeType() != null) {
			return contentPart.getMimeType();
		}

		String lowerUrl = contentPart.getUrl().toLowerCase(Locale.ROOT);

		if (lowerUrl.endsWith(".png")) {
			return "image/png";
		}

		if (lowerUrl.endsWith(".jpg") || lowerUrl.endsWith(".jpeg")) {
			return "image/jpeg";
		}

		if (lowerUrl.endsWith(".gif")) {
			return "image/gif";
		}

		if (lowerUrl.endsWith(".webp")) {
			return "image/webp";
		}

		throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "无法从图片 URL 推断 mimeType，请改用 base64 并提供 mimeType", provider);
	}

	private GenerateContentConfig buildConfig(ModelRequest request) {
		String provider = config.getInstanceName();
		GenerateContentConfig.Builder builder = GenerateContentConfig.builder();
		List<Part> systemParts = new ArrayList<>();

		// 每个非空 system text 片段映射为 systemInstruction 的一个 part，非 text 片段与空文本跳过
		for (Message message : request.getMessages()) {
			if (message.getRole() != MessageRole.SYSTEM) {
				continue;
			}

			for (ContentPart contentPart : message.getContentParts()) {
				if (contentPart.getType() == ContentPartType.TEXT && contentPart.getText() != null && !contentPart.getText().isEmpty()) {
					systemParts.add(Part.fromText(contentPart.getText()));
				}
			}
		}

		if (!systemParts.isEmpty()) {
			builder.systemInstruction(Content.builder().parts(systemParts).build());
		}

		if (request.getTemperature() != null) {
			builder.temperature(request.getTemperature().floatValue());
		}

		if (request.getMaxOutputTokens() != null) {
			builder.maxOutputTokens(request.getMaxOutputTokens().intValue());
		}

		if (!request.getTools().isEmpty()) {
			List<FunctionDeclaration> declarations = new ArrayList<>();

			for (ToolDefinition tool : request.getTools()) {
				FunctionDeclaration.Builder declaration = FunctionDeclaration.builder().name(tool.getName()).parametersJsonSchema(tool.getParameters());

				if (tool.getDescription() != null) {
					declaration.description(tool.getDescription());
				}

				declarations.add(declaration.build());
			}

			builder.tools(List.of(Tool.builder().functionDeclarations(declarations).build()));
		}

		if (request.getToolChoice() != null) {
			builder.toolConfig(ToolConfig.builder().functionCallingConfig(buildFunctionCallingConfig(request.getToolChoice())).build());
		}

		if (request.getResponseFormat() != null && request.getResponseFormat().isJsonSchema()) {
			builder.responseMimeType("application/json").responseJsonSchema(request.getResponseFormat().getSchema());
		}

		if (request.hasReasoning()) {
			builder.thinkingConfig(buildThinkingConfig(request.getReasoning()));
		}

		Map<String, Object> extraBody = ProviderOptionsMerger.merge(config.getNativeOptions(), request.getProviderOptions(), MAPPED_FIELDS, provider);
		if (request.getModelInfo() != null) {
			request.getModelInfo().validateNativeTier(extraBody, config.getInstanceName());
		}

		if (request.getReasoning() != null) {
			String tier = request.getReasoning().resolveTier("gemini", request.getModelInfo(), provider);
			if (tier != null) {
				if (extraBody.containsKey("serviceTier") || extraBody.containsKey("service_tier")) {
					throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "速度与原生选项冲突", provider);
				}

				extraBody.put("serviceTier", tier);
			}
		}


		if (!extraBody.isEmpty() || request.getTimeoutSeconds() != null) {
			HttpOptions.Builder httpOptions = HttpOptions.builder();

			if (!extraBody.isEmpty()) {
				httpOptions.extraBody(extraBody);
			}

			if (request.getTimeoutSeconds() != null) {
				httpOptions.timeout(toMillis(request.getTimeoutSeconds()));
			}

			builder.httpOptions(httpOptions.build());
		}

		return builder.build();
	}

	/**
	 * 映射 thinkingConfig：none 为 thinkingBudget=0，其余 effort 为同名大写 thinkingLevel
	 */
	private static ThinkingConfig buildThinkingConfig(Reasoning reasoning) {
		ThinkingConfig.Builder thinkingBuilder = ThinkingConfig.builder();
		ReasoningEffort effort = reasoning.getEffort();

		if (effort == ReasoningEffort.NONE) {
			thinkingBuilder.thinkingBudget(0);
		} else if (effort != null) {
			thinkingBuilder.thinkingLevel(new ThinkingLevel(effort.getValue().toUpperCase(Locale.ROOT)));
		}

		if (reasoning.getBudgetTokens() != null) {
			thinkingBuilder.thinkingBudget(reasoning.getBudgetTokens().intValue());
		}

		if (reasoning.shouldIncludeContent()) {
			thinkingBuilder.includeThoughts(true);
		}

		return thinkingBuilder.build();
	}

	private static FunctionCallingConfig buildFunctionCallingConfig(ToolChoice toolChoice) {
		if (toolChoice.getType() == ToolChoiceType.AUTO) {
			return FunctionCallingConfig.builder().mode(FunctionCallingConfigMode.Known.AUTO).build();
		}

		if (toolChoice.getType() == ToolChoiceType.NONE) {
			return FunctionCallingConfig.builder().mode(FunctionCallingConfigMode.Known.NONE).build();
		}

		if (toolChoice.getType() == ToolChoiceType.REQUIRED) {
			return FunctionCallingConfig.builder().mode(FunctionCallingConfigMode.Known.ANY).build();
		}

		return FunctionCallingConfig.builder().mode(FunctionCallingConfigMode.Known.ANY).allowedFunctionNames(List.of(toolChoice.getName())).build();
	}

	/**
	 * 按契约规则映射完整响应：只取第一个候选，Gemini 没有请求 ID
	 */
	static ModelResponse mapResponse(String provider, JsonNode responseNode, String traceId, boolean shouldIncludeRaw) {
		List<ContentPart> contentParts = new ArrayList<>();
		Set<String> usedIds = new HashSet<>();
		JsonNode candidate = readFirstCandidate(responseNode);

		for (JsonNode part : readCandidateParts(candidate)) {
			contentParts.addAll(buildContentParts(part, usedIds));
		}

		String vendorFinishReason = readFinishReason(candidate);
		String blockReason = readBlockReason(responseNode);
		Usage usage = mapUsage(JsonSupport.fieldOrNull(responseNode, "usageMetadata"));
		Map<String, Object> rawResponse = shouldIncludeRaw ? JsonSupport.toMap(responseNode) : null;
		return new ModelResponse(provider, JsonSupport.textOrNull(responseNode, "modelVersion"), JsonSupport.textOrNull(responseNode, "responseId"), contentParts, resolveFinish(vendorFinishReason, blockReason, hasToolCall(contentParts)), vendorFinishReason == null ? blockReason : vendorFinishReason, usage, traceId, null, rawResponse);
	}

	private static JsonNode readFirstCandidate(JsonNode responseNode) {
		JsonNode candidates = JsonSupport.fieldOrNull(responseNode, "candidates");

		if (candidates == null || !candidates.isArray() || candidates.size() == 0) {
			return null;
		}

		return candidates.get(0);
	}

	private static List<JsonNode> readCandidateParts(JsonNode candidate) {
		List<JsonNode> candidateParts = new ArrayList<>();
		JsonNode parts = JsonSupport.fieldOrNull(JsonSupport.fieldOrNull(candidate, "content"), "parts");

		if (parts == null || !parts.isArray()) {
			return candidateParts;
		}

		for (JsonNode part : parts) {
			candidateParts.add(part);
		}

		return candidateParts;
	}

	/**
	 * 把单个厂商片段转为标准片段；非 thought 片段上的签名转为紧挨在它之前的 reasoning part，缺少 id 的函数调用按序号生成 id
	 */
	private static List<ContentPart> buildContentParts(JsonNode part, Set<String> usedIds) {
		List<ContentPart> contentParts = new ArrayList<>();
		String signature = readSignature(part);

		if (JsonSupport.isTrue(part, "thought")) {
			String thought = JsonSupport.textOrNull(part, "text");
			contentParts.add(ContentPart.reasoning(null, thought == null ? "" : thought, signature, false));
			return contentParts;
		}

		if (signature != null) {
			contentParts.add(ContentPart.reasoning(null, null, signature, false));
		}

		if (part.has("text")) {
			String text = JsonSupport.textOrNull(part, "text");

			// 只携带签名的空文本片段不产生 text part，回传时由 reasoning part 还原
			if (signature == null || (text != null && !text.isEmpty())) {
				contentParts.add(ContentPart.text(text));
			}

			return contentParts;
		}

		JsonNode functionCall = JsonSupport.fieldOrNull(part, "functionCall");

		if (functionCall == null) {
			return contentParts;
		}

		String vendorId = JsonSupport.textOrNull(functionCall, "id");
		if (vendorId != null && vendorId.isEmpty()) {
			vendorId = null;
		}

		String callId = vendorId;
		int ordinal = usedIds.size();
		while (callId == null || usedIds.contains(callId)) {
			callId = GENERATED_CALL_ID_PREFIX + ordinal++;
		}

		usedIds.add(callId);
		JsonNode args = JsonSupport.fieldOrNull(functionCall, "args");
		String arguments = args == null ? "{}" : encodeArguments(args).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
		contentParts.add(ContentPart.nativeToolCall(callId, JsonSupport.textOrNull(functionCall, "name"), arguments, vendorId));
		return contentParts;
	}

	private static String readSignature(JsonNode part) {
		String signature = JsonSupport.textOrNull(part, "thoughtSignature");
		return signature == null || signature.isEmpty() ? null : signature;
	}

	/**
	 * 按 Unicode 码点排列键，与其他语言统一小数和指数表示
	 */
	private static String encodeArguments(JsonNode value) {
		if (value.isObject()) {
			Map<String, String> fields = new TreeMap<>((left, right) -> Arrays.compareUnsigned(left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8)));
			for (Map.Entry<String, JsonNode> entry : value.properties()) {
				fields.put(entry.getKey(), JsonSupport.toJson(entry.getKey()) + ":" + encodeArguments(entry.getValue()));
			}

			return "{" + String.join(",", fields.values()) + "}";
		}

		if (value.isArray()) {
			List<String> children = new ArrayList<>();
			for (JsonNode child : value) {
				children.add(encodeArguments(child));
			}

			return "[" + String.join(",", children) + "]";
		}

		if (value.isFloatingPointNumber()) {
			BigDecimal number = BigDecimal.valueOf(value.doubleValue()).stripTrailingZeros();
			if (number.scale() > 0) {
				return number.toString().replace('E', 'e');
			}

			return number.toPlainString();
		}

		return JsonSupport.toJson(value);
	}

	private static int countToolCalls(List<ContentPart> contentParts) {
		int toolCount = 0;

		for (ContentPart contentPart : contentParts) {
			if (contentPart.getType() == ContentPartType.TOOL_CALL) {
				toolCount++;
			}
		}

		return toolCount;
	}

	private static boolean hasToolCall(List<ContentPart> contentParts) {
		return countToolCalls(contentParts) > 0;
	}

	private static String readFinishReason(JsonNode candidate) {
		String reason = JsonSupport.textOrNull(candidate, "finishReason");
		return reason == null || reason.isBlank() || "FINISH_REASON_UNSPECIFIED".equals(reason) ? null : reason;
	}

	private static String readBlockReason(JsonNode response) {
		String reason = JsonSupport.textOrNull(response.path("promptFeedback"), "blockReason");
		return reason == null || reason.isBlank() || "BLOCK_REASON_UNSPECIFIED".equals(reason) || "BLOCKED_REASON_UNSPECIFIED".equals(reason) ? null : reason;
	}

	private static FinishReason resolveFinish(String reason, String blockReason, boolean hasToolCall) {
		if (reason == null && blockReason != null) {
			return FinishReason.CONTENT_FILTER;
		}

		return mapFinishReason(reason, hasToolCall);
	}

	static FinishReason mapFinishReason(String vendorFinishReason, boolean hasToolCall) {
		if (hasToolCall && "STOP".equals(vendorFinishReason)) {
			return FinishReason.TOOL_CALLS;
		}

		if ("STOP".equals(vendorFinishReason)) {
			return FinishReason.STOP;
		}

		if ("MAX_TOKENS".equals(vendorFinishReason)) {
			return FinishReason.LENGTH;
		}

		if (vendorFinishReason != null && CONTENT_FILTER_REASONS.contains(vendorFinishReason)) {
			return FinishReason.CONTENT_FILTER;
		}

		return FinishReason.OTHER;
	}

	static Usage mapUsage(JsonNode usageNode) {
		if (usageNode == null || !usageNode.isObject()) {
			return Usage.empty();
		}

		return new Usage(
			JsonSupport.longOrNull(usageNode, "promptTokenCount"),
			JsonSupport.longOrNull(usageNode, "candidatesTokenCount"),
			JsonSupport.longOrNull(usageNode, "cachedContentTokenCount"),
			JsonSupport.longOrNull(usageNode, "thoughtsTokenCount"),
			JsonSupport.longOrNull(usageNode, "totalTokenCount")
		);
	}

	private static JsonNode toNode(JsonSerializable vendorObject) {
		try {
			return JsonSupport.parseTree(RESPONSE_MAPPER.writeValueAsString(vendorObject));
		} catch (JsonProcessingException exception) {
			throw new CommonLlmException(ErrorInfo.builder(ErrorCategory.PROVIDER_ERROR, "Gemini 响应无法解析").cause(exception).build(), exception);
		}
	}

	private static Map<String, Object> parseArguments(String arguments, String provider) {
		if (arguments == null || arguments.isBlank()) {
			return new LinkedHashMap<>();
		}

		try {
			JsonNode parsed = JsonSupport.parseTree(arguments);
			if (parsed == null || !parsed.isObject()) {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "工具参数必须是 JSON 对象", provider);
			}

			GeminiResponseSource.validateNumbers(parsed);
			return JsonSupport.toMap(parsed);
		} catch (java.io.IOException exception) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "tool_call.arguments 不是合法的 JSON 对象", provider);
		}
	}

	/**
	 * 把 SDK 异常映射为统一错误分类，400 且详情含 API_KEY_INVALID 视为认证失败
	 */
	static CommonLlmException mapException(RuntimeException exception, String provider) {
		if (exception instanceof CommonLlmException) {
			return (CommonLlmException) exception;
		}

		if (exception instanceof ApiException) {
			ApiException apiException = (ApiException) exception;
			String vendorMessage = apiException.message();
			boolean isAuthFailure = apiException.code() == 400 && vendorMessage != null && vendorMessage.contains("API_KEY_INVALID");
			ErrorInfo error = HttpErrorClassifier.buildError(provider, apiException.code(), apiException.status(), vendorMessage, null, false, isAuthFailure, null);
			return new CommonLlmException(error, exception);
		}

		for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
			if (cause instanceof GeminiResponseSource.InvalidFunctionCallException) {
				return CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "Gemini 返回了无效的工具调用或参数", provider);
			}
		}

		if (exception instanceof GenAiIOException) {
			boolean isTimeout = hasTimeoutCause(exception);
			ErrorCategory category = isTimeout ? ErrorCategory.TIMEOUT : ErrorCategory.NETWORK_ERROR;
			String message = isTimeout ? "请求 Gemini 超时" : "连接 Gemini 失败";
			return new CommonLlmException(ErrorInfo.builder(category, message).provider(provider).retriable(true).cause(exception.getCause()).build(), exception);
		}

		return new CommonLlmException(ErrorInfo.builder(ErrorCategory.INTERNAL_ERROR, "调用 Gemini SDK 失败").provider(provider).cause(exception).build(), exception);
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

	private static int toMillis(double seconds) {
		return (int) Math.round(seconds * 1000);
	}

	private static long elapsedMillis(long startNanos) {
		return Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
	}

	/**
	 * generateContentStream 的事件来源，流结束后发出用量与完成事件
	 */
	private final class GeminiStreamSource implements ModelStreamSource {

		private final String model;
		private final List<Content> contents;
		private final GenerateContentConfig generateConfig;
		private final String provider;
		private final String traceId;
		private final List<ContentPart> finalParts = new ArrayList<>();
		private final Set<String> usedIds = new HashSet<>();
		private boolean isLastPartSigned;
		private ResponseStream<GenerateContentResponse> responseStream;
		private Iterator<GenerateContentResponse> vendorChunks;
		private String responseModel;
		private String responseId;
		private boolean hasStarted;
		private String vendorFinishReason;
		private String blockReason;
		private JsonNode lastUsage;

		private GeminiStreamSource(String model, List<Content> contents, GenerateContentConfig generateConfig, String provider, String traceId) {
			this.model = model;
			this.contents = contents;
			this.generateConfig = generateConfig;
			this.provider = provider;
			this.traceId = traceId;
		}

		@Override
		public boolean readNext(ModelEventEmitter emitter) {
			try {
				if (vendorChunks == null) {
					responseStream = client.models.generateContentStream(model, contents, generateConfig);
					vendorChunks = responseStream.iterator();
				}

				if (!vendorChunks.hasNext()) {
					emitFinalEvents(emitter);
					return false;
				}

				handleChunk(toNode(vendorChunks.next()), emitter);
				return true;
			} catch (RuntimeException exception) {
				if (exception instanceof GenAiIOException && exception.getCause() instanceof JsonProcessingException) {
					throw new CommonLlmException(ErrorInfo.builder(ErrorCategory.PROVIDER_ERROR, "Gemini 流返回了无效分片")
						.provider(provider)
						.retriable(true)
						.build(), exception);
				}

				throw mapException(exception, provider);
			}
		}

		private void handleChunk(JsonNode chunkNode, ModelEventEmitter emitter) {
			if (!hasStarted) {
				hasStarted = true;
				responseModel = JsonSupport.textOrNull(chunkNode, "modelVersion");
				responseId = JsonSupport.textOrNull(chunkNode, "responseId");
				emitter.emitStarted(responseModel, responseId);
			}

			JsonNode candidate = readFirstCandidate(chunkNode);

			List<JsonNode> parts = readCandidateParts(candidate);
			String chunkFinishReason = readFinishReason(candidate);
			if ((vendorFinishReason != null || blockReason != null) && (!parts.isEmpty() || chunkFinishReason != null || readBlockReason(chunkNode) != null)) {
				throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "终态之后仍有候选内容或结束原因", provider);
			}

			for (JsonNode part : parts) {
				appendStreamPart(part, emitter);
			}

			if (chunkFinishReason != null) {
				vendorFinishReason = chunkFinishReason;
			}

			String chunkBlockReason = readBlockReason(chunkNode);
			if (chunkBlockReason != null) {
				blockReason = chunkBlockReason;
			}

			JsonNode usageNode = JsonSupport.fieldOrNull(chunkNode, "usageMetadata");

			if (usageNode != null) {
				lastUsage = usageNode;
			}
		}

		/**
		 * 累积单个片段并发出增量；与上一个 part 同类且两者都不带签名时合并，避免把签名挪到别的片段上
		 */
		private void appendStreamPart(JsonNode part, ModelEventEmitter emitter) {
			boolean isThought = JsonSupport.isTrue(part, "thought");
			String text = JsonSupport.textOrNull(part, "text");

			if ((isThought || part.has("text")) && (text == null || text.isEmpty()) && readSignature(part) == null) {
				return;
			}

			if (canMergePart(part, isThought)) {
				ContentPart lastPart = finalParts.get(finalParts.size() - 1);
				String mergedText = lastPart.getText() + (text == null ? "" : text);
				finalParts.set(finalParts.size() - 1, isThought ? ContentPart.reasoning(null, mergedText, null, false) : ContentPart.text(mergedText));
			} else {
				finalParts.addAll(buildContentParts(part, usedIds));
				isLastPartSigned = readSignature(part) != null;
			}

			if (isThought) {
				emitter.emitReasoningDelta(text);
			} else if (part.has("functionCall")) {
				ContentPart toolPart = finalParts.get(finalParts.size() - 1);
				if (toolPart.getType() != ContentPartType.TOOL_CALL || usedIds.isEmpty()) {
					throw CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "Gemini 工具调用片段无效", provider);
				}

				emitter.emitToolCallDelta(usedIds.size() - 1, toolPart);
			} else if (part.has("text")) {
				emitter.emitTextDelta(text);
			}
		}

		private boolean canMergePart(JsonNode part, boolean isThought) {
			if (finalParts.isEmpty() || isLastPartSigned || readSignature(part) != null) {
				return false;
			}

			ContentPart lastPart = finalParts.get(finalParts.size() - 1);

			if (isThought) {
				return lastPart.getType() == ContentPartType.REASONING && lastPart.getText() != null;
			}

			return part.has("text") && lastPart.getType() == ContentPartType.TEXT;
		}

		private void emitFinalEvents(ModelEventEmitter emitter) {
			if (vendorFinishReason == null && blockReason == null) {
				emitter.emitError(ErrorInfo.builder(ErrorCategory.PROVIDER_ERROR, "Gemini 流缺少结束原因")
					.provider(provider)
					.retriable(true)
					.build());
				return;
			}

			Usage usage = mapUsage(lastUsage);

			if (lastUsage != null) {
				emitter.emitUsage(usage);
			}

			emitter.emitCompleted(new ModelResponse(provider, responseModel, responseId, finalParts, resolveFinish(vendorFinishReason, blockReason, hasToolCall(finalParts)), vendorFinishReason == null ? blockReason : vendorFinishReason, usage, traceId, null, null));
		}

		@Override
		public void close() {
			if (responseStream != null) {
				responseStream.close();
			}
		}
	}
}
