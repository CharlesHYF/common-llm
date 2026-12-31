/**
 * 在统一契约与 OpenAI Responses API 的请求、响应、流式事件之间转换
 * 创建日期：2026-11-16
 * 修改日期：2026-12-31
 */

import { isDeepStrictEqual } from "node:util";

import { createError, isQuotaError, recordTier } from "../../core/errors.js";
import {
	isRecord,
	readArray,
	readNumber,
	readRecord,
	readString,
	toPlainRecord,
} from "../../core/json.js";
import {
	buildModelResponse,
	collectSystemText,
	hasReasoningSettings,
	parseArgumentObject,
	resolveFileSource,
} from "../../core/model-support.js";

import type { ResponseInputFile } from "openai/resources/responses/responses";
import type { JsonRecord } from "../../core/json.js";
import type { ModelEventSequencer } from "../../core/model-support.js";
import type {
	ContentPart,
	FilePart,
	FinishReason,
	ModelEvent,
	ModelRequest,
	ModelResponse,
	ReasoningPart,
	ResponseContentPart,
	Usage,
} from "../../core/types.js";

export interface ResponseConversionContext {
	provider: string;
	traceId: string;
	requestId: string | null;
	includeRawResponse: boolean;
}

// 这些字段由本库映射，providerOptions 不能重复指定
export const RESPONSES_MAPPED_KEYS: ReadonlySet<string> = new Set([
	"model",

	"input",

	"instructions",

	"temperature",

	"max_output_tokens",

	"tools",

	"tool_choice",

	"text",

	"stream",
]);

// 请求设置了 reasoning 时 reasoning 也是已映射字段，未设置时调用方可经 providerOptions 传入其他档位
export const RESPONSES_REASONING_MAPPED_KEYS: ReadonlySet<string> = new Set([
	...RESPONSES_MAPPED_KEYS,

	"reasoning",
]);

/**
 * 组装 responses.create 的请求体，system 消息映射为 instructions
 */
export function buildResponsesBody(request: ModelRequest, model: string, extraBody: JsonRecord): JsonRecord {
	const body: JsonRecord = {
		...extraBody,
		model,
		input: buildResponsesInput(request),
	};
	const instructions = collectSystemText(request.messages);

	if (instructions !== null) {
		body.instructions = instructions;
	}

	if (request.temperature !== undefined && request.temperature !== null) {
		body.temperature = request.temperature;
	}

	if (request.maxOutputTokens !== undefined && request.maxOutputTokens !== null) {
		body.max_output_tokens = request.maxOutputTokens;
	}

	if (request.tools && request.tools.length > 0) {
		const tools: JsonRecord[] = [];

		for (const tool of request.tools) {
			tools.push({
				type: "function",
				name: tool.name,
				description: tool.description ?? undefined,
				parameters: tool.parameters,
				strict: false,
			});
		}

		body.tools = tools;
	}

	if (request.toolChoice) {
		body.tool_choice = buildResponsesToolChoice(request.toolChoice);
	}

	if (request.responseFormat && request.responseFormat.type === "json_schema") {
		body.text = {
			format: {
				type: "json_schema",
				name: request.responseFormat.name,
				schema: request.responseFormat.schema,
				strict: request.responseFormat.strict ?? undefined,
			},
		};
	} else if (request.responseFormat && request.responseFormat.type === "text") {
		body.text = {
			format: {
				type: "text",
			},
		};
	}

	if (hasReasoningSettings(request.reasoning)) {
		body.reasoning = buildResponsesReasoning(request.reasoning, request.provider);
	}

	return body;
}

/**
 * 映射 reasoning 参数，Responses API 没有思考预算参数
 */
function buildResponsesReasoning(reasoning: NonNullable<ModelRequest["reasoning"]>, provider: string): JsonRecord {
	if (reasoning.budgetTokens !== undefined && reasoning.budgetTokens !== null) {
		throw createError("SDK_UNSUPPORTED_FEATURE", "OpenAI Responses 不支持 reasoning.budgetTokens", {
			provider,
		});
	}

	const vendorReasoning: JsonRecord = {};

	if (reasoning.effort !== undefined && reasoning.effort !== null) {
		vendorReasoning.effort = reasoning.effort;
	}

	if (reasoning.summaryMode || reasoning.includeContent) {
		vendorReasoning.summary = reasoning.summaryMode ?? "auto";
	}

	return vendorReasoning;
}

