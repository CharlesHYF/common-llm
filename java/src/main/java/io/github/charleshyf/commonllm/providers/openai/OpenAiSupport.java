package io.github.charleshyf.commonllm.providers.openai;

import com.fasterxml.jackson.databind.JsonNode;
import com.openai.core.JsonValue;
import com.openai.core.ObjectMappers;
import com.openai.errors.OpenAIInvalidDataException;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIServiceException;
import io.github.charleshyf.commonllm.core.CommonLlmException;
import io.github.charleshyf.commonllm.core.ErrorCategory;
import io.github.charleshyf.commonllm.core.ErrorInfo;
import io.github.charleshyf.commonllm.core.Recovery;
import io.github.charleshyf.commonllm.core.HttpErrorClassifier;
import io.github.charleshyf.commonllm.core.Usage;
import okhttp3.Interceptor;
import okhttp3.Response;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * OpenAI 适配层共用的 JSON 转换与错误映射
 * 创建日期：2026-11-16
 * 修改日期：2026-12-31
 */
final class OpenAiSupport {

	static final String REQUEST_ID_HEADER = "x-request-id";
	private static final Set<String> QUOTA_CODES = Set.of(
		"insufficient_quota",
		"insufficient_balance",
		"credit_balance_exhausted",
		"organization_spend_limit_exceeded",
		"organization_usage_limit_exceeded",
		"project_spend_limit_exceeded",
		"api_key_spend_limit_exceeded"
	);

	private OpenAiSupport() {
	}

	/**
	 * 把业务 Map 转换为 SDK 的 JsonValue Map，用于 JSON Schema 与 extra body
	 */
	static Map<String, JsonValue> toJsonValueMap(Map<String, Object> source) {
		Map<String, JsonValue> converted = new LinkedHashMap<>();

		if (source == null) {
			return converted;
		}

		for (Map.Entry<String, Object> entry : source.entrySet()) {
			converted.put(entry.getKey(), JsonValue.from(entry.getValue()));
		}

		return converted;
	}

	/**
	 * 用 SDK 自带的 ObjectMapper 把响应对象转换为 JSON 树
	 */
	static JsonNode toNode(Object sdkObject) {
		return ObjectMappers.jsonMapper().valueToTree(sdkObject);
	}

	/**
	 * 读取响应头中的请求 ID
	 */
	static String readRequestId(com.openai.core.http.Headers headers) {
		List<String> values = headers.values(REQUEST_ID_HEADER);

		if (values.isEmpty()) {
			return null;
		}

		return values.get(0);
	}

	/**
	 * 核对结构化额度错误，兼容服务仅在 HTTP 402 时匹配余额不足的固定文案
	 */
	private static boolean isQuotaError(int statusCode, JsonNode body) {
		JsonNode error = body.has("error") ? body.path("error") : body;
		String code = error.path("code").asText("");
		String type = error.path("type").asText("");

		if (QUOTA_CODES.contains(code) || QUOTA_CODES.contains(type)) {
			return true;
		}

		if (statusCode != 402) {
			return false;
		}

		String message = error.path("message").asText("");
		return "Insufficient Balance".equalsIgnoreCase(code.trim())
			|| "Insufficient Balance".equalsIgnoreCase(type.trim())
			|| "Insufficient Balance".equalsIgnoreCase(message.trim());
	}

	/**
	 * 在 SDK 决定是否重试前查看错误体，保留原始响应供异常映射使用
	 */
	static Response preventQuotaRetry(Interceptor.Chain chain) throws IOException {
		Response response = chain.proceed(chain.request());

		if (response.code() != 402 && response.code() != 429) {
			return response;
		}

		Long delay = Recovery.retryAfter(response.header("Retry-After"));

		if (delay != null) {
			response = response.newBuilder().header("Retry-After", delay.toString()).build();

			if (delay > 60) {
				return response.newBuilder().header("x-should-retry", "false").build();
			}
		}

		try {
			byte[] prefix = response.peekBody(65537).bytes();

			// 超过检查范围时保留原响应并停止重发
			if (prefix.length > 65536) {
				return response.newBuilder().header("x-should-retry", "false").build();
			}

			JsonNode body = ObjectMappers.jsonMapper().readTree(prefix);

			if (body != null && isQuotaError(response.code(), body)) {
				return response.newBuilder().header("x-should-retry", "false").build();
			}
		} catch (IOException ignored) {
			// 由 SDK 按原始响应处理无法解析的错误体
		}

		return response;
	}

