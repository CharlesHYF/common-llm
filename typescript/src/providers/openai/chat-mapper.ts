/**
 * 在统一契约与 OpenAI Chat Completions 的请求、响应、流式分片之间转换
 * 创建日期：2026-11-16
 * 修改日期：2026-12-31
 */

import { createError } from "../../core/errors.js";
import {
	isRecord,
	readArray,
	readNumber,
	readRecord,
	readString,
	toPlainRecord,
} from "../../core/json.js";
import { buildModelResponse, hasReasoningSettings, isBlankToolField, resolveFileSource } from "../../core/model-support.js";
import { buildImageUrl, validateBase64Filename } from "./responses-mapper.js";

import type { ChatCompletionContentPart } from "openai/resources/chat/completions";
import type { JsonRecord } from "../../core/json.js";
import type { ModelEventSequencer } from "../../core/model-support.js";
import type {
	FilePart,
	FinishReason,
	Message,
	ModelEvent,
	ModelRequest,
	ModelResponse,
	ResponseContentPart,
	Usage,
} from "../../core/types.js";
import type { ResponseConversionContext } from "./responses-mapper.js";

interface ToolCallAccumulator {
	id: string;
	name: string;
	arguments: string;
}

// 这些字段由本库映射，providerOptions 不能重复指定
export const CHAT_MAPPED_KEYS: ReadonlySet<string> = new Set([
	"model",

	"messages",

	"temperature",

	"max_completion_tokens",

	"tools",

	"tool_choice",

	"response_format",

	"stream",

	"stream_options",
]);

// 请求设置了 reasoning 时 reasoning_effort 也是已映射字段
export const CHAT_REASONING_MAPPED_KEYS: ReadonlySet<string> = new Set([
	...CHAT_MAPPED_KEYS,

	"reasoning_effort",
]);

/**
 * 组装 chat.completions.create 的请求体，system 消息保留为 system 角色
 */
export function buildChatBody(request: ModelRequest, model: string, extraBody: JsonRecord): JsonRecord {
	const body: JsonRecord = {
		...extraBody,
		model,
		messages: buildChatMessages(request.messages, request.provider),
	};

	if (request.temperature !== undefined && request.temperature !== null) {
		body.temperature = request.temperature;
	}

	if (request.maxOutputTokens !== undefined && request.maxOutputTokens !== null) {
		body.max_completion_tokens = request.maxOutputTokens;
	}

	if (request.tools && request.tools.length > 0) {
		const tools: JsonRecord[] = [];

		for (const tool of request.tools) {
			tools.push({
				type: "function",
				function: {
					name: tool.name,
					description: tool.description ?? undefined,
					parameters: tool.parameters,
				},
			});
		}

		body.tools = tools;
	}

	if (request.toolChoice && request.toolChoice.type === "tool") {
		body.tool_choice = {
			type: "function",
			function: {
				name: request.toolChoice.name,
			},
		};
	} else if (request.toolChoice) {
		body.tool_choice = request.toolChoice.type;
	}

	if (request.responseFormat && request.responseFormat.type === "json_schema") {
		body.response_format = {
			type: "json_schema",
			json_schema: {
				name: request.responseFormat.name,
				schema: request.responseFormat.schema,
				strict: request.responseFormat.strict ?? undefined,
			},
		};
	} else if (request.responseFormat && request.responseFormat.type === "text") {
		body.response_format = {
			type: "text",
		};
	}

	if (hasReasoningSettings(request.reasoning)) {
		applyChatReasoning(request.reasoning, body, request.provider);
	}

	return body;
}

/**
 * 映射 reasoning 参数，Chat Completions 只有 reasoning_effort，没有思考预算与返回思考内容的参数
 */
function applyChatReasoning(reasoning: NonNullable<ModelRequest["reasoning"]>, body: JsonRecord, provider: string): void {
	if (reasoning.budgetTokens !== undefined && reasoning.budgetTokens !== null) {
		throw createError("SDK_UNSUPPORTED_FEATURE", "OpenAI Chat Completions 不支持 reasoning.budgetTokens", {
			provider,
		});
	}

	if (reasoning.includeContent === true) {
		throw createError("SDK_UNSUPPORTED_FEATURE", "OpenAI Chat Completions 不支持 reasoning.includeContent", {
			provider,
		});
	}

	if (reasoning.effort !== undefined && reasoning.effort !== null) {
		body.reasoning_effort = reasoning.effort;
	}
}