function buildResponsesToolChoice(toolChoice: NonNullable<ModelRequest["toolChoice"]>): unknown {
	if (toolChoice.type === "tool") {
		return {
			type: "function",
			name: toolChoice.name,
		};
	}

	return toolChoice.type;
}

function buildResponsesInput(request: ModelRequest): JsonRecord[] {
	const items: JsonRecord[] = [];

	for (const message of request.messages) {
		if (message.role === "system") {
			continue;
		}

		if (message.role === "user") {
			items.push({
				role: "user",
				content: buildUserContent(message.content, request.provider),
			});
			continue;
		}

		if (message.role === "assistant") {
			appendAssistantItems(message.content, items);
			continue;
		}

		for (const part of message.content) {
			if (part.type !== "tool_result") {
				continue;
			}

			items.push({
				type: "function_call_output",
				call_id: part.toolCallId,
				output: part.content,
			});
		}
	}

	return items;
}

function buildUserContent(parts: readonly ContentPart[], provider: string): JsonRecord[] {
	const content: JsonRecord[] = [];

	for (const part of parts) {
		if (part.type === "text") {
			content.push({
				type: "input_text",
				text: part.text,
			});
			continue;
		}

		if (part.type === "image") {
			content.push({
				type: "input_image",
				image_url: buildImageUrl(part.url, part.base64, part.mimeType),
				detail: "auto",
			});
			continue;
		}

		if (part.type === "file") {
			content.push({
				...buildInputFile(part, provider),
			});
		}
	}

	return content;
}

/**
 * 校验 base64 文件的 filename，OpenAI 缺少 filename 时返回 400，因此在本地报 CONFIG_INVALID
 */
export function validateBase64Filename(part: FilePart, provider: string): string {
	if (typeof part.filename !== "string" || part.filename === "") {
		throw createError("CONFIG_INVALID", `provider ${provider} 的 base64 文件必须提供非空 filename`, {
			provider,
		});
	}

	return part.filename;
}

/**
 * 把 file 片段转为 input_file 条目，filename 只在 base64 来源时发送且必须非空
 */
function buildInputFile(part: FilePart, provider: string): ResponseInputFile {
	const source = resolveFileSource(part);

	if (source.kind === "url") {
		return {
			type: "input_file",
			file_url: source.value,
		};
	}

	if (source.kind === "fileId") {
		return {
			type: "input_file",
			file_id: source.value,
		};
	}

	return {
		type: "input_file",
		file_data: `data:${part.mimeType};base64,${source.value}`,
		filename: validateBase64Filename(part, provider),
	};
}

/**
 * 按 part 顺序把 assistant 消息转为输入条目，相邻文本合并为一条 assistant 消息
 */
function appendAssistantItems(parts: readonly ContentPart[], items: JsonRecord[]): void {
	const pendingTexts: string[] = [];

	for (const part of parts) {
		if (part.type === "text") {
			pendingTexts.push(part.text);
			continue;
		}

		if (part.type !== "tool_call" && part.type !== "reasoning") {
			continue;
		}

		appendAssistantText(pendingTexts, items);

		if (part.type === "tool_call") {
			items.push({
				type: "function_call",
				call_id: part.id,
				name: part.name,
				arguments: part.arguments,
			});
			continue;
		}

		const reasoningItem = buildReasoningInputItem(part);

		if (reasoningItem !== null) {
			items.push(reasoningItem);
		}
	}

	appendAssistantText(pendingTexts, items);
}

function appendAssistantText(pendingTexts: string[], items: JsonRecord[]): void {
	if (pendingTexts.length === 0) {
		return;
	}

	items.push({
		role: "assistant",
		content: pendingTexts.join(""),
	});
	pendingTexts.length = 0;
}

/**
 * 把 reasoning part 转为 reasoning 输入条目，缺少条目 id 时无法回传，返回 null
 */
