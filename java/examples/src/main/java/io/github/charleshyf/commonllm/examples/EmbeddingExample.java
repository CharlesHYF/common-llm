package io.github.charleshyf.commonllm.examples;

import io.github.charleshyf.commonllm.CommonLlm;
import io.github.charleshyf.commonllm.core.CommonLlmException;
import io.github.charleshyf.commonllm.core.EmbeddingRequest;
import io.github.charleshyf.commonllm.core.EmbeddingResponse;
import io.github.charleshyf.commonllm.core.EmbeddingVector;

import java.util.List;

/**
 * 向量化示例：对两条中文文本生成向量并打印维度与用量
 * 创建日期：2026-12-01
 * 修改日期：2026-12-01
 */
public final class EmbeddingExample {

	private EmbeddingExample() {
	}

	public static void main(String[] arguments) {
		String provider = arguments.length > 0 ? arguments[0] : "openai";

		try (CommonLlm commonLlm = CommonLlm.create()) {
			EmbeddingResponse response = commonLlm.embed(EmbeddingRequest.builder()
				.provider(provider)
				.inputs(List.of("上海今天天气如何", "北京明天会下雨吗"))
				.build());

			for (EmbeddingVector embedding : response.getEmbeddings()) {
				System.out.println("index=" + embedding.getIndex() + " 维度=" + embedding.getVector().size());
			}

			System.out.println("model=" + response.getModel() + " inputTokens=" + response.getUsage().getInputTokens());
		} catch (CommonLlmException exception) {
			System.err.println("向量化失败：" + exception.getErrorInfo());
		}
	}
}
