/**
 * 在统一契约与 Anthropic Messages API 的请求、响应、流式事件之间转换
 * 创建日期：2026-11-16
 * 修改日期：2026-12-31
 */

import { createError } from "../../core/errors.js";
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
	isCacheControlSet,
	parseToolArguments,
	resolveFileSource,
	sumNullableCounts,
} from "../../core/model-support.js";

import type { CacheControlEphemeral, DocumentBlockParam, TextBlockParam } from "@anthropic-ai/sdk/resources/messages/messages";
import type { JsonRecord } from "../../core/json.js";
import type { ModelEventSequencer } from "../../core/model-support.js";
import type {
	CacheControl,
	ContentPart,
	FilePart,
	FinishReason,
	Message,
	ModelEvent,
	ModelRequest,
	ModelResponse,
	ReasoningPart,
	ResponseContentPart,
	Usage,
} from "../../core/types.js";

export interface AnthropicConversionContext {
	provider: string;
	traceId: string;
	requestId: string | null;
	includeRawResponse: boolean;
}

interface StreamBlock {
	closed?: boolean;
	input?: JsonRecord;
	part: ResponseContentPart;
	toolIndex: number | null;
}

// 这些字段由本库映射，providerOptions 不能重复指定；output_config 按子键合并，见 mergeOutputConfig
export const ANTHROPIC_MAPPED_KEYS: ReadonlySet<string> = new Set([
	"model",

	"messages",

	"system",

	"max_tokens",

	"tools",

	"tool_choice",

	"stream",
]);

// 请求设置了 reasoning 时 thinking 也是已映射字段
export const ANTHROPIC_REASONING_MAPPED_KEYS: ReadonlySet<string> = new Set([
	...ANTHROPIC_MAPPED_KEYS,

	"thinking",
]);

/**
 * 组装 messages.create 的请求体，system 消息映射为顶层 system，tool 消息映射为 user 角色的 tool_result
 */
export function buildAnthropicBody(request: ModelRequest, model: string, maxTokens: number, extraBody: JsonRecord): JsonRecord {
	const body: JsonRecord = {
		...extraBody,
		model,
		max_tokens: maxTokens,
		messages: buildAnthropicMessages(request.messages, request.provider),
	};
	const system = buildAnthropicSystem(request.messages, request.provider);

	if (system !== null) {
		body.system = system;
	}

	if (request.tools && request.tools.length > 0) {
		const tools: JsonRecord[] = [];

		for (const tool of request.tools) {
			const toolBlock: JsonRecord = {
				name: tool.name,
				description: tool.description ?? undefined,
				input_schema: tool.parameters,
			};

			if (tool.cacheControl !== undefined && tool.cacheControl !== null) {
				toolBlock.cache_control = buildCacheControl(tool.cacheControl);
			}

			tools.push(toolBlock);
		}

		body.tools = tools;
	}

	if (request.toolChoice) {
		body.tool_choice = buildAnthropicToolChoice(request.toolChoice);
	}

	const outputConfig: JsonRecord = {};

	if (request.responseFormat && request.responseFormat.type === "json_schema") {
		outputConfig.format = {
			type: "json_schema",
			schema: request.responseFormat.schema,
		};
	}

	if (hasReasoningSettings(request.reasoning)) {
		applyAnthropicReasoning(request.reasoning, body, outputConfig, request.provider);
	}

	mergeOutputConfig(body, outputConfig, request.provider);

	return body;
}

/**
 * 映射 reasoning 参数：effort 写入 output_config.effort，none 与 budgetTokens 写入 thinking
 */
function applyAnthropicReasoning(reasoning: NonNullable<ModelRequest["reasoning"]>, body: JsonRecord, outputConfig: JsonRecord, provider: string): void {
	let thinking: JsonRecord | null = null;

	if (reasoning.effort === "minimal") {
		throw createError("SDK_UNSUPPORTED_FEATURE", "Anthropic 不支持 reasoning.effort=minimal", {
			provider,
		});
	}

	if (reasoning.effort === "none") {
		thinking = {
			type: "disabled",
		};
	} else if (reasoning.effort !== undefined && reasoning.effort !== null) {
		outputConfig.effort = reasoning.effort;
	}

	if (reasoning.budgetTokens !== undefined && reasoning.budgetTokens !== null) {
		thinking = {
			type: "enabled",
			budget_tokens: reasoning.budgetTokens,
		};
	}

	// 没有 thinking 对象时要求返回思考摘要需要开启 adaptive thinking
	if (reasoning.includeContent === true && thinking === null) {
		thinking = {
			type: "adaptive",
		};
	}

	if (reasoning.includeContent === true && thinking !== null) {
		thinking.display = "summarized";
	}

	if (thinking !== null) {
		body.thinking = thinking;
	}
}