	/**
	 * 把 SDK 异常映射为统一错误分类
	 */
	static CommonLlmException mapException(RuntimeException exception, String provider) {
		if (exception instanceof CommonLlmException) {
			return (CommonLlmException) exception;
		}

		if (exception instanceof OpenAIServiceException) {
			OpenAIServiceException serviceException = (OpenAIServiceException) exception;
			String errorCode = serviceException.code().orElse(null);
			String vendorCode = errorCode != null ? errorCode : serviceException.type().orElse(null);
			boolean isQuota = isQuotaError(serviceException.statusCode(), toNode(serviceException.body()));
			ErrorInfo error = HttpErrorClassifier.buildError(provider, serviceException.statusCode(), vendorCode, serviceException.getMessage(), readRequestId(serviceException.headers()), isQuota, false, null).withRetryAfter(serviceException.headers().values("retry-after"));
			return new CommonLlmException(error, exception);
		}

		if (exception instanceof OpenAIIoException) {
			boolean isTimeout = hasTimeoutCause(exception);
			ErrorCategory category = isTimeout ? ErrorCategory.TIMEOUT : ErrorCategory.NETWORK_ERROR;
			String message = isTimeout ? "请求 OpenAI 超时" : "连接 OpenAI 失败";
			return new CommonLlmException(ErrorInfo.builder(category, message).provider(provider).retriable(true).cause(exception.getCause()).build(), exception);
		}

		if (exception instanceof OpenAIInvalidDataException) {
			return new CommonLlmException(ErrorInfo.builder(ErrorCategory.PROVIDER_ERROR, "OpenAI 响应数据不符合预期").provider(provider).cause(exception).build(), exception);
		}

		return new CommonLlmException(ErrorInfo.builder(ErrorCategory.INTERNAL_ERROR, "调用 OpenAI SDK 失败").provider(provider).cause(exception).build(), exception);
	}

	/**
	 * 映射 Responses API 的 usage 字段
	 */
	static Usage mapResponsesUsage(JsonNode usageNode) {
		if (usageNode == null || !usageNode.isObject()) {
			return Usage.empty();
		}

		JsonNode inputDetails = usageNode.get("input_tokens_details");
		JsonNode outputDetails = usageNode.get("output_tokens_details");
		return new Usage(
			readLong(usageNode, "input_tokens"),
			readLong(usageNode, "output_tokens"),
			readLong(inputDetails, "cached_tokens"),
			readLong(outputDetails, "reasoning_tokens"),
			readLong(usageNode, "total_tokens")
		);
	}

	/**
	 * 映射 Chat Completions 的 usage 字段
	 */
	static Usage mapChatUsage(JsonNode usageNode) {
		if (usageNode == null || !usageNode.isObject()) {
			return Usage.empty();
		}

		JsonNode promptDetails = usageNode.get("prompt_tokens_details");
		JsonNode completionDetails = usageNode.get("completion_tokens_details");
		return new Usage(
			readLong(usageNode, "prompt_tokens"),
			readLong(usageNode, "completion_tokens"),
			readLong(promptDetails, "cached_tokens"),
			readLong(completionDetails, "reasoning_tokens"),
			readLong(usageNode, "total_tokens")
		);
	}

	private static Long readLong(JsonNode node, String fieldName) {
		if (node == null || !node.isObject()) {
			return null;
		}

		JsonNode fieldNode = node.get(fieldName);

		if (fieldNode == null || !fieldNode.isNumber()) {
			return null;
		}

		return fieldNode.asLong();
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
}
