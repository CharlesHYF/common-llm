/**
 * 在较长的 system 文本片段上设置缓存断点并连续请求两次，对比缓存命中的输入 token
 * 创建日期：2026-12-01
 * 修改日期：2026-12-01
 */

import { CommonLlm, isCommonLlmError } from "@charleshyf/common-llm";

import type { ModelRequest } from "@charleshyf/common-llm";

const provider = process.argv[2] ?? "anthropic";
const ruleCount = 30;
const llm = await CommonLlm.create();

// Anthropic 低于最小缓存长度(约 1024 token)的前缀不会缓存，因此重复拼接规则拉长 system 文本
let systemText = "你是客服知识库助手，回答前必须遵守以下全部规则。\n";

for (let ruleIndex = 1; ruleIndex <= ruleCount; ruleIndex++) {
	systemText += `规则 ${ruleIndex}：回答只引用知识库中已有的条目，条目不存在时明确告知用户无法回答，不推测价格、库存与发货时间，涉及退款时先核对订单状态再给出处理步骤。\n`;
}

const request: ModelRequest = {
	provider,
	maxOutputTokens: 256,
	messages: [
		{
			role: "system",
			content: [
				{
					type: "text",
					text: systemText,
					cacheControl: {
						type: "ephemeral",
					},
				},
			],
		},

		{
			role: "user",
			content: [
				{
					type: "text",
					text: "我的订单还没发货，可以退款吗",
				},
			],
		},
	],
};

try {
	// 两次请求的 system 前缀完全相同，第二次应命中第一次写入的缓存
	for (let attempt = 1; attempt <= 2; attempt++) {
		const response = await llm.generate(request);
		console.log(`第 ${attempt} 次请求 输入 token：${response.usage.inputTokens ?? "未返回"}，缓存命中 token：${response.usage.cachedInputTokens ?? "未返回"}`);
	}
} catch (error) {
	if (isCommonLlmError(error)) {
		console.error(`${error.category}: ${error.message}`);
	} else {
		throw error;
	}
} finally {
	await llm.close();
}