/**
 * 按子键合并 output_config：本库写入的子键与 providerOptions 重名时报 CONFIG_INVALID，其余子键原样保留
 */
function mergeOutputConfig(body: JsonRecord, outputConfig: JsonRecord, provider: string): void {
	const mappedSubKeys = Object.keys(outputConfig);

	if (mappedSubKeys.length === 0) {
		return;
	}

	const passthrough = body.output_config;

	if (passthrough === undefined || passthrough === null) {
		body.output_config = outputConfig;
		return;
	}

	if (!isRecord(passthrough)) {
		throw createError("CONFIG_INVALID", "providerOptions 的 output_config 必须是对象", {
			provider,
		});
	}

	for (const subKey of mappedSubKeys) {
		if (subKey in passthrough) {
			throw createError("CONFIG_INVALID", `providerOptions 的键 output_config.${subKey} 与已映射字段重名`, {
				provider,
			});
		}
	}

	body.output_config = {
		...passthrough,
		...outputConfig,
	};
}

/**
 * 组装顶层 system：每个非空 system text 片段按顺序转为一个 text 块，没有非空 text 片段时返回 null
 */
function buildAnthropicSystem(messages: readonly Message[], provider: string): TextBlockParam[] | null {
	const systemBlocks: TextBlockParam[] = [];

	for (const message of messages) {
		if (message.role !== "system") {
			continue;
		}

		for (const part of message.content) {
			// Anthropic 的 system 只接受 text 块，非 text 片段上的断点无法发送
			if (part.type !== "text" && isCacheControlSet(part)) {
				throw createError("SDK_UNSUPPORTED_FEATURE", `Anthropic 的 system 消息不支持在 ${part.type} 片段上设置 cacheControl`, {
					provider,
				});
			}

			if (part.type !== "text" || part.text === "") {
				continue;
			}

			const textBlock: TextBlockParam = {
				type: "text",
				text: part.text,
			};

			if (isCacheControlSet(part)) {
				textBlock.cache_control = buildCacheControl(part.cacheControl);
			}

			systemBlocks.push(textBlock);
		}
	}

	if (systemBlocks.length === 0) {
		return null;
	}

	return systemBlocks;
}

/**
 * 把 cacheControl 转为 cache_control，ttl 缺省时不发送
 */
function buildCacheControl(cacheControl: CacheControl): CacheControlEphemeral {
	const ephemeral: CacheControlEphemeral = {
		type: "ephemeral",
	};

	if (cacheControl.ttl !== undefined && cacheControl.ttl !== null) {
		ephemeral.ttl = cacheControl.ttl;
	}

	return ephemeral;
}

/**
 * 在 text、image、document、tool_use、tool_result 块上加 cache_control，片段未设置断点时保持原样
 */
function applyCacheControl(block: JsonRecord, part: ContentPart): JsonRecord {
	if (isCacheControlSet(part)) {
		block.cache_control = buildCacheControl(part.cacheControl);
	}

	return block;
}

function buildAnthropicToolChoice(toolChoice: NonNullable<ModelRequest["toolChoice"]>): JsonRecord {
	if (toolChoice.type === "tool") {
		return {
			type: "tool",
			name: toolChoice.name,
		};
	}

	if (toolChoice.type === "required") {
		return {
			type: "any",
		};
	}

	return {
		type: toolChoice.type,
	};
}

function buildAnthropicMessages(messages: readonly Message[], provider: string): JsonRecord[] {
	const anthropicMessages: JsonRecord[] = [];

	for (const message of messages) {
		if (message.role === "system") {
			continue;
		}

		const role = message.role === "assistant" ? "assistant" : "user";
		anthropicMessages.push({
			role,
			content: buildAnthropicContent(message.content, provider),
		});
	}

	return anthropicMessages;
}