function buildChatMessages(messages: readonly Message[], provider: string): JsonRecord[] {
	const chatMessages: JsonRecord[] = [];

	for (const message of messages) {
		if (message.role === "tool") {
			for (const part of message.content) {
				if (part.type !== "tool_result") {
					continue;
				}

				chatMessages.push({
					role: "tool",
					tool_call_id: part.toolCallId,
					content: part.content,
				});
			}

			continue;
		}

		if (message.role === "assistant") {
			chatMessages.push(buildAssistantMessage(message));
			continue;
		}

		// system 消息只接受文本，content 统一为拼接后的字符串，没有非空文本时不发送
		if (message.role === "system") {
			const systemText = joinTextParts(message.content);

			if (systemText !== "") {
				chatMessages.push({
					role: "system",
					content: systemText,
				});
			}

			continue;
		}

		chatMessages.push({
			role: message.role,
			content: buildChatContent(message, provider),
		});
	}

	return chatMessages;
}

/**
 * 按顺序拼接全部 text 片段，片段之间不插入分隔符
 */
function joinTextParts(parts: Message["content"]): string {
	const texts: string[] = [];

	for (const part of parts) {
		if (part.type === "text") {
			texts.push(part.text);
		}
	}

	return texts.join("");
}

function buildChatContent(message: Message, provider: string): string | JsonRecord[] {
	const hasMediaPart = message.content.some((part) => part.type === "image" || part.type === "file");

	if (!hasMediaPart) {
		return joinTextParts(message.content);
	}

	const content: JsonRecord[] = [];

	for (const part of message.content) {
		if (part.type === "text") {
			content.push({
				type: "text",
				text: part.text,
			});
			continue;
		}

		if (part.type === "image") {
			content.push({
				type: "image_url",
				image_url: {
					url: buildImageUrl(part.url, part.base64, part.mimeType),
				},
			});
			continue;
		}

		if (part.type === "file") {
			content.push({
				...buildChatFilePart(part, provider),
			});
		}
	}

	return content;
}

/**
 * 把 file 片段转为 file 内容片段，Chat Completions 只接受 PDF 且没有 URL 来源，base64 必须带非空 filename
 */
function buildChatFilePart(part: FilePart, provider: string): ChatCompletionContentPart.File {
	const source = resolveFileSource(part);

	if (source.kind === "url") {
		throw createError("SDK_UNSUPPORTED_FEATURE", "OpenAI Chat Completions 不支持 url 来源的 file 片段", {
			provider,
		});
	}

	if (part.mimeType !== "application/pdf") {
		throw createError("SDK_UNSUPPORTED_FEATURE", `OpenAI Chat Completions 的 file 片段只支持 application/pdf，不支持 ${part.mimeType}`, {
			provider,
		});
	}

	if (source.kind === "fileId") {
		return {
			type: "file",
			file: {
				file_id: source.value,
			},
		};
	}

	return {
		type: "file",
		file: {
			file_data: `data:${part.mimeType};base64,${source.value}`,
			filename: validateBase64Filename(part, provider),
		},
	};
}

/**
 * 组装 assistant 消息，text 非空的 reasoning part 按顺序拼接为 reasoning_content
 */
function buildAssistantMessage(message: Message): JsonRecord {
	const texts: string[] = [];
	const reasoningTexts: string[] = [];
	const toolCalls: JsonRecord[] = [];

	for (const part of message.content) {
		if (part.type === "text") {
			texts.push(part.text);
			continue;
		}

		if (part.type === "reasoning") {
			if (part.text !== null && part.text !== undefined) {
				reasoningTexts.push(part.text);
			}

			continue;
		}

		if (part.type === "tool_call") {
			toolCalls.push({
				id: part.id,
				type: "function",
				function: {
					name: part.name,
					arguments: part.arguments,
				},
			});
		}
	}

	const assistantMessage: JsonRecord = {
		role: "assistant",
		content: texts.length > 0 ? texts.join("") : null,
	};

	if (reasoningTexts.length > 0) {
		assistantMessage.reasoning_content = reasoningTexts.join("");
	}

	if (toolCalls.length > 0) {
		assistantMessage.tool_calls = toolCalls;
	}

	return assistantMessage;
}

