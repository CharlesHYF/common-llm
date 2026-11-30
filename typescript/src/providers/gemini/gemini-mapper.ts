/**
 * 在统一契约与 Gemini generateContent 的请求、响应、流式分片之间转换
 * 创建日期：2026-11-16
 * 修改日期：2026-11-30
 */

import {
	compactJson,
	isRecord,
	readArray,
	readNumber,
	readRecord,
	readString,
	toPlainRecord,
} from "../../core/json.js";
import {
	buildModelResponse,
	hasReasoningSettings,
	parseToolArguments,
	resolveFileSource,
} from "../../core/model-support.js";

import type { Part } from "@google/genai";
import type { JsonRecord } from "../../core/json.js";
import type { ModelEventSequencer } from "../../core/model-support.js";
import type {
	FilePart,
	FinishReason,
	Message,
	ModelEvent,
	ModelRequest,
	ModelResponse,
	ReasoningPart,
	ResponseContentPart,
	ToolCallPart,
	Usage,
} from "../../core/types.js";

export interface GeminiConversionContext {
	provider: string;
	traceId: string;
	includeRawResponse: boolean;
}

export interface GeminiRequestParts {
	contents: JsonRecord[];
	config: JsonRecord;
}

interface CandidateParts {
	vendorParts: JsonRecord[];
	finishReason: string | null;
}

// 这些字段由本库映射，providerOptions 经 httpOptions.extraBody 透传时不能重复指定
export const GEMINI_MAPPED_KEYS: ReadonlySet<string> = new Set([
	"contents",

	"systemInstruction",

	"generationConfig",

	"tools",

	"toolConfig",
]);

const GEMINI_GENERATED_CALL_ID_PREFIX = "gemini_call_";

const GEMINI_CONTENT_FILTER_REASONS: ReadonlySet<string> = new Set([
	"SAFETY",

	"RECITATION",

	"BLOCKLIST",

	"PROHIBITED_CONTENT",

	"SPII",

	"IMAGE_SAFETY",
]);

/**
 * 组装 models.generateContent 的 contents 与 config，system 消息映射为 systemInstruction
 */
export function buildGeminiRequest(request: ModelRequest, provider: string): GeminiRequestParts {
	const config: JsonRecord = {};
	const systemParts = buildSystemParts(request.messages);

	if (systemParts.length > 0) {
		config.systemInstruction = {
			parts: systemParts,
		};
	}

	if (request.temperature !== undefined && request.temperature !== null) {
		config.temperature = request.temperature;
	}

	if (request.maxOutputTokens !== undefined && request.maxOutputTokens !== null) {
		config.maxOutputTokens = request.maxOutputTokens;
	}

	if (request.tools && request.tools.length > 0) {
		const functionDeclarations: JsonRecord[] = [];

		for (const tool of request.tools) {
			functionDeclarations.push({
				name: tool.name,
				description: tool.description ?? undefined,
				parametersJsonSchema: tool.parameters,
			});
		}

		config.tools = [
			{
				functionDeclarations,
			},
		];
	}

	if (request.toolChoice) {
		config.toolConfig = {
			functionCallingConfig: buildFunctionCallingConfig(request.toolChoice),
		};
	}

	if (request.responseFormat && request.responseFormat.type === "json_schema") {
		config.responseMimeType = "application/json";
		config.responseJsonSchema = request.responseFormat.schema;
	} else if (request.responseFormat && request.responseFormat.type === "text") {
		config.responseMimeType = "text/plain";
	}

	if (hasReasoningSettings(request.reasoning)) {
		config.thinkingConfig = buildThinkingConfig(request.reasoning);
	}

	return {
		contents: buildGeminiContents(request.messages, provider),
		config,
	};
}

/**
 * 映射 reasoning 参数：none 映射为 thinkingBudget=0，其余 effort 映射为大写的 thinkingLevel
 */
function buildThinkingConfig(reasoning: NonNullable<ModelRequest["reasoning"]>): JsonRecord {
	const thinkingConfig: JsonRecord = {};

	if (reasoning.effort === "none") {
		thinkingConfig.thinkingBudget = 0;
	} else if (reasoning.effort !== undefined && reasoning.effort !== null) {
		thinkingConfig.thinkingLevel = reasoning.effort.toUpperCase();
	}

	if (reasoning.budgetTokens !== undefined && reasoning.budgetTokens !== null) {
		thinkingConfig.thinkingBudget = reasoning.budgetTokens;
	}

	if (reasoning.includeContent === true) {
		thinkingConfig.includeThoughts = true;
	}

	return thinkingConfig;
}