function buildAnthropicContent(parts: readonly ContentPart[], provider: string): JsonRecord[] {
	const blocks: JsonRecord[] = [];

	for (const part of parts) {
		if (part.type === "text") {
			blocks.push(applyCacheControl({
				type: "text",
				text: part.text,
			}, part));
			continue;
		}

		if (part.type === "image") {
			blocks.push(applyCacheControl({
				type: "image",
				source: buildImageSource(part.url, part.base64, part.mimeType),
			}, part));
			continue;
		}

		if (part.type === "file") {
			blocks.push(applyCacheControl({
				...buildDocumentBlock(part, provider),
			}, part));
			continue;
		}

		if (part.type === "tool_call") {
			blocks.push(applyCacheControl({
				type: "tool_use",
				id: part.id,
				name: part.name,
				input: parseToolArguments(part.arguments, provider),
			}, part));
			continue;
		}

		if (part.type === "reasoning") {
			const thinkingBlock = buildThinkingBlock(part);

			if (thinkingBlock !== null) {
				blocks.push(thinkingBlock);
			}

			continue;
		}

		blocks.push(applyCacheControl({
			type: "tool_result",
			tool_use_id: part.toolCallId,
			content: part.content,
			is_error: part.isError === true,
		}, part));
	}

	return blocks;
}

/**
 * 把 file 片段转为 document 块，text/plain 只能经 fileId 使用，filename 不发送
 */
function buildDocumentBlock(part: FilePart, provider: string): DocumentBlockParam {
	const source = resolveFileSource(part);
	const isPdf = part.mimeType === "application/pdf";
	const isFileIdText = source.kind === "fileId" && part.mimeType === "text/plain";

	if (!isPdf && !isFileIdText) {
		throw createError("SDK_UNSUPPORTED_FEATURE", `Anthropic 的 file 片段不支持 ${part.mimeType} 的 ${source.kind} 来源`, {
			provider,
		});
	}

	if (source.kind === "url") {
		return {
			type: "document",
			source: {
				type: "url",
				url: source.value,
			},
		};
	}

	if (source.kind === "fileId") {
		return {
			type: "document",
			source: {
				type: "file",
				file_id: source.value,
			},
		};
	}

	return {
		type: "document",
		source: {
			type: "base64",
			media_type: "application/pdf",
			data: source.value,
		},
	};
}

/**
 * 把 reasoning part 还原为 thinking 或 redacted_thinking 块，没有签名时无法回传，返回 null
 */
function buildThinkingBlock(part: ReasoningPart): JsonRecord | null {
	if (part.signature === null || part.signature === undefined || part.signature === "") {
		return null;
	}

	if (part.redacted === true) {
		return {
			type: "redacted_thinking",
			data: part.signature,
		};
	}

	return {
		type: "thinking",
		thinking: part.text ?? "",
		signature: part.signature,
	};
}

function buildImageSource(url: string | undefined, base64: string | undefined, mimeType: string | undefined): JsonRecord {
	if (url) {
		return {
			type: "url",
			url,
		};
	}

	return {
		type: "base64",
		media_type: mimeType,
		data: base64,
	};
}

export function convertAnthropicFinishReason(stopReason: string | null): FinishReason {
	if (stopReason === "end_turn" || stopReason === "stop_sequence") {
		return "stop";
	}

	if (stopReason === "max_tokens") {
		return "length";
	}

	if (stopReason === "tool_use") {
		return "tool_calls";
	}

	if (stopReason === "refusal") {
		return "content_filter";
	}

	return "other";
}

/**
 * inputTokens 统一为含缓存的总输入量：input + cache_creation + cache_read
 * reasoningTokens 取 output_tokens_details.thinking_tokens，缺失时为 null
 */
export function convertAnthropicUsage(rawUsage: unknown): Usage {
	const inputTokens = readNumber(rawUsage, "input_tokens");
	const outputTokens = readNumber(rawUsage, "output_tokens");
	let totalInput: number | null = null;

	if (inputTokens !== null) {
		totalInput = inputTokens + (readNumber(rawUsage, "cache_creation_input_tokens") ?? 0) + (readNumber(rawUsage, "cache_read_input_tokens") ?? 0);
	}

	const result: Usage = {
		inputTokens: totalInput,
		outputTokens,
		cachedInputTokens: readNumber(rawUsage, "cache_read_input_tokens"),
		reasoningTokens: readNumber(readRecord(rawUsage, "output_tokens_details"), "thinking_tokens"),
		totalTokens: sumNullableCounts(totalInput, outputTokens),
	};
	Object.defineProperty(result, "cacheWriteTokens", {
		value: readNumber(rawUsage, "cache_creation_input_tokens"),
		enumerable: false,
	});
	return result;
}

/**
 * 把 Message 对象转换为 ModelResponse，tool_use 的 input 序列化为紧凑 JSON 字符串
 */
