package io.github.charleshyf.commonllm.core;

/**
 * 校验 Embedding 请求的公共规则并解析模型名与向量数量
 * 创建日期：2026-11-30
 * 修改日期：2026-11-30
 */
public final class EmbeddingRequestValidator {

	private EmbeddingRequestValidator() {
	}

	/**
	 * 校验 inputs 与 dimensions，返回请求模型或配置 default_embedding_model
	 */
	public static String validateAndResolveModel(EmbeddingRequest request, String defaultEmbeddingModel, String provider) {
		if (request.getInputs() == null || request.getInputs().isEmpty()) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "inputs 至少需要 1 条", provider);
		}

		// 只拦截长度为 0 的字符串，只含空白的字符串原样发送
		for (String input : request.getInputs()) {
			if (input == null || input.isEmpty()) {
				throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "inputs 中的元素不能为 null 或空字符串", provider);
			}
		}

		if (request.getDimensions() != null && request.getDimensions() < 1) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "dimensions 必须大于等于 1", provider);
		}

		if (request.getModel() != null && !request.getModel().isEmpty()) {
			return request.getModel();
		}

		if (defaultEmbeddingModel != null && !defaultEmbeddingModel.isEmpty()) {
			return defaultEmbeddingModel;
		}

		throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "未指定 embedding 模型：请求 model 与配置 default_embedding_model 均为空", provider);
	}

	/**
	 * 厂商返回的向量数量或下标与 inputs 不符时报 PROVIDER_ERROR，不可重试
	 */
	public static CommonLlmException vectorMismatchError(String provider, String detail) {
		return CommonLlmException.of(ErrorCategory.PROVIDER_ERROR, "厂商返回的向量与输入不对应：" + detail, provider);
	}
}
