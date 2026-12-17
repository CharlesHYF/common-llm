package io.github.charleshyf.commonllm.providers.gemini;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.charleshyf.commonllm.core.JsonSupport;
import io.github.charleshyf.commonllm.core.ToolCall;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.ByteString;
import okio.BufferedSource;
import okio.ForwardingSource;
import okio.Okio;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 规范 Gemini 事件边界，校验并合并同一次请求内的工具参数分片
 * 创建日期：2026-12-17
 * 修改日期：2026-12-17
 */
final class GeminiResponseSource extends ForwardingSource {

	private static final ByteString LINE_ENDINGS = ByteString.encodeUtf8("\r\n");
	private final Map<Integer, GeminiResponseSource> alternatives = new HashMap<>();
	private Integer selected;
	private boolean skipLineFeed;
	private String signature;
	private final BufferedSource source;
	private final Buffer pending = new Buffer();
	private final Set<String> ids = new HashSet<>();
	private ObjectNode partial;
	private String continuedPath;

	private GeminiResponseSource(BufferedSource source) {
		super(source);
		this.source = source;
	}

	static OkHttpClient createClient() {
		// 保持 SDK 的默认连接和读写超时，由每次调用的总超时控制请求。
		return new OkHttpClient.Builder()
			.connectTimeout(Duration.ZERO)
			.readTimeout(Duration.ZERO)
			.writeTimeout(Duration.ZERO)
			.addInterceptor(GeminiResponseSource::normalizeResponse)
			.build();
	}

	private static Response normalizeResponse(Interceptor.Chain chain) throws IOException {
		Response response = chain.proceed(chain.request());
		ResponseBody body = response.body();
		if (!response.isSuccessful() || body == null) {
			return response;
		}

		String path = chain.request().url().encodedPath();
		ResponseBody normalized;
		if (path.endsWith(":streamGenerateContent") && body.contentType() != null && "event-stream".equals(body.contentType().subtype())) {
			normalized = ResponseBody.create(Okio.buffer(new GeminiResponseSource(body.source())), body.contentType(), -1);
		} else if (path.endsWith(":generateContent")) {
			normalized = ResponseBody.create(new GeminiResponseSource(body.source()).normalizeCandidate(body.string(), false), body.contentType());
		} else {
			return response;
		}

		return response.newBuilder().removeHeader("Content-Length").body(normalized).build();
	}

	@Override
	public long read(Buffer sink, long byteCount) throws IOException {
		if (byteCount == 0) {
			return 0;
		}

		if (pending.size() == 0) {
			String event = readEvent();
			if (event == null) {
				return -1;
			}

			pending.writeUtf8("data: ").writeUtf8(normalizeCandidate(event, true)).writeUtf8("\n\n");
		}

		return pending.read(sink, byteCount);
	}

	private String readLine() throws IOException {
		if (skipLineFeed && !source.exhausted() && source.getBuffer().getByte(0) == '\n') {
			source.skip(1);
		}

		skipLineFeed = false;
		long length = source.indexOfElement(LINE_ENDINGS);
		if (length < 0) {
			return source.exhausted() ? null : source.readUtf8();
		}

		String line = source.readUtf8(length);
		skipLineFeed = source.readByte() == '\r';
		return line;
	}

	private String readEvent() throws IOException {
		StringBuilder payload = new StringBuilder();
		while (true) {
			String line = readLine();
			if (line == null) {
				if (!payload.isEmpty()) {
					return payload.toString();
				}

				requireValid(partial == null);
				return null;
			}

			if (line.startsWith("\ufeff")) {
				line = line.substring(1);
			}

			if (line.isEmpty()) {
				if (!payload.toString().isBlank()) {
					return payload.toString();
				}

				payload.setLength(0);
			} else if (line.startsWith("data:")) {
				if (!payload.isEmpty()) {
					payload.append('\n');
				}

				payload.append(line.substring(line.startsWith("data: ") ? 6 : 5));
			}
		}
	}