function buildFunctionCallingConfig(toolChoice: NonNullable<ModelRequest["toolChoice"]>): JsonRecord {
	if (toolChoice.type === "tool") {
		return {
			mode: "ANY",
			allowedFunctionNames: [
				toolChoice.name,
			],
		};
	}

	if (toolChoice.type === "required") {
		return {
			mode: "ANY",
		};
	}

	if (toolChoice.type === "none") {
		return {
			mode: "NONE",
		};
	}

	return {
		mode: "AUTO",
	};
}

/**
 * 每个非空 system text 片段按顺序映射为 systemInstruction 的一个 part，非 text 片段与空文本跳过
 */
function buildSystemParts(messages: readonly Message[]): Part[] {
	const systemParts: Part[] = [];

	for (const message of messages) {
		if (message.role !== "system") {
			continue;
		}

		for (const part of message.content) {
			if (part.type === "text" && part.text !== "") {
				systemParts.push({
					text: part.text,
				});
			}
		}
	}

	return systemParts;
}

function buildGeminiContents(messages: readonly Message[], provider: string): JsonRecord[] {
	const contents: JsonRecord[] = [];
	const toolNames: Map<string, string> = new Map();

	for (const message of messages) {
		if (message.role === "system") {
			continue;
		}

		const parts: JsonRecord[] = [];
		let pendingSignature: string | null = null;

		for (const part of message.content) {
			if (part.type === "reasoning") {
				pendingSignature = appendReasoningPart(part, pendingSignature, parts);
				continue;
			}

			if (part.type === "text") {
				parts.push(attachThoughtSignature({
					text: part.text,
				}, pendingSignature));
				pendingSignature = null;
				continue;
			}

			if (part.type === "image") {
				parts.push(buildImagePart(part.url, part.base64, part.mimeType));
				continue;
			}

			if (part.type === "file") {
				parts.push({
					...buildFilePart(part),
				});
				continue;
			}

			if (part.type === "tool_call") {
				toolNames.set(part.id, part.name);
				parts.push(attachThoughtSignature({
					functionCall: buildFunctionCall(part, provider),
				}, pendingSignature));
				pendingSignature = null;
				continue;
			}

			parts.push({
				functionResponse: {
					id: part.toolCallId,
					name: toolNames.get(part.toolCallId) ?? part.toolCallId,
					response: part.isError === true
						? {
							error: part.content,
						}
						: {
							output: part.content,
						},
				},
			});
		}

		// 消息末尾仍有未挂载的签名时，按厂商要求放在空文本片段上回传
		if (pendingSignature !== null) {
			parts.push({
				text: "",
				thoughtSignature: pendingSignature,
			});
		}

		contents.push({
			role: message.role === "assistant" ? "model" : "user",
			parts,
		});
	}

	return contents;
}

/**
 * 回传 reasoning part：有文本时作为 thought 片段，只有签名时返回待挂载到下一个 text 或 tool_call 片段的签名
 */
function appendReasoningPart(part: ReasoningPart, pendingSignature: string | null, parts: JsonRecord[]): string | null {
	const signature = part.signature === "" ? null : part.signature ?? null;

	if (part.text !== null && part.text !== undefined) {
		parts.push(attachThoughtSignature({
			text: part.text,
			thought: true,
		}, signature));

		return pendingSignature;
	}

	if (signature === null) {
		return pendingSignature;
	}

	// 连续出现两个只有签名的 reasoning part 时，前一个签名单独放在空文本片段上
	if (pendingSignature !== null) {
		parts.push({
			text: "",
			thoughtSignature: pendingSignature,
		});
	}

	return signature;
}

function attachThoughtSignature(part: JsonRecord, signature: string | null): JsonRecord {
	if (signature !== null) {
		part.thoughtSignature = signature;
	}

	return part;
}

function buildFunctionCall(part: ToolCallPart, provider: string): JsonRecord {
	const functionCall: JsonRecord = {
		name: part.name,
		args: parseToolArguments(part.arguments, provider),
	};

	if (!part.id.startsWith(GEMINI_GENERATED_CALL_ID_PREFIX)) {
		functionCall.id = part.id;
	}

	return functionCall;
}

function buildImagePart(url: string | undefined, base64: string | undefined, mimeType: string | undefined): JsonRecord {
	if (url) {
		return {
			fileData: {
				fileUri: url,
				mimeType,
			},
		};
	}

	return {
		inlineData: {
			mimeType,
			data: base64,
		},
	};
}