export function convertAnthropicMessage(message: unknown, context: AnthropicConversionContext): ModelResponse {
	const contentParts: ResponseContentPart[] = [];

	for (const block of readArray(message, "content")) {
		const blockType = readString(block, "type");

		if (blockType === "text") {
			contentParts.push({
				type: "text",
				text: readString(block, "text") ?? "",
			});
			continue;
		}

		if (blockType === "tool_use") {
			contentParts.push({
				type: "tool_call",
				id: readString(block, "id") ?? "",
				name: readString(block, "name") ?? "",
				arguments: isRecord(block) && isRecord(block.input) ? compactJson(block.input) : "",
			});
			continue;
		}

		if (blockType === "thinking") {
			contentParts.push(buildThinkingPart(readString(block, "thinking"), readString(block, "signature")));
			continue;
		}

		if (blockType === "redacted_thinking") {
			contentParts.push(buildRedactedThinkingPart(block));
		}
	}

	const stopReason = readString(message, "stop_reason");
	let rawResponse: JsonRecord | null = null;

	if (context.includeRawResponse) {
		rawResponse = toPlainRecord(message);
	}

	return buildModelResponse({
		provider: context.provider,
		model: readString(message, "model"),
		id: readString(message, "id"),
		contentParts,
		finishReason: convertAnthropicFinishReason(stopReason),
		effectiveTier: readString(readRecord(message, "usage"), "speed"),
		vendorFinishReason: stopReason,
		usage: convertAnthropicUsage(readRecord(message, "usage")),
		traceId: context.traceId,
		requestId: context.requestId,
		rawResponse,
	});
}

/**
 * 组装 thinking 块对应的 reasoning part，空字符串（display 为 omitted 或缺少签名）统一为 null
 */
function buildThinkingPart(thinking: string | null, signature: string | null): ReasoningPart {
	return {
		type: "reasoning",
		id: null,
		text: thinking === "" ? null : thinking,
		signature: signature === "" ? null : signature,
		redacted: false,
	};
}

function buildRedactedThinkingPart(block: unknown): ReasoningPart {
	return {
		type: "reasoning",
		id: null,
		text: null,
		signature: readString(block, "data"),
		redacted: true,
	};
}

/**
 * 把 RawMessageStreamEvent 流转换为 ModelEvent，message_delta 的非空 usage 覆盖 message_start 的值
 */