	private String normalizeCandidate(String json, boolean streaming) throws IOException {
		JsonNode root;
		try {
			root = JsonSupport.parseTree(json);
		} catch (JsonProcessingException exception) {
			return json;
		}

		requireValid(root instanceof ObjectNode);
		ObjectNode response = (ObjectNode) root;
		normalizeMetadata(response, "candidates", "responseId", "modelVersion", "usageMetadata", "promptFeedback");
		requireValid(!response.has("candidates") || response.path("candidates").isArray());
		if (!(response.path("candidates") instanceof ArrayNode candidates)) {
			return response.toString();
		}

		int selectedPosition = -1;
		Set<Integer> seen = new HashSet<>();
		for (int position = 0; position < candidates.size(); position++) {
			JsonNode node = candidates.path(position);
			requireValid(node.isObject());
			ObjectNode candidate = (ObjectNode) node;
			normalizeMetadata(candidate, "index", "content", "finishReason", "finishMessage", "tokenCount", "safetyRatings", "citationMetadata", "groundingMetadata", "avgLogprobs");
			int index = candidate.path("index").asInt(position);
			requireValid(seen.add(index));
			if (selected == null) {
				selected = index;
			}

			GeminiResponseSource parser;
			if (selected == index) {
				selectedPosition = position;
				parser = this;
			} else {
				parser = alternatives.computeIfAbsent(index, ignored -> new GeminiResponseSource(source));
			}

			if (candidate.has("content")) {
				ObjectNode content = (ObjectNode) candidate.path("content");
				normalizeFields(content, "role", "parts");
				validateStrings(content, "role");
				requireValid(content.isObject() && (!content.hasNonNull("parts") || content.path("parts").isArray()));
				removeNulls(content, "parts");
			}

			if (candidate.path("content").path("parts") instanceof ArrayNode parts) {
				ArrayNode complete = JsonSupport.mapper().createArrayNode();
				for (JsonNode raw : parts) {
					if (raw.isNull()) {
						continue;
					}

					requireValid(raw.isObject());
					ObjectNode part = (ObjectNode) raw;
					normalizePart(part);
					if (part.has("functionCall") && !parser.completePart(part)) {
						continue;
					}

					complete.add(part);
				}

				parts.removeAll();
				parts.addAll(complete);
			}

			requireValid(parser.partial == null || (streaming && !candidate.has("finishReason")));
		}

		if (selectedPosition > 0) {
			JsonNode first = candidates.get(0);
			candidates.set(0, candidates.get(selectedPosition));
			candidates.set(selectedPosition, first);
		} else if (selectedPosition < 0) {
			candidates.removeAll();
		}

		return response.toString();
	}

	private static void removeNulls(ObjectNode node, String... fields) {
		for (String field : fields) {
			if (node.path(field).isNull()) {
				node.remove(field);
			}
		}
	}

	private static void normalizeFields(ObjectNode fields, String... names) throws IOException {
		List<String> keys = new ArrayList<>();
		var iterator = fields.fieldNames();
		while (iterator.hasNext()) {
			keys.add(iterator.next());
		}

		for (String key : keys) {
			for (String name : names) {
				if (key.equals(name)) {
					break;
				}

				if (!key.replace("_", "").equalsIgnoreCase(name)) {
					continue;
				}

				String alias = name.replaceAll("([A-Z])", "_$1").toLowerCase(java.util.Locale.ROOT);
				requireValid(key.equals(alias) && (!fields.hasNonNull(key) || !fields.hasNonNull(name)));
				JsonNode value = fields.remove(key);
				if (!value.isNull() || !fields.hasNonNull(name)) {
					fields.set(name, value);
				}

				break;
			}
		}
	}

