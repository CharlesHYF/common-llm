package io.github.charleshyf.commonllm.providers.gemini;

import com.google.genai.Client;
import com.google.genai.types.ContentEmbedding;
import com.google.genai.types.EmbedContentConfig;
import com.google.genai.types.EmbedContentResponse;
import com.google.genai.types.HttpOptions;
import io.github.charleshyf.commonllm.config.ProviderConfig;
import io.github.charleshyf.commonllm.core.CommonLlmException;
import io.github.charleshyf.commonllm.core.ErrorCategory;
import io.github.charleshyf.commonllm.core.EmbeddingClient;
import io.github.charleshyf.commonllm.core.EmbeddingFeature;
import io.github.charleshyf.commonllm.core.EmbeddingRequest;
import io.github.charleshyf.commonllm.core.EmbeddingRequestValidator;
import io.github.charleshyf.commonllm.core.EmbeddingResponse;
import io.github.charleshyf.commonllm.core.EmbeddingUsage;
import io.github.charleshyf.commonllm.core.EmbeddingVector;
import io.github.charleshyf.commonllm.core.ProviderOptionsMerger;
import io.github.charleshyf.commonllm.observability.CallLogger;
import io.github.charleshyf.commonllm.observability.IdGenerator;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 基于 models.embedContent 的 Gemini 向量化客户端，Gemini API 模式下发往 batchEmbedContents
 * 创建日期：2026-11-30
 * 修改日期：2026-12-17
 */
public final class GeminiEmbeddingClient implements EmbeddingClient {

	private static final Set<String> MAPPED_FIELDS = Set.of("requests");
	private static final String MODEL_PREFIX = "models/";

	private final ProviderConfig config;
	private final IdGenerator idGenerator;
	private final Client client;
	private volatile boolean isClosed;

	/**
	 * 复用同一 Provider 的 com.google.genai.Client
	 */
	public GeminiEmbeddingClient(ProviderConfig config, IdGenerator idGenerator, Client client) {
		this.config = config;
		this.idGenerator = idGenerator;
		this.client = client;
	}

	@Override
	public EmbeddingResponse embed(EmbeddingRequest request) {
		String provider = config.getInstanceName();
		String traceId = resolveTraceId(request);
		if (isClosed) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "客户端已关闭", provider);
		}

		String model = EmbeddingRequestValidator.validateAndResolveModel(request, config.getDefaultEmbeddingModel(), provider);
		Map<String, Object> extraBody = ProviderOptionsMerger.merge(Map.of(), request.getProviderOptions(), MAPPED_FIELDS, provider);
		EmbedContentConfig embedConfig = buildConfig(request, extraBody);
		long startNanos = System.nanoTime();

		try {
			EmbeddingResponse response = embedContents(request, model, embedConfig, traceId);
			CallLogger.logEmbeddingCall(provider, model, request.getInputs().size(), elapsedMillis(startNanos), traceId, response.getUsage(), null);
			return response;
		} catch (CommonLlmException exception) {
			CallLogger.logEmbeddingCall(provider, model, request.getInputs().size(), elapsedMillis(startNanos), traceId, null, exception.getErrorInfo());
			throw exception;
		}
	}

	/**
	 * taskType 转为大写名称，dimensions 映射为 outputDimensionality，请求未指定超时时沿用客户端上的实例超时
	 */
	private static EmbedContentConfig buildConfig(EmbeddingRequest request, Map<String, Object> extraBody) {
		EmbedContentConfig.Builder builder = EmbedContentConfig.builder();

		if (request.getTaskType() != null) {
			builder.taskType(request.getTaskType().name());
		}

		if (request.getDimensions() != null) {
			builder.outputDimensionality(request.getDimensions());
		}

		if (!extraBody.isEmpty() || request.getTimeoutSeconds() != null) {
			HttpOptions.Builder httpOptions = HttpOptions.builder();

			if (!extraBody.isEmpty()) {
				httpOptions.extraBody(extraBody);
			}

			if (request.getTimeoutSeconds() != null) {
				httpOptions.timeout((int) Math.round(request.getTimeoutSeconds() * 1000));
			}

			builder.httpOptions(httpOptions.build());
		}

		return builder.build();
	}

	/**
	 * 字符串列表重载逐条构造只含一个 text 片段的 Content，每条 input 对应 requests 中一项
	 */
	private EmbeddingResponse embedContents(EmbeddingRequest request, String model, EmbedContentConfig embedConfig, String traceId) {
		String provider = config.getInstanceName();

		try {
			EmbedContentResponse response = client.models.embedContent(model, request.getInputs(), embedConfig);
			List<EmbeddingVector> embeddings = mapEmbeddings(provider, response.embeddings(), request.getInputs().size());
			return new EmbeddingResponse(provider, stripModelPrefix(model), embeddings, new EmbeddingUsage(null), traceId, null);
		} catch (RuntimeException exception) {
			throw GeminiModelClient.mapException(exception, provider);
		}
	}

	/**
	 * embeddings[i] 对应 inputs[i]，数量不同或某项缺少 values 时报 PROVIDER_ERROR
	 */
	private static List<EmbeddingVector> mapEmbeddings(String provider, Optional<List<ContentEmbedding>> vendorEmbeddings, int inputCount) {
		if (vendorEmbeddings.isEmpty() || vendorEmbeddings.get().size() != inputCount) {
			int vendorCount = vendorEmbeddings.isEmpty() ? 0 : vendorEmbeddings.get().size();
			throw EmbeddingRequestValidator.vectorMismatchError(provider, "输入 " + inputCount + " 条，返回 " + vendorCount + " 个向量");
		}

		List<EmbeddingVector> embeddings = new ArrayList<>(inputCount);
		int index = 0;

		for (ContentEmbedding vendorEmbedding : vendorEmbeddings.get()) {
			Optional<List<Float>> values = vendorEmbedding.values();

			if (values.isEmpty()) {
				throw EmbeddingRequestValidator.vectorMismatchError(provider, "第 " + index + " 个向量缺少 values");
			}

			embeddings.add(EmbeddingVector.fromFloats(index, values.get()));
			index++;
		}

		return embeddings;
	}

	/**
	 * 响应不返回模型名，取请求实际使用的模型名并去掉 models/ 前缀
	 */
	private static String stripModelPrefix(String model) {
		if (model.startsWith(MODEL_PREFIX)) {
			return model.substring(MODEL_PREFIX.length());
		}

		return model;
	}

	@Override
	public boolean supports(String feature) {
		return EmbeddingFeature.EMBEDDINGS.getValue().equals(feature);
	}

	/**
	 * 返回与 GeminiModelClient 共用的 com.google.genai.Client
	 */
	@Override
	public Object nativeClient() {
		return client;
	}

	/**
	 * SDK 客户端由 GeminiModelClient 关闭，这里没有自有资源需要释放
	 */
	@Override
	public void close() {
		isClosed = true;
	}

	private String resolveTraceId(EmbeddingRequest request) {
		if (request.getTraceId() != null && !request.getTraceId().isBlank()) {
			return request.getTraceId();
		}

		return idGenerator.newTraceId();
	}

	private static long elapsedMillis(long startNanos) {
		return Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
	}
}
