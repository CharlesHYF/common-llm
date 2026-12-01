/**
 * 读取本地 PDF 并以 base64 文件片段发送，要求模型一句话概括文件内容
 * 创建日期：2026-12-01
 * 修改日期：2026-12-01
 */

import { readFile } from "node:fs/promises";
import path from "node:path";

import { CommonLlm, isCommonLlmError } from "@charleshyf/common-llm";

const pdfPath = process.argv[2];
const provider = process.argv[3] ?? "openai";

if (pdfPath === undefined) {
	console.error("用法：node examples/file-input.ts <PDF 路径> [Provider 实例名，默认 openai]");
	process.exit(1);
}

const pdfBase64 = (await readFile(pdfPath)).toString("base64");
const llm = await CommonLlm.create();

// OpenAI 要求 base64 文件必须带 filename，否则报 CONFIG_INVALID
try {
	const response = await llm.generate({
		provider,
		messages: [
			{
				role: "user",
				content: [
					{
						type: "file",
						mimeType: "application/pdf",
						base64: pdfBase64,
						filename: path.basename(pdfPath),
					},

					{
						type: "text",
						text: "用一句话概括这个文件的内容",
					},
				],
			},
		],
	});
	console.log(response.text);
} catch (error) {
	if (isCommonLlmError(error)) {
		console.error(`${error.category}: ${error.message}`);
	} else {
		throw error;
	}
} finally {
	await llm.close();
}