export function convertChatFinishReason(finishReason: string | null): FinishReason {
	if (finishReason === "stop") {
		return "stop";
	}

	if (finishReason === "length") {
		return "length";
	}

	if (finishReason === "tool_calls" || finishReason === "function_call") {
		return "tool_calls";
	}

	if (finishReason === "content_filter") {
		return "content_filter";
	}

	return "other";
}

export function convertChatUsage(rawUsage: unknown): Usage {
	const promptDetails = readRecord(rawUsage, "prompt_tokens_details");
	const completionDetails = readRecord(rawUsage, "completion_tokens_details");

	return {
		inputTokens: readNumber(rawUsage, "prompt_tokens"),
		outputTokens: readNumber(rawUsage, "completion_tokens"),
		cachedInputTokens: readNumber(promptDetails, "cached_tokens"),
		reasoningTokens: readNumber(completionDetails, "reasoning_tokens"),
		totalTokens: readNumber(rawUsage, "total_tokens"),
	};
}

function validateChatCounts(fields: unknown, provider: string, ...names: string[]): void {
	if (fields == null) {
		return;
	}

	if (!isRecord(fields)) {
		throw createError("PROVIDER_ERROR", "模型用量必须为对象", {
			provider,
		});
	}

	for (const name of names) {
		const value = fields[name];
		if (value != null && (typeof value !== "number" || !Number.isSafeInteger(value) || value < 0)) {
			throw createError("PROVIDER_ERROR", "模型用量必须为非负整数", {
				provider,
			});
		}
	}
}

function validateChatHeader(payload: unknown, provider: string): void {
	if (!isRecord(payload) || (payload.id != null && typeof payload.id !== "string") || (payload.model != null && typeof payload.model !== "string")) {
		throw createError("PROVIDER_ERROR", "响应标识或模型类型无效", {
			provider,
		});
	}

	if (payload.choices != null && (!Array.isArray(payload.choices) || payload.choices.includes(null))) {
		throw createError("PROVIDER_ERROR", "模型候选列表无效", {
			provider,
		});
	}

	validateChatCounts(payload.usage, provider, "prompt_tokens", "completion_tokens", "total_tokens");
	if (isRecord(payload.usage)) {
		validateChatCounts(payload.usage.prompt_tokens_details, provider, "cached_tokens");
		validateChatCounts(payload.usage.completion_tokens_details, provider, "reasoning_tokens");
	}
}

function validateChatChoice(choice: unknown, provider: string): void {
	if (!isRecord(choice) || (choice.index != null && (typeof choice.index !== "number" || !Number.isInteger(choice.index) || choice.index < 0 || choice.index > 2147483647))
		|| (choice.finish_reason != null && typeof choice.finish_reason !== "string")) {
		throw createError("PROVIDER_ERROR", "候选序号或结束原因无效", {
			provider,
		});
	}

	for (const message of [choice.message, choice.delta]) {
		if (message != null && (!isRecord(message) || (message.content != null && typeof message.content !== "string")
			|| (message.reasoning_content != null && typeof message.reasoning_content !== "string"))) {
			throw createError("PROVIDER_ERROR", "候选内容类型无效", {
				provider,
			});
		}
	}
}

function validateChatTools(message: JsonRecord, provider: string, requestId: string | null | undefined): void {
	if (message.tool_calls == null) {
		return;
	}

	if (Array.isArray(message.tool_calls)) {
		for (const tool of message.tool_calls) {
			if (!isRecord(tool) || (tool.function != null && (!isRecord(tool.function)
				|| (tool.function.arguments != null && typeof tool.function.arguments !== "string")))) {
				throw createError("PROVIDER_ERROR", "工具调用或参数类型无效", {
					provider,
					requestId: requestId ?? null,
				});
			}
		}

		return;
	}

	throw createError("PROVIDER_ERROR", "工具调用列表无效", {
		provider,
		requestId: requestId ?? null,
	});
}

/**
 * 把 ChatCompletion 对象转换为 ModelResponse，只取第一个 choice
 */