function buildReasoningInputItem(part: ReasoningPart): JsonRecord | null {
	if (part.id === null || part.id === undefined || part.id === "") {
		return null;
	}

	const summary: JsonRecord[] = [];

	if (part.text !== null && part.text !== undefined) {
		summary.push({
			type: "summary_text",
			text: part.text,
		});
	}

	const item: JsonRecord = {
		type: "reasoning",
		id: part.id,
		summary,
	};

	if (part.signature !== null && part.signature !== undefined) {
		item.encrypted_content = part.signature;
	}

	return item;
}

export function buildImageUrl(url: string | undefined, base64: string | undefined, mimeType: string | undefined): string {
	if (url) {
		return url;
	}

	return `data:${mimeType ?? ""};base64,${base64 ?? ""}`;
}

export function convertResponsesUsage(rawUsage: unknown): Usage {
	const inputDetails = readRecord(rawUsage, "input_tokens_details");
	const outputDetails = readRecord(rawUsage, "output_tokens_details");

	return {
		inputTokens: readNumber(rawUsage, "input_tokens"),
		outputTokens: readNumber(rawUsage, "output_tokens"),
		cachedInputTokens: readNumber(inputDetails, "cached_tokens"),
		reasoningTokens: readNumber(outputDetails, "reasoning_tokens"),
		totalTokens: readNumber(rawUsage, "total_tokens"),
	};
}

/**
 * 把 Responses API 的 Response 对象转换为 ModelResponse
 */
export function convertResponsesResponse(response: unknown, context: ResponseConversionContext): ModelResponse {
	const contentParts: ResponseContentPart[] = [];
	let hasToolCall = false;

	for (const outputItem of readArray(response, "output")) {
		const itemType = readString(outputItem, "type");

		if (itemType === "message") {
			for (const content of readArray(outputItem, "content")) {
				if (readString(content, "type") === "output_text") {
					contentParts.push({
						type: "text",
						text: readString(content, "text") ?? "",
					});
				}
			}

			continue;
		}

		if (itemType === "reasoning") {
			contentParts.push(convertReasoningItem(outputItem));
			continue;
		}

		if (itemType === "function_call") {
			hasToolCall = true;
			contentParts.push({
				type: "tool_call",
				id: (readString(outputItem, "status") ?? "completed") === "completed" ? readString(outputItem, "call_id") ?? "" : "",
				name: readString(outputItem, "name") ?? "",
				arguments: readString(outputItem, "arguments") ?? "",
			});
		}
	}

	const status = readString(response, "status");
	const incompleteReason = readString(readRecord(response, "incomplete_details"), "reason");
	let vendorFinishReason = status;
	let finishReason: FinishReason = "other";

	if (hasToolCall && status === "completed" && !incompleteReason && !(isRecord(response) && response.error)) {
		finishReason = "tool_calls";
	} else if (status === "completed") {
		finishReason = "stop";
	} else if (status === "incomplete") {
		vendorFinishReason = incompleteReason;
		finishReason = convertIncompleteReason(incompleteReason);
	}

	let rawResponse: JsonRecord | null = null;

	if (context.includeRawResponse) {
		rawResponse = toPlainRecord(response);
	}

	return buildModelResponse({
		provider: context.provider,
		model: readString(response, "model"),
		id: readString(response, "id"),
		contentParts,
		finishReason,
		vendorFinishReason,
		effectiveTier: readString(response, "service_tier"),
		usage: convertResponsesUsage(readRecord(response, "usage")),
		traceId: context.traceId,
		requestId: context.requestId,
		rawResponse,
	});
}

/**
 * 把 reasoning 输出条目转为 reasoning part，多段 summary 以空行连接
 */
function convertReasoningItem(outputItem: unknown): ReasoningPart {
	const summaryTexts: string[] = [];

	for (const summary of readArray(outputItem, "summary")) {
		if (readString(summary, "type") === "summary_text") {
			summaryTexts.push(readString(summary, "text") ?? "");
		}
	}

	return {
		type: "reasoning",
		id: readString(outputItem, "id"),
		text: summaryTexts.length > 0 ? summaryTexts.join("\n\n") : null,
		signature: readString(outputItem, "encrypted_content"),
		redacted: false,
	};
}

