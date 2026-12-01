/**
 * 对两条中文文本调用 embed 并打印每条向量的维度与用量
 * 创建日期：2026-12-01
 * 修改日期：2026-12-01
 */

import { CommonLlm, isCommonLlmError } from "@charleshyf/common-llm";

const provider = process.argv[2] ?? "openai";
const llm = await CommonLlm.create();

try {
	const response = await llm.embed({
		provider,
		inputs: [
			"上海今天天气如何",

			"北京明天会下雨吗",
		],
	});

	for (const embedding of response.embeddings) {
		console.log(`第 ${embedding.index} 条向量维度：${embedding.vector.length}`);
	}

	console.log(`模型：${response.model}`);
	console.log(`输入 token：${response.usage.inputTokens ?? "未返回"}`);
} catch (error) {
	if (isCommonLlmError(error)) {
		console.error(`${error.category}: ${error.message}`);
	} else {
		throw error;
	}
} finally {
	await llm.close();
}