export function convertChatCompletion(completion: unknown, context: ResponseConversionContext): ModelResponse {
	const choice = readArray(completion, "choices")[0];
	if (!choice) {
		throw createError("PROVIDER_ERROR", "Chat Completions 响应没有 choices", {
			provider: context.provider,
			requestId: context.requestId,
		});
	}

	validateChatHeader(completion, context.provider);
	validateChatChoice(choice, context.provider);
	const message = readRecord(choice, "message");
	const contentParts: ResponseContentPart[] = [];
	const reasoningContent = readString(message, "reasoning_content");
	const content = readString(message, "content");

	// reasoning_content 是 DeepSeek 等兼容端点的扩展字段，放在 text 与 tool_call 之前
	if (reasoningContent) {
		contentParts.push({
			type: "reasoning",
			id: null,
			text: reasoningContent,
			signature: null,
			redacted: false,
		});
	}

	if (content) {
		contentParts.push({
			type: "text",
			text: content,
		});
	}

	const assignedIds = new Set<string>();
	validateChatTools(message, context.provider, context.requestId);
	for (const toolCall of readArray(message, "tool_calls")) {
		const toolFunction = readRecord(toolCall, "function");
		const id = readString(toolCall, "id") ?? "";
		const name = readString(toolFunction, "name") ?? "";
		if (isBlankToolField(id) || isBlankToolField(name) || assignedIds.has(id)) {
			throw createError("PROVIDER_ERROR", "工具调用标识重复或标识、名称为空", {
				provider: context.provider,
				requestId: context.requestId,
			});
		}

		assignedIds.add(id);
		contentParts.push({
			type: "tool_call",
			id,
			name,
			arguments: readString(toolFunction, "arguments") ?? "",
		});
	}

	const finishReason = readString(choice, "finish_reason");
	let rawResponse: JsonRecord | null = null;

	if (context.includeRawResponse) {
		rawResponse = toPlainRecord(completion);
	}

	return buildModelResponse({
		provider: context.provider,
		model: readString(completion, "model"),
		id: readString(completion, "id"),
		contentParts,
		finishReason: convertChatFinishReason(finishReason),
		vendorFinishReason: finishReason,
		effectiveTier: readString(completion, "service_tier"),
		usage: convertChatUsage(readRecord(completion, "usage")),
		traceId: context.traceId,
		requestId: context.requestId,
		rawResponse,
	});
}

/**
 * 把 ChatCompletionChunk 流转换为 ModelEvent，第一个分片发出 started，末尾 usage 分片的 choices 为空
 */