function convertIncompleteReason(reason: string | null): FinishReason {
	if (reason === "max_output_tokens") {
		return "length";
	}

	if (reason === "content_filter") {
		return "content_filter";
	}

	return "other";
}

/**
 * 把 Responses API 流式事件转换为 ModelEvent，response.completed 中的完整响应作为 completed.response
 */
export async function* convertResponsesStream(
	events: AsyncIterable<unknown>,
	sequencer: ModelEventSequencer,
	context: ResponseConversionContext,
): AsyncGenerator<ModelEvent> {
	const toolIndexes: Map<string, number> = new Map();
	const pending = new Map<string, { callId: string | null; name: string | null; delta: string }>();
	const snapshots = new Map<string, string>();
	const closed = new Map<string, JsonRecord>();
	const positions = new Map<string, number>();
	const invalid = createError("PROVIDER_ERROR", "工具参数增量与终态不一致", context);
	const startedSummaries: Set<string> = new Set();

	let terminal: ModelResponse | undefined;
	for await (const event of events) {
		if (terminal) {
			invalid.info.message = "终态之后仍有响应事件";
			throw invalid;
		}

		const eventType = readString(event, "type");

		if (eventType?.startsWith("response.output_item.") || eventType?.startsWith("response.function_call_arguments.")) {
			const item = readRecord(event, "item");
			const identity = readString(item, "id") ?? readString(event, "item_id");
			const position = readNumber(event, "output_index");
			if (identity && position != null && (!item.type || item.type === "function_call")) {
				const matches = (positions.get(identity) ?? position) === position;
				positions.set(identity, matches ? position : -1);
			}
		}

		if (eventType === "response.created") {
			const response = readRecord(event, "response");
			yield sequencer.started(readString(response, "model"), readString(response, "id"));
			continue;
		}

		if (!sequencer.hasStarted) {
			yield sequencer.started(null, null);
		}

		if (eventType === "response.output_text.delta") {
			const delta = readString(event, "delta") ?? "";

			if (delta !== "") {
				yield sequencer.textDelta(delta);
			}

			continue;
		}

		if (eventType === "response.reasoning_summary_text.delta") {
			let delta = readString(event, "delta") ?? "";

			if (delta === "") {
				continue;
			}

			const summaryIndex = readNumber(event, "summary_index") ?? 0;
			const summaryKey = `${readString(event, "item_id") ?? ""}:${summaryIndex}`;

			// 第二段起的 summary 在首个增量前补空行，与 completed 中按空行连接的文本一致
			if (!startedSummaries.has(summaryKey)) {
				startedSummaries.add(summaryKey);

				if (summaryIndex > 0) {
					delta = `\n\n${delta}`;
				}
			}

			yield sequencer.reasoningDelta(delta);
			continue;
		}

		if (eventType === "response.output_item.added") {
			const item = readRecord(event, "item");

			if (readString(item, "type") !== "function_call") {
				continue;
			}

			const toolIndex = toolIndexes.size;
			const identity = readString(item, "id");
			if (!identity || pending.has(identity) || pending.size >= 1024) {
				throw invalid;
			}

			toolIndexes.set(identity, toolIndex);
			pending.set(identity, {
				callId: readString(item, "call_id"),
				name: readString(item, "name"),
				delta: readString(item, "arguments") ?? "",
			});
			yield sequencer.toolCallDelta(toolIndex, readString(item, "call_id"), readString(item, "name"), readString(item, "arguments") ?? "");
			continue;
		}

		if (eventType === "response.function_call_arguments.delta") {
			const delta = readString(event, "delta") ?? "";
			const identity = readString(event, "item_id") ?? "";
			const toolIndex = toolIndexes.get(identity);
			const call = pending.get(identity);
			if (!call || snapshots.has(identity) || closed.has(identity) || call.delta.length + delta.length > 1048576) {
				throw invalid;
			}

			call.delta += delta;

			if (delta !== "" && toolIndex !== undefined) {
				yield sequencer.toolCallDelta(toolIndex, null, null, delta);
			}

			continue;
		}

		if (eventType === "response.function_call_arguments.done" || eventType === "response.output_item.done") {
			const item = readRecord(event, "item");
			if (eventType === "response.output_item.done" && item.type !== "function_call") {
				continue;
			}

			const identity = readString(item, "id") ?? readString(event, "item_id");
			const snapshot = readString(item, "arguments") ?? readString(event, "arguments");
			if (!identity || !snapshot || snapshot.length > 1048576) {
				throw invalid;
			}

			if (eventType === "response.output_item.done") {
				if (closed.has(identity) || closed.size >= 1024) {
					throw invalid;
				}

				closed.set(identity, item);
			} else {
				if (snapshots.has(identity) || snapshots.size >= 1024) {
					throw invalid;
				}

				snapshots.set(identity, snapshot);
			}
		}

		if (eventType === "response.completed" || eventType === "response.incomplete") {
			const rawResponse = readRecord(event, "response");
			const execution = invalid.info.execution;
			if (execution) {
				execution.dispatch = "sent";
				execution.vendorFinishReason = readString(rawResponse, "status");
				recordTier(execution, rawResponse.service_tier);
				if (isRecord(rawResponse.usage)) {
					execution.usage = convertResponsesUsage(rawResponse.usage);
				}
			}

			if (eventType !== "response." + rawResponse.status) {
				throw invalid;
			}

			if (eventType === "response.completed" && (pending.size || snapshots.size || closed.size)) {
				const seen = new Set<string>();
				for (const [position, row] of readArray(rawResponse, "output").entries()) {
					if (!isRecord(row) || row.type !== "function_call") {
						continue;
					}

					const identity = readString(row, "id") ?? "";
					const done = closed.get(identity);
					if (seen.has(identity) || (positions.get(identity) ?? position) !== position
						|| (done && (done.call_id !== row.call_id || done.name !== row.name || (done.status != null && done.status !== "completed")))) {
						throw invalid;
					}

					seen.add(identity);
					closed.delete(identity);
					const call = pending.get(identity);
					if ((call?.callId && call.callId !== row.call_id) || (call?.name && call.name !== row.name)) {
						throw invalid;
					}

					try {
						const actual = parseArgumentObject(readString(row, "arguments") ?? "");
						for (const sample of [call?.delta, snapshots.get(identity), readString(done, "arguments")]) {
							if (sample && !isDeepStrictEqual(parseArgumentObject(sample), actual)) {
								throw invalid;
							}
						}
					} catch {
						throw invalid;
					}

					pending.delete(identity);
					snapshots.delete(identity);
				}

				if (pending.size || snapshots.size || closed.size) {
					throw invalid;
				}
			}

			const response = convertResponsesResponse(rawResponse, context);

			if (isRecord(rawResponse.usage)) {
				yield sequencer.usage(response.usage);
			}

			terminal = response;
			continue;
		}

		if (eventType === "response.failed" || eventType === "error") {
			const failure = buildStreamFailure(event, context.provider, context.requestId);
			const response = readRecord(event, "response");
			if (failure.info.execution) {
				failure.info.execution.dispatch = "sent";
				failure.info.execution.failureConfirmed = true;
				failure.info.execution.vendorFinishReason = readString(response, "status");
				if (response.usage) {
					failure.info.execution.usage = convertResponsesUsage(response.usage);
				}
			}

			throw failure;
		}
	}

	if (terminal) {
		yield sequencer.completed(terminal);
	}
}

function buildStreamFailure(event: unknown, provider: string, requestId: string | null): ReturnType<typeof createError> {
	const response = readRecord(event, "response");
	const failure = response.error ?? (isRecord(event) ? event.error ?? event : event);
	const code = readString(failure, "code") ?? readString(failure, "type");
	const message = readString(failure, "message") ?? "OpenAI 流式响应失败";

	return createError(isQuotaError(200, failure) ? "QUOTA_EXCEEDED" : "PROVIDER_ERROR", message, {
		provider,
		requestId,
		vendorCode: code,
	});
}