/**
 * 把 file 片段转为 inlineData 或 fileData，mimeType 原样发送，filename 不发送
 */
function buildFilePart(part: FilePart): Part {
	const source = resolveFileSource(part);

	if (source.kind === "base64") {
		return {
			inlineData: {
				mimeType: part.mimeType,
				data: source.value,
			},
		};
	}

	return {
		fileData: {
			mimeType: part.mimeType,
			fileUri: source.value,
		},
	};
}

export function convertGeminiUsage(rawUsage: unknown): Usage {
	return {
		inputTokens: readNumber(rawUsage, "promptTokenCount"),
		outputTokens: readNumber(rawUsage, "candidatesTokenCount"),
		cachedInputTokens: readNumber(rawUsage, "cachedContentTokenCount"),
		reasoningTokens: readNumber(rawUsage, "thoughtsTokenCount"),
		totalTokens: readNumber(rawUsage, "totalTokenCount"),
	};
}

export function convertGeminiFinishReason(finishReason: string | null, hasToolCall: boolean): FinishReason {
	if (hasToolCall) {
		return "tool_calls";
	}

	if (finishReason === "STOP") {
		return "stop";
	}

	if (finishReason === "MAX_TOKENS") {
		return "length";
	}

	if (finishReason !== null && GEMINI_CONTENT_FILTER_REASONS.has(finishReason)) {
		return "content_filter";
	}

	return "other";
}

/**
 * 读取首个候选的原始片段与结束原因
 */
function readCandidateParts(response: unknown): CandidateParts {
	const vendorParts: JsonRecord[] = [];
	const candidate = readArray(response, "candidates")[0];

	if (!isRecord(candidate)) {
		return {
			vendorParts,
			finishReason: null,
		};
	}

	for (const part of readArray(readRecord(candidate, "content"), "parts")) {
		if (isRecord(part)) {
			vendorParts.push(part);
		}
	}

	return {
		vendorParts,
		finishReason: readString(candidate, "finishReason"),
	};
}

function readThoughtSignature(part: JsonRecord): string | null {
	const signature = readString(part, "thoughtSignature");

	if (signature === "") {
		return null;
	}

	return signature;
}

/**
 * 把单个厂商片段转为标准 part：thought 片段转为 reasoning part，非 thought 片段上的签名转为紧挨在它之前的 reasoning part
 */
function convertGeminiPart(part: JsonRecord, toolCount: number): ResponseContentPart[] {
	const signature = readThoughtSignature(part);

	if (part.thought === true) {
		return [
			buildGeminiReasoningPart(typeof part.text === "string" ? part.text : "", signature),
		];
	}

	const contentParts: ResponseContentPart[] = [];

	if (signature !== null) {
		contentParts.push(buildGeminiReasoningPart(null, signature));
	}

	if (typeof part.text === "string") {
		// 只携带签名的空文本片段不再产生 text part，回传时由 reasoning part 还原
		if (part.text === "" && signature !== null) {
			return contentParts;
		}

		contentParts.push({
			type: "text",
			text: part.text,
		});
		return contentParts;
	}

	if (isRecord(part.functionCall)) {
		const functionCall = part.functionCall;
		contentParts.push({
			type: "tool_call",
			id: readString(functionCall, "id") ?? `${GEMINI_GENERATED_CALL_ID_PREFIX}${toolCount}`,
			name: readString(functionCall, "name") ?? "",
			arguments: compactJson(readRecord(functionCall, "args")),
		});
	}

	return contentParts;
}

function buildGeminiReasoningPart(text: string | null, signature: string | null): ReasoningPart {
	return {
		type: "reasoning",
		id: null,
		text,
		signature,
		redacted: false,
	};
}

function countToolCallParts(parts: readonly ResponseContentPart[]): number {
	let toolCount = 0;

	for (const part of parts) {
		if (part.type === "tool_call") {
			toolCount += 1;
		}
	}

	return toolCount;
}

function hasToolCallPart(parts: readonly ResponseContentPart[]): boolean {
	return parts.some((part) => part.type === "tool_call");
}

/**
 * 流式片段只在与上一个 part 同类且两者对应的厂商片段都不带签名时合并，避免把签名挪到别的片段上
 */
