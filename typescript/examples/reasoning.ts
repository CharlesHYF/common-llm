/**
 * 开启思考并要求返回思考内容，按顺序打印思考片段、正文与思考 token 数
 * 创建日期：2026-12-01
 * 修改日期：2026-12-01
 */

import { CommonLlm, isCommonLlmError } from "@charleshyf/common-llm";

const provider = process.argv[2] ?? "anthropic";
const llm = await CommonLlm.create();

try {
	const response = await llm.generate({
		provider,
		maxOutputTokens: 4096,
		reasoning: {
			effort: "medium",
			includeContent: true,
		},
		messages: [
			{
				role: "user",
				content: [
					{
						type: "text",
						text: "一个笼子里有鸡和兔共 35 只，脚共 94 只，鸡和兔各有多少只",
					},
				],
			},
		],
	});

	for (const part of response.contentParts) {
		if (part.type === "reasoning") {
			// 厂商未返回思考文本或思考块已脱敏时 text 为 null
			console.log(`[思考] ${part.text ?? "(未返回思考文本)"}`);
			continue;
		}

		if (part.type === "text") {
			console.log(part.text);
		}
	}

	console.log(`思考 token：${response.usage.reasoningTokens ?? "未返回"}`);
} catch (error) {
	if (isCommonLlmError(error)) {
		console.error(`${error.category}: ${error.message}`);
	} else {
		throw error;
	}
} finally {
	await llm.close();
}
