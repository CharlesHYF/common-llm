package io.github.charleshyf.commonllm.examples;

import io.github.charleshyf.commonllm.CommonLlm;
import io.github.charleshyf.commonllm.core.CacheControl;
import io.github.charleshyf.commonllm.core.CommonLlmException;
import io.github.charleshyf.commonllm.core.ContentPart;
import io.github.charleshyf.commonllm.core.Message;
import io.github.charleshyf.commonllm.core.MessageRole;
import io.github.charleshyf.commonllm.core.ModelRequest;
import io.github.charleshyf.commonllm.core.ModelResponse;
import io.github.charleshyf.commonllm.core.Usage;

import java.util.List;

/**
 * Prompt caching 示例：在长 system 文本上设置缓存断点并连续请求两次
 * 创建日期：2026-12-01
 * 修改日期：2026-12-01
 */
public final class PromptCachingExample {

	private PromptCachingExample() {
	}

	public static void main(String[] arguments) {
		String provider = arguments.length > 0 ? arguments[0] : "anthropic";
		StringBuilder systemTextBuilder = new StringBuilder("你是天气助手，回答前请遵守以下服务规范。\n");

		// Anthropic 只缓存超过最小长度（约 1024 token）的前缀，因此重复拼接规范条目
		for (int index = 1; index <= 40; index++) {
			systemTextBuilder.append("第 ").append(index).append(" 条：回答天气问题时先说明城市与日期，再给出气温区间、降水概率、风力等级与空气质量，")
				.append("最后结合穿衣、出行与户外运动给出一句建议；数据不确定时明确说明，不编造数值。\n");
		}

		Message system = new Message(MessageRole.SYSTEM, List.of(
			ContentPart.text(systemTextBuilder.toString()).withCacheControl(CacheControl.ephemeral())));
		ModelRequest request = ModelRequest.builder()
			.provider(provider)
			.addMessage(system)
			.addMessage(Message.user("上海今天适合户外跑步吗"))
			.build();

		try (CommonLlm commonLlm = CommonLlm.create()) {
			// 第一次请求写入缓存，第二次请求在缓存有效期内应命中，cachedInputTokens 大于 0
			for (int round = 1; round <= 2; round++) {
				ModelResponse response = commonLlm.generate(request);
				Usage usage = response.getUsage();
				System.out.println("第 " + round + " 次请求 inputTokens=" + usage.getInputTokens() + " cachedInputTokens=" + usage.getCachedInputTokens());
			}
		} catch (CommonLlmException exception) {
			System.err.println("调用失败：" + exception.getErrorInfo());
		}
	}
}
