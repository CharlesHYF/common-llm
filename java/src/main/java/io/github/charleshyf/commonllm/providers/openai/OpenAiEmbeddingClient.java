package io.github.charleshyf.commonllm.providers.openai;

import com.openai.client.OpenAIClient;
import com.openai.core.JsonValue;
import com.openai.core.RequestOptions;
import com.openai.core.Timeout;
import com.openai.core.http.HttpResponseFor;
import com.openai.models.embeddings.CreateEmbeddingResponse;
import com.openai.models.embeddings.Embedding;
import com.openai.models.embeddings.EmbeddingCreateParams;
import io.github.charleshyf.commonllm.config.ProviderConfig;
import io.github.charleshyf.commonllm.core.CommonLlmException;
import io.github.charleshyf.commonllm.core.EmbeddingClient;
import io.github.charleshyf.commonllm.core.EmbeddingFeature;
import io.github.charleshyf.commonllm.core.EmbeddingRequest;
import io.github.charleshyf.commonllm.core.EmbeddingRequestValidator;
import io.github.charleshyf.commonllm.core.EmbeddingResponse;
import io.github.charleshyf.commonllm.core.EmbeddingUsage;
import io.github.charleshyf.commonllm.core.EmbeddingVector;
import io.github.charleshyf.commonllm.core.ErrorCategory;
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
 * 基于官方 OpenAI Java SDK embeddings.create 的向量化客户端
 * 创建日期：2026-11-30
 * 修改日期：2026-12-17
 */
public final class OpenAiEmbeddingClient implements EmbeddingClient {

	/**
	 * 本库负责写入的请求体字段，encoding_format 始终显式发送，与请求是否设置无关
	 */
	private static final Set<String> MAPPED_FIELDS = Set.of("model", "input", "dimensions", "encoding_format");

	private final ProviderConfig config;
	private final IdGenerator idGenerator;
	private final OpenAIClient client;
	private volatile boolean isClosed;

	/**
	 * 复用同一 Provider 的 OpenAIClient，不区分 api 都调用 embeddings.create
	 */
	public OpenAiEmbeddingClient(ProviderConfig config, IdGenerator idGenerator, OpenAIClient client) {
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

		if (request.getTaskType() != null) {
			throw CommonLlmException.of(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "OpenAI embeddings 不支持 taskType", provider);
		}

		EmbeddingCreateParams params = buildParams(request, model, extraBody);
		long startNanos = System.nanoTime();

		try {
			EmbeddingResponse response = createEmbeddings(params, request, traceId);
			CallLogger.logEmbeddingCall(provider, model, request.getInputs().size(), elapsedMillis(startNanos), traceId, response.getUsage(), null);
			return response;
		} catch (CommonLlmException exception) {
			CallLogger.logEmbeddingCall(provider, model, request.getInputs().size(), elapsedMillis(startNanos), traceId, null, exception.getErrorInfo());
			throw exception;
		}
	}

	/**
	 * Java SDK 未指定 encoding_format 时发送 base64，这里显式指定 float 与其他语言保持一致
	 */
	private static EmbeddingCreateParams buildParams(EmbeddingRequest request, String model, Map<String, Object> extraBody) {
		EmbeddingCreateParams.Builder builder = EmbeddingCreateParams.builder()
			.model(model)
			.inputOfArrayOfStrings(request.getInputs())
			.encodingFormat(EmbeddingCreateParams.EncodingFormat.FLOAT);

		if (request.getDimensions() != null) {
			builder.dimensions(request.getDimensions().longValue());
		}

		for (Map.Entry<String, Object> extraEntry : extraBody.entrySet()) {
			builder.putAdditionalBodyProperty(extraEntry.getKey(), JsonValue.from(extraEntry.getValue()));
		}

		return builder.build();
	}

	private EmbeddingResponse createEmbeddings(EmbeddingCreateParams params, EmbeddingRequest request, String traceId) {
		String provider = config.getInstanceName();

		try (HttpResponseFor<CreateEmbeddingResponse> rawResponse = client.embeddings().withRawResponse().create(params, buildRequestOptions(request))) {
			CreateEmbeddingResponse response = rawResponse.parse();
			List<EmbeddingVector> embeddings = mapEmbeddings(provider, response.data(), request.getInputs().size());
			return new EmbeddingResponse(provider, response.model(), embeddings, mapUsage(response), traceId, OpenAiSupport.readRequestId(rawResponse.headers()));
		} catch (RuntimeException exception) {
			throw OpenAiSupport.mapException(exception, provider);
		}
	}

	/**
	 * 按 data[].index 排回 inputs 顺序，下标重复、越界或未覆盖全部输入时报 PROVIDER_ERROR
	 */
	private static List<EmbeddingVector> mapEmbeddings(String provider, List<Embedding> vendorEmbeddings, int inputCount) {
		EmbeddingVector[] orderedVectors = new EmbeddingVector[inputCount];

		for (Embedding vendorEmbedding : vendorEmbeddings) {
			long vendorIndex = vendorEmbedding.index();

			if (vendorIndex < 0 || vendorIndex >= inputCount) {
				throw EmbeddingRequestValidator.vectorMismatchError(provider, "index 越界：" + vendorIndex);
			}

			int index = (int) vendorIndex;

			if (orderedVectors[index] != null) {
				throw EmbeddingRequestValidator.vectorMismatchError(provider, "index 重复：" + index);
			}

			orderedVectors[index] = EmbeddingVector.fromFloats(index, vendorEmbedding.embedding());
		}

		List<EmbeddingVector> embeddings = new ArrayList<>(inputCount);

		for (int index = 0; index < inputCount; index++) {
			if (orderedVectors[index] == null) {
				throw EmbeddingRequestValidator.vectorMismatchError(provider, "缺少 index " + index + " 的向量");
			}

			embeddings.add(orderedVectors[index]);
		}

		return embeddings;
	}

	private static EmbeddingUsage mapUsage(CreateEmbeddingResponse response) {
		Optional<CreateEmbeddingResponse.Usage> vendorUsage = response._usage().asKnown();

		if (vendorUsage.isEmpty()) {
			return new EmbeddingUsage(null);
		}

		return new EmbeddingUsage(vendorUsage.get().promptTokens());
	}

	@Override
	public boolean supports(String feature) {
		return EmbeddingFeature.EMBEDDINGS.getValue().equals(feature);
	}

	/**
	 * 返回与 OpenAiModelClient 共用的 com.openai.client.OpenAIClient
	 */
	@Override
	public Object nativeClient() {
		return client;
	}

	/**
	 * SDK 客户端由 OpenAiModelClient 关闭，这里没有自有资源需要释放
	 */
	@Override
	public void close() {
		isClosed = true;
	}

	/**
	 * 请求未指定 timeoutSeconds 时沿用客户端上的实例 timeout_seconds
	 */
	private RequestOptions buildRequestOptions(EmbeddingRequest request) {
		if (request.getTimeoutSeconds() == null) {
			return RequestOptions.none();
		}

		Timeout timeout = Timeout.builder().connect(toDuration(config.getConnectTimeoutSeconds())).request(toDuration(request.getTimeoutSeconds())).build();
		return RequestOptions.builder().timeout(timeout).build();
	}

	private String resolveTraceId(EmbeddingRequest request) {
		if (request.getTraceId() != null && !request.getTraceId().isBlank()) {
			return request.getTraceId();
		}

		return idGenerator.newTraceId();
	}

	private static Duration toDuration(double seconds) {
		return Duration.ofMillis(Math.round(seconds * 1000));
	}

	private static long elapsedMillis(long startNanos) {
		return Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
	}
}