function canMergeGeminiPart(part: JsonRecord, finalParts: readonly ResponseContentPart[], isLastSigned: boolean): boolean {
	const lastPart = finalParts[finalParts.length - 1];

	if (lastPart === undefined || isLastSigned || readThoughtSignature(part) !== null) {
		return false;
	}

	if (part.thought === true) {
		return lastPart.type === "reasoning" && lastPart.text !== null;
	}

	return typeof part.text === "string" && lastPart.type === "text";
}

/**
 * 把 GenerateContentResponse 转换为 ModelResponse，id 取 responseId，model 取 modelVersion
 */
export function convertGeminiResponse(response: unknown, context: GeminiConversionContext): ModelResponse {
	const candidateParts = readCandidateParts(response);
	const contentParts: ResponseContentPart[] = [];
	let rawResponse: JsonRecord | null = null;

	for (const vendorPart of candidateParts.vendorParts) {
		const converted = convertGeminiPart(vendorPart, countToolCallParts(contentParts));

		for (const part of converted) {
			contentParts.push(part);
		}
	}

	if (context.includeRawResponse) {
		rawResponse = toPlainRecord(response);
	}

	return buildModelResponse({
		provider: context.provider,
		model: readString(response, "modelVersion"),
		id: readString(response, "responseId"),
		contentParts,
		finishReason: convertGeminiFinishReason(candidateParts.finishReason, hasToolCallPart(contentParts)),
		vendorFinishReason: candidateParts.finishReason,
		usage: convertGeminiUsage(readRecord(response, "usageMetadata")),
		traceId: context.traceId,
		requestId: null,
		rawResponse,
	});
}

/**
 * 把 generateContentStream 的分片按出现顺序累积为 ModelEvent，函数调用以完整参数作为单个增量发出
 */
export async function* convertGeminiStream(
	chunks: AsyncIterable<unknown>,
	sequencer: ModelEventSequencer,
	context: GeminiConversionContext,
): AsyncGenerator<ModelEvent> {
	let model: string | null = null;
	let responseId: string | null = null;
	let finishReason: string | null = null;
	let rawUsage: JsonRecord | null = null;
	const finalParts: ResponseContentPart[] = [];
	let isLastSigned = false;

	for await (const chunk of chunks) {
		if (!sequencer.hasStarted) {
			model = readString(chunk, "modelVersion");
			responseId = readString(chunk, "responseId");
			yield sequencer.started(model, responseId);
		}

		const candidateParts = readCandidateParts(chunk);

		for (const vendorPart of candidateParts.vendorParts) {
			const lastPart = finalParts[finalParts.length - 1];

			if (canMergeGeminiPart(vendorPart, finalParts, isLastSigned) && lastPart !== undefined && lastPart.type !== "tool_call") {
				lastPart.text = (lastPart.text ?? "") + String(vendorPart.text ?? "");
			} else {
				const converted = convertGeminiPart(vendorPart, countToolCallParts(finalParts));

				for (const part of converted) {
					finalParts.push(part);
				}

				isLastSigned = readThoughtSignature(vendorPart) !== null;
			}

			const fragmentText = typeof vendorPart.text === "string" ? vendorPart.text : "";

			if (vendorPart.thought === true) {
				if (fragmentText !== "") {
					yield sequencer.reasoningDelta(fragmentText);
				}

				continue;
			}

			if (isRecord(vendorPart.functionCall)) {
				const toolPart = finalParts[finalParts.length - 1];

				if (toolPart !== undefined && toolPart.type === "tool_call") {
					yield sequencer.toolCallDelta(countToolCallParts(finalParts) - 1, toolPart.id, toolPart.name, toolPart.arguments);
				}

				continue;
			}

			if (fragmentText !== "") {
				yield sequencer.textDelta(fragmentText);
			}
		}

		if (candidateParts.finishReason) {
			finishReason = candidateParts.finishReason;
		}

		const chunkUsage = readRecord(chunk, "usageMetadata");

		if (Object.keys(chunkUsage).length > 0) {
			rawUsage = chunkUsage;
		}
	}

	if (!sequencer.hasStarted) {
		return;
	}

	const usage = convertGeminiUsage(rawUsage);

	if (rawUsage !== null) {
		yield sequencer.usage(usage);
	}

	yield sequencer.completed(buildModelResponse({
		provider: context.provider,
		model,
		id: responseId,
		contentParts: finalParts,
		finishReason: convertGeminiFinishReason(finishReason, hasToolCallPart(finalParts)),
		vendorFinishReason: finishReason,
		usage,
		traceId: context.traceId,
		requestId: null,
	}));
}