export async function* convertAnthropicStream(
	events: AsyncIterable<unknown>,
	sequencer: ModelEventSequencer,
	context: AnthropicConversionContext,
): AsyncGenerator<ModelEvent> {
	let message: JsonRecord = {};
	const rawUsage: JsonRecord = {};
	const blocks: Map<number, StreamBlock> = new Map();
	const invalid = createError("PROVIDER_ERROR", "工具调用内容块不完整", context);
	let toolCount = 0;
	let stopReason: string | null = null;

	let terminal: ModelResponse | undefined;
	for await (const event of events) {
		if (terminal) {
			throw createError("PROVIDER_ERROR", "终态之后仍有响应事件", context);
		}

		const eventType = readString(event, "type");

		if (stopReason && (eventType === "message_start" || eventType?.startsWith("content_block_"))) {
			throw invalid;
		}

		if (eventType === "message_start") {
			message = readRecord(event, "message");
			copyUsage(readRecord(message, "usage"), rawUsage);
			sequencer.execution.usage = convertAnthropicUsage(rawUsage);
			yield sequencer.started(readString(message, "model"), readString(message, "id"));
			continue;
		}

		if (eventType === "content_block_start") {
			const block = readRecord(event, "content_block");
			const blockIndex = readNumber(event, "index") ?? blocks.size;
			const blockType = readString(block, "type");
			if (blocks.has(blockIndex)) {
				throw invalid;
			}

			if (blockType === "text") {
				const text = readString(block, "text") ?? "";
				blocks.set(blockIndex, {
					part: {
						type: "text",
						text,
					},
					toolIndex: null,
				});

				if (text !== "") {
					yield sequencer.textDelta(text);
				}
			} else if (blockType === "tool_use") {
				if (!isRecord(block.input) || toolCount >= 1024) {
					throw invalid;
				}

				const toolIndex = toolCount;
				toolCount += 1;
				const callId = readString(block, "id") ?? "";
				const name = readString(block, "name") ?? "";
				blocks.set(blockIndex, {
					part: {
						type: "tool_call",
						id: callId,
						name,
						arguments: "",
					},
					input: block.input,
					toolIndex,
				});
				yield sequencer.toolCallDelta(toolIndex, callId, name, "");
			} else if (blockType === "thinking") {
				const thinking = readString(block, "thinking") ?? "";
				blocks.set(blockIndex, {
					part: {
						type: "reasoning",
						id: null,
						text: thinking,
						signature: readString(block, "signature") ?? "",
						redacted: false,
					},
					toolIndex: null,
				});

				if (thinking !== "") {
					yield sequencer.reasoningDelta(thinking);
				}
			} else if (blockType === "redacted_thinking") {
				blocks.set(blockIndex, {
					part: buildRedactedThinkingPart(block),
					toolIndex: null,
				});
			}

			continue;
		}

		if (eventType === "content_block_delta") {
			const deltaIndex = readNumber(event, "index");
			const stored = deltaIndex === null ? undefined : blocks.get(deltaIndex);
			const delta = readRecord(event, "delta");
			const deltaType = readString(delta, "type");

			if (stored && stored.part.type === "text" && deltaType === "text_delta") {
				const text = readString(delta, "text") ?? "";
				stored.part.text += text;

				if (text !== "") {
					yield sequencer.textDelta(text);
				}
			} else if (stored && stored.part.type === "tool_call" && deltaType === "input_json_delta") {
				const partialJson = readString(delta, "partial_json") ?? "";
				if (stored.closed || Object.keys(stored.input ?? {}).length || stored.part.arguments.length + partialJson.length > 1048576) {
					throw invalid;
				}

				stored.part.arguments += partialJson;

				if (partialJson !== "" && stored.toolIndex !== null) {
					yield sequencer.toolCallDelta(stored.toolIndex, null, null, partialJson);
				}
			} else if (stored && stored.part.type === "reasoning" && deltaType === "thinking_delta") {
				const thinking = readString(delta, "thinking") ?? "";
				stored.part.text = (stored.part.text ?? "") + thinking;

				if (thinking !== "") {
					yield sequencer.reasoningDelta(thinking);
				}
			} else if (stored && stored.part.type === "reasoning" && deltaType === "signature_delta") {
				stored.part.signature = (stored.part.signature ?? "") + (readString(delta, "signature") ?? "");
			}

			continue;
		}

		if (eventType === "content_block_stop") {
			const stored = blocks.get(readNumber(event, "index") ?? -1);
			if (stored?.part.type === "tool_call") {
				if (stored.closed) {
					throw invalid;
				}

				stored.closed = true;
			}
		}

		if (eventType === "message_delta") {
			const reason = readString(readRecord(event, "delta"), "stop_reason");
			if (reason && stopReason) {
				throw invalid;
			}

			stopReason = reason || stopReason;
			copyUsage(readRecord(event, "usage"), rawUsage);
			sequencer.execution.usage = convertAnthropicUsage(rawUsage);
			continue;
		}

		if (eventType === "message_stop") {
			const contentParts: ResponseContentPart[] = [];
			const sortedIndexes = [
				...blocks.keys(),
			].sort((left, right) => left - right);

			for (const blockIndex of sortedIndexes) {
				const stored = blocks.get(blockIndex);

				if (!stored) {
					continue;
				}

				if (stored.part.type === "tool_call" && stopReason === "tool_use" && !stored.closed) {
					throw invalid;
				}

				if (stored.part.type === "tool_call" && stored.part.arguments === "") {
					stored.part.arguments = compactJson(stored.input ?? {});
				}

				if (stored.part.type === "reasoning" && !stored.part.redacted) {
					contentParts.push(buildThinkingPart(stored.part.text, stored.part.signature));
					continue;
				}

				contentParts.push(stored.part);
			}

			const usage = convertAnthropicUsage(rawUsage);

			if (Object.keys(rawUsage).length > 0) {
				yield sequencer.usage(usage);
			}

			terminal = buildModelResponse({
				provider: context.provider,
				model: readString(message, "model"),
				id: readString(message, "id"),
				contentParts,
				finishReason: convertAnthropicFinishReason(stopReason),
				effectiveTier: readString(rawUsage, "speed"),
				vendorFinishReason: stopReason,
				usage,
				traceId: context.traceId,
				requestId: context.requestId,
			});
		}
	}

	if (terminal) {
		yield sequencer.completed(terminal);
	}
}

function copyUsage(source: JsonRecord, target: JsonRecord): void {
	for (const [key, value] of Object.entries(source)) {
		if (value !== null && value !== undefined) {
			target[key] = value;
		}
	}
}