export async function* convertChatStream(
	chunks: AsyncIterable<unknown>,
	sequencer: ModelEventSequencer,
	context: ResponseConversionContext,
): AsyncGenerator<ModelEvent> {
	let model: string | null = null;
	let responseId: string | null = null;
	let finishReason: string | null = null;
	let usage: Usage | null = null;
	const textParts: string[] = [];
	const reasoningParts: string[] = [];
	const toolCalls: Map<number, ToolCallAccumulator> = new Map();
	const toolIndexes: Map<number, number> = new Map();
	const assignedIds = new Set<string>();

	let effectiveTier: string | null = null;
	for await (const chunk of chunks) {
		effectiveTier = readString(chunk, "service_tier") ?? effectiveTier;
		validateChatHeader(chunk, context.provider);
		if (!sequencer.hasStarted) {
			model = readString(chunk, "model");
			responseId = readString(chunk, "id");
			yield sequencer.started(model, responseId);
		}

		if (isRecord(chunk) && isRecord(chunk.usage)) {
			usage = convertChatUsage(chunk.usage);
			sequencer.execution.usage = usage;
		}

		const choices = readArray(chunk, "choices");
		const indexes = new Set<number>();
		for (const choice of choices) {
			validateChatChoice(choice, context.provider);
			const index = readNumber(choice, "index") ?? 0;
			if (indexes.has(index)) {
				throw createError("PROVIDER_ERROR", "模型候选序号重复", {
					provider: context.provider,
				});
			}

			indexes.add(index);
		}

		for (const choice of choices) {
			if ((readNumber(choice, "index") ?? 0) !== 0) {
				continue;
			}

			const delta = readRecord(choice, "delta");
			if (finishReason) {
				if (readString(choice, "finish_reason")?.trim() || Object.values(delta).some((value) => value != null && value !== "")) {
					throw createError("PROVIDER_ERROR", "模型候选结束后仍有响应", context);
				}

				continue;
			}

			const reasoningContent = readString(delta, "reasoning_content");
			const content = readString(delta, "content");

			if (reasoningContent) {
				reasoningParts.push(reasoningContent);
				yield sequencer.reasoningDelta(reasoningContent);
			}

			if (content) {
				textParts.push(content);
				yield sequencer.textDelta(content);
			}

			validateChatTools(delta, context.provider, context.requestId);
			for (const toolDelta of readArray(delta, "tool_calls")) {
				const toolFunction = readRecord(toolDelta, "function");
				const vendorIndex = isRecord(toolDelta) ? toolDelta.index ?? 0 : null;
				if (!isRecord(toolDelta) || typeof vendorIndex !== "number" || !Number.isInteger(vendorIndex) || vendorIndex < 0 || vendorIndex > 2147483647
					|| (toolDelta.id != null && typeof toolDelta.id !== "string") || (toolFunction.name != null && typeof toolFunction.name !== "string")) {
					throw createError("PROVIDER_ERROR", "工具调用序号、标识或名称无效", {
						provider: context.provider,
						requestId: context.requestId,
					});
				}

				const argumentsDelta = readString(toolFunction, "arguments") ?? "";
				const callId = readString(toolDelta, "id");
				const name = readString(toolFunction, "name");
				let toolIndex = toolIndexes.get(vendorIndex);

				if (toolIndex === undefined) {
					toolIndex = toolIndexes.size;
					toolIndexes.set(vendorIndex, toolIndex);
					toolCalls.set(toolIndex, {
						id: "",
						name: "",
						arguments: "",
					});
				}

				const accumulator = toolCalls.get(toolIndex)!;
				const wasReady = Boolean(accumulator.id && accumulator.name);
				if ((callId && accumulator.id && accumulator.id !== callId) || (name && accumulator.name && accumulator.name !== name)) {
					throw createError("PROVIDER_ERROR", "同一工具调用的标识或名称冲突", {
						provider: context.provider,
						requestId: context.requestId,
					});
				}

				accumulator.id ||= callId || "";
				accumulator.name ||= name || "";
				accumulator.arguments += argumentsDelta;
				if (!accumulator.id || !accumulator.name) {
					continue;
				}

				if (!wasReady) {
					if (isBlankToolField(accumulator.id) || isBlankToolField(accumulator.name) || assignedIds.has(accumulator.id)) {
						throw createError("PROVIDER_ERROR", "工具调用标识重复或标识、名称为空", {
							provider: context.provider,
							requestId: context.requestId,
						});
					}

					assignedIds.add(accumulator.id);
					yield sequencer.toolCallDelta(toolIndex, accumulator.id, accumulator.name, accumulator.arguments);
				} else if (argumentsDelta) {
					yield sequencer.toolCallDelta(toolIndex, null, null, argumentsDelta);
				}
			}

			const choiceFinishReason = readString(choice, "finish_reason");

			if (choiceFinishReason?.trim()) {
				finishReason = choiceFinishReason;
			}
		}
	}

	if (!finishReason?.trim()) {
		throw createError("PROVIDER_ERROR", "Chat Completions 流缺少结束原因", {
			provider: context.provider,
			requestId: context.requestId,
			retriable: true,
		});
	}

	const contentParts: ResponseContentPart[] = [];
	const fullReasoning = reasoningParts.join("");
	const fullText = textParts.join("");

	if (fullReasoning !== "") {
		contentParts.push({
			type: "reasoning",
			id: null,
			text: fullReasoning,
			signature: null,
			redacted: false,
		});
	}

	if (fullText !== "") {
		contentParts.push({
			type: "text",
			text: fullText,
		});
	}

	const sortedIndexes = [
		...toolCalls.keys(),
	].sort((left, right) => left - right);

	for (const toolIndex of sortedIndexes) {
		const accumulator = toolCalls.get(toolIndex);

		if (!accumulator?.id || !accumulator.name) {
			throw createError("PROVIDER_ERROR", "工具调用缺少标识或名称", {
				provider: context.provider,
				requestId: context.requestId,
				retriable: true,
			});
		}

		contentParts.push({
			type: "tool_call",
			id: accumulator.id,
			name: accumulator.name,
			arguments: accumulator.arguments,
		});
	}

	if (usage !== null) {
		yield sequencer.usage(usage);
	}

	yield sequencer.completed(buildModelResponse({
		provider: context.provider,
		model,
		id: responseId,
		contentParts,
		finishReason: convertChatFinishReason(finishReason),
		vendorFinishReason: finishReason,
		effectiveTier,
		usage: usage ?? convertChatUsage(null),
		traceId: context.traceId,
		requestId: context.requestId,
	}));
}