	private static void normalizeMetadata(ObjectNode fields, String... names) throws IOException {
		normalizeFields(fields, names);
		removeNulls(fields, names);
		for (String name : names) {
			if (!fields.has(name)) {
				continue;
			}

			JsonNode value = fields.get(name);
			switch (name) {
				case "candidates" -> requireValid(value.isArray());
				case "index", "tokenCount", "startIndex", "endIndex", "promptTokenCount", "candidatesTokenCount", "totalTokenCount", "cachedContentTokenCount", "thoughtsTokenCount", "toolUsePromptTokenCount" -> {
					requireValid(value.isNumber() && value.canConvertToInt() && value.asDouble() == value.asInt() && value.asInt() >= 0);
					fields.put(name, value.asInt());
				}
				case "avgLogprobs", "probabilityScore", "severityScore", "fps" -> requireValid(value.isNumber() && Math.abs(value.asDouble()) <= Float.MAX_VALUE);
				case "willContinue", "blocked" -> requireValid(value.isBoolean());
				case "groundingMetadata" -> {
					requireValid(value.isObject());
					normalizeMetadata((ObjectNode) value, "groundingChunks", "groundingSupports", "sourceFlaggingUris");
				}
				case "response", "content", "partMetadata" -> requireValid(value.isObject());
				case "usageMetadata" -> {
					requireValid(value.isObject());
					normalizeMetadata((ObjectNode) value, "promptTokenCount", "candidatesTokenCount", "totalTokenCount", "cachedContentTokenCount", "thoughtsTokenCount", "toolUsePromptTokenCount", "trafficType", "promptTokensDetails", "cacheTokensDetails", "candidatesTokensDetails", "toolUsePromptTokensDetails");
				}
				case "promptFeedback" -> {
					requireValid(value.isObject());
					normalizeMetadata((ObjectNode) value, "blockReason", "blockReasonMessage", "safetyRatings");
				}
				case "citationMetadata" -> {
					requireValid(value.isObject());
					normalizeMetadata((ObjectNode) value, "citationSources");
				}
				case "videoMetadata" -> {
					requireValid(value.isObject());
					normalizeMetadata((ObjectNode) value, "startOffset", "endOffset", "fps");
				}
				case "mediaResolution" -> {
					requireValid(value.isObject());
					normalizeMetadata((ObjectNode) value, "level");
				}
				case "parts", "citationSources", "safetyRatings", "groundingChunks", "groundingSupports", "sourceFlaggingUris", "promptTokensDetails", "cacheTokensDetails", "candidatesTokensDetails", "toolUsePromptTokensDetails" -> {
					requireValid(value.isArray());
					for (JsonNode entry : value) {
						requireValid(entry.isObject());
						if (name.endsWith("TokensDetails")) {
							normalizeMetadata((ObjectNode) entry, "modality", "tokenCount");
						} else if ("citationSources".equals(name)) {
							normalizeMetadata((ObjectNode) entry, "uri", "license", "startIndex", "endIndex");
						} else if ("safetyRatings".equals(name)) {
							normalizeMetadata((ObjectNode) entry, "category", "probability", "severity", "blocked", "severityScore", "probabilityScore", "overwrittenThreshold");
						}
					}
				}
				default -> requireValid(value.isTextual());
			}
		}
	}

	private static void normalizePart(ObjectNode part) throws IOException {
		normalizeFields(part, "text", "thought", "thoughtSignature", "functionCall", "functionResponse", "inlineData", "fileData", "executableCode", "codeExecutionResult");
		removeNulls(part, "text", "thought", "thoughtSignature", "functionCall", "functionResponse", "inlineData", "fileData", "executableCode", "codeExecutionResult");
		requireValid(!part.has("text") || part.path("text").isTextual());
		requireValid(!part.has("thought") || part.path("thought").isBoolean());
		boolean hasContent = part.has("text");
		for (String name : List.of("functionCall", "functionResponse", "inlineData", "fileData", "executableCode", "codeExecutionResult")) {
			if (part.has(name)) {
				requireValid(!hasContent && part.path(name).isObject());
				hasContent = true;
			}
		}

		normalizeMetadata(part, "videoMetadata", "partMetadata", "mediaResolution");
		if (part.path("functionResponse") instanceof ObjectNode response) {
			normalizeMetadata(response, "willContinue", "scheduling", "response", "parts");
		}

		validateStrings(part.path("inlineData"), "mimeType", "data");
		validateStrings(part.path("fileData"), "mimeType", "fileUri");
		validateStrings(part.path("functionResponse"), "name", "id");
		validateStrings(part.path("executableCode"), "language", "code");
		validateStrings(part.path("codeExecutionResult"), "outcome", "output");

		normalizeBase64(part, "thoughtSignature");
		if (part.path("inlineData") instanceof ObjectNode inline) {
			normalizeBase64(inline, "data");
		}
	}

	private static void validateStrings(JsonNode node, String... names) throws IOException {
		if (node instanceof ObjectNode fields) {
			normalizeFields(fields, names);
			removeNulls(fields, names);
			for (String name : names) {
				requireValid(!fields.has(name) || fields.path(name).isTextual());
			}
		}
	}

	private static void normalizeBase64(ObjectNode fields, String key) throws IOException {
		if (fields.has(key)) {
			requireValid(fields.path(key).isTextual());
			String signature = fields.path(key).asText().replace("\r", "").replace("\n", "").replace('-', '+').replace('_', '/');
			if (signature.isEmpty()) {
				fields.remove(key);
				return;
			}

			if (!signature.contains("=")) {
				signature += "=".repeat((4 - signature.length() % 4) % 4);
			}

			try {
				requireValid(signature.equals(Base64.getEncoder().encodeToString(Base64.getDecoder().decode(signature))));
			} catch (IllegalArgumentException exception) {
				throw new InvalidFunctionCallException();
			}

			fields.put(key, signature);
		}
	}

