package io.github.charleshyf.commonllm.examples;

import io.github.charleshyf.commonllm.CommonLlm;
import io.github.charleshyf.commonllm.core.CommonLlmException;
import io.github.charleshyf.commonllm.core.ContentPart;
import io.github.charleshyf.commonllm.core.ContentPartType;
import io.github.charleshyf.commonllm.core.Message;
import io.github.charleshyf.commonllm.core.ModelRequest;
import io.github.charleshyf.commonllm.core.ModelResponse;
import io.github.charleshyf.commonllm.core.Reasoning;
import io.github.charleshyf.commonllm.core.ReasoningEffort;

/**
 * 思考示例：开启思考并按顺序打印思考内容与正文
 * 创建日期：2026-12-01
 * 修改日期：2026-12-01
 */
public final class ReasoningExample {

	private ReasoningExample() {
	}

	public static void main(String[] arguments) {
		String provider = arguments.length > 0 ? arguments[0] : "anthropic";

		try (CommonLlm commonLlm = CommonLlm.create()) {
			// Anthropic 的 max_tokens 需要容纳思考内容，因此显式放宽输出上限
			ModelRequest request = ModelRequest.builder()
				.provider(provider)
				.maxOutputTokens(4096L)
				.reasoning(Reasoning.builder().effort(ReasoningEffort.MEDIUM).includeContent(true).build())
				.addMessage(Message.user("一个笼子里有鸡和兔共 35 只，脚共 94 只，鸡和兔各有多少只"))
				.build();
			ModelResponse response = commonLlm.generate(request);

			for (ContentPart contentPart : response.getContentParts()) {
				if (contentPart.getType() == ContentPartType.REASONING && contentPart.getText() != null) {
					System.out.println("[思考] " + contentPart.getText());
				} else if (contentPart.getType() == ContentPartType.TEXT) {
					System.out.println(contentPart.getText());
				}
			}

			System.out.println("reasoningTokens=" + response.getUsage().getReasoningTokens());
		} catch (CommonLlmException exception) {
			System.err.println("调用失败：" + exception.getErrorInfo());
		}
	}
}