	private boolean completePart(ObjectNode part) throws IOException {
		requireValid(part.path("functionCall").isObject() && !part.has("text") && !part.path("thought").asBoolean());
		requireValid(!part.hasNonNull("inlineData") && !part.hasNonNull("fileData") && !part.hasNonNull("functionResponse"));
		ObjectNode call = (ObjectNode) part.get("functionCall");
		normalizeFields(call, "id", "name", "args", "partialArgs", "willContinue");
		removeNulls(call, "id", "args", "name", "partialArgs", "willContinue");
		requireValid(!call.has("willContinue") || call.path("willContinue").isBoolean());
		if (partial != null || call.has("partialArgs") || call.path("willContinue").asBoolean()) {
			requireValid(call.path("partialArgs").isArray() && (!call.has("args") || (call.path("args").isObject() && call.path("args").isEmpty())));
			if (partial == null) {
				partial = call.deepCopy();
				partial.remove("partialArgs");
				partial.remove("willContinue");
				partial.putObject("args");
			}

			for (String key : List.of("name", "id")) {
				requireValid(!call.has(key) || call.path(key).isTextual() && (call.path(key).asText().isEmpty() || call.get(key).equals(partial.get(key))));
			}

			if (part.hasNonNull("thoughtSignature") && !part.path("thoughtSignature").asText().isEmpty()) {
				String next = part.get("thoughtSignature").asText();
				requireValid(signature == null || signature.equals(next));
				signature = next;
			}

			for (JsonNode fragment : call.path("partialArgs")) {
				appendArgument((ObjectNode) partial.get("args"), fragment);
			}

			if (call.path("willContinue").asBoolean()) {
				return false;
			}

			requireValid(continuedPath == null);
			if (signature != null) {
				part.put("thoughtSignature", signature);
				signature = null;
			}

			call = partial;
			partial = null;
			part.set("functionCall", call);
		}

		requireValid(call.path("name").isTextual() && !ToolCall.isBlankField(call.path("name").asText()));
		if (call.has("id")) {
			String id = call.path("id").asText();
			requireValid(call.path("id").isTextual() && (id.isEmpty() || (!ToolCall.isBlankField(id) && ids.add(id))));
		}

		requireValid(!call.has("args") || call.path("args").isObject());
		validateNumbers(call.path("args"));
		return true;
	}

	private void appendArgument(ObjectNode target, JsonNode fragment) throws IOException {
		requireValid(fragment.isObject());
		normalizeFields((ObjectNode) fragment, "jsonPath", "willContinue", "stringValue", "numberValue", "boolValue", "nullValue");
		requireValid(!fragment.hasNonNull("willContinue") || fragment.path("willContinue").isBoolean());
		String path = fragment.path("jsonPath").asText();
		requireValid(path.startsWith("$.") && !path.contains("[") && !path.contains("]") && (continuedPath == null || continuedPath.equals(path)));
		String[] keys = path.substring(2).split("\\.", -1);
		for (int i = 0; i < keys.length - 1; i++) {
			String key = keys[i];
			requireValid(!key.isEmpty() && (!target.has(key) || target.path(key).isObject()));
			target = target.has(key) ? (ObjectNode) target.get(key) : target.putObject(key);
		}

		String leaf = keys[keys.length - 1];
		JsonNode value = null;
		for (String field : List.of("stringValue", "boolValue", "numberValue", "nullValue")) {
			if (!fragment.has(field)) {
				continue;
			}

			requireValid(value == null);
			value = fragment.get(field);
			if ("nullValue".equals(field)) {
				requireValid(value.isNull() || "NULL_VALUE".equals(value.asText()));
				value = JsonSupport.mapper().nullNode();
			} else {
				requireValid(("stringValue".equals(field) && value.isTextual()) || ("numberValue".equals(field) && value.isNumber()) || ("boolValue".equals(field) && value.isBoolean()));
			}
		}

		boolean hasMore = fragment.path("willContinue").asBoolean();
		requireValid(!leaf.isEmpty() && value != null && (!(hasMore || continuedPath != null) || value.isTextual()));
		if (continuedPath != null) {
			target.put(leaf, target.path(leaf).asText() + value.asText());
		} else {
			requireValid(!target.has(leaf));
			target.set(leaf, value);
		}

		continuedPath = hasMore ? path : null;
	}

	static void validateNumbers(JsonNode value) throws IOException {
		if (value.isNumber()) {
			requireValid(Math.abs(value.doubleValue()) <= 9007199254740991L);
		}

		for (JsonNode child : value) {
			validateNumbers(child);
		}
	}

	private static void requireValid(boolean condition) throws IOException {
		if (!condition) {
			throw new InvalidFunctionCallException();
		}
	}

	static final class InvalidFunctionCallException extends java.net.ProtocolException {
		private static final long serialVersionUID = 1L;

		InvalidFunctionCallException() {
			super("Gemini 返回了无法安全关联的工具调用或参数");
		}
	}
}
