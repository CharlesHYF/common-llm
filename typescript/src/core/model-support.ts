/**
 * 提供各模型 Provider 共用的请求校验、响应组装与流式事件编排
 * 创建日期：2026-11-16
 * 修改日期：2026-12-31
 */

import { resolveTier } from "./catalog.js";
import { bindResponse } from "./continuation.js";
import { createError, isCommonLlmError, recordExecution, recordTier } from "./errors.js";
import { redactText } from "./redaction.js";

import type { CommonLlmLogger } from "../observability/logger.js";
import type { CommonLlmError, ErrorInfo, ExecutionInfo } from "./errors.js";
import type {
	CacheControl,
	ContentPart,
	FilePart,
	FinishReason,
	Message,
	ModelCompletedEvent,
	ModelErrorEvent,
	ModelEvent,
	ModelRequest,
	ModelReasoningDeltaEvent,
	ModelResponse,
	ModelStartedEvent,
	ModelTextDeltaEvent,
	ModelToolCallDeltaEvent,
	ModelUsageEvent,
	ProviderFeature,
	Reasoning,
	ResponseContentPart,
	ToolCall,
	Usage,
} from "./types.js";

export interface ModelResponseFields {
	effectiveTier?: string | null;
	provider: string;
	model: string | null;
	id: string | null;
	contentParts: ResponseContentPart[];
	finishReason: FinishReason;
	vendorFinishReason: string | null;
	usage: Usage;
	traceId: string;
	requestId: string | null;
	rawResponse?: Record<string, unknown> | null;
}

export interface ModelStreamRun {
	request?: ModelRequest;
	client?: object;
	protocol?: string;
	provider: string;
	traceId: string;
	model: string | null;
	signal?: AbortSignal | undefined;
	logger: CommonLlmLogger;
	convertError: (error: unknown, isCallerAborted: boolean) => CommonLlmError;
	produce: (sequencer: ModelEventSequencer, signal: AbortSignal) => AsyncIterable<ModelEvent>;
}

export interface FileSource {
	kind: "base64" | "url" | "fileId";
	value: string;
}

const MESSAGE_ROLES: ReadonlySet<string> = new Set([
	"system",

	"user",

	"assistant",

	"tool",
]);

const CACHE_CONTROL_TTLS: ReadonlySet<string> = new Set([
	"5m",

	"1h",
]);

const REASONING_EFFORTS: ReadonlySet<string> = new Set([
	"none",

	"minimal",

	"low",

	"medium",

	"high",

	"xhigh",

	"max",

	"ultra",

	"persistent",
]);

/**
 * 按契约逐条校验 ModelRequest，不合法时抛出 CONFIG_INVALID
 */
export function validateModelRequest(request: ModelRequest, provider: string, protocol = ""): void {
	if (!Array.isArray(request.messages) || request.messages.length === 0) {
		throw createError("CONFIG_INVALID", "ModelRequest.messages 至少需要 1 条消息", {
			provider,
		});
	}

	const invalid = createError("CONFIG_INVALID", "工具调用与结果不匹配", { provider });
	const capabilities = request.modelInfo?.capabilities;
	if (request.tools?.length && capabilities?.tools === false) {
		throw createError("SDK_UNSUPPORTED_FEATURE", "所选模型不支持工具调用", {
			provider,
		});
	}

	const pending = new Set<string>();
	for (const message of request.messages) {
		validateMessage(message, provider);
		if (pending.size && message.role !== "tool") {
			throw invalid;
		}

		for (const part of message.content) {
			if (part.type === "image" && capabilities?.vision === false) {
				throw createError("SDK_UNSUPPORTED_FEATURE", "所选模型不支持图片输入", {
					provider,
				});
			}

			if (part.type === "file" && capabilities?.file_input === false) {
				throw createError("SDK_UNSUPPORTED_FEATURE", "所选模型不支持文件输入", {
					provider,
				});
			}

			if (part.type === "tool_result") {
				if (message.role !== "tool" || !pending.delete(part.toolCallId)) {
					throw invalid;
				}

				continue;
			}

			if (part.type !== "tool_call") {
				continue;
			}

			// 未收到结果的工具调用标识重复时无法关联结果
			if (typeof part.id !== "string" || isBlankToolField(part.id) || typeof part.name !== "string" || isBlankToolField(part.name) || pending.has(part.id)) {
				throw createError("CONFIG_INVALID", "工具调用标识或名称为空，或标识重复", {
					provider,
				});
			}

			if (message.role !== "assistant") {
				throw invalid;
			}

			parseToolArguments(part.arguments, provider);
			pending.add(part.id);
		}
	}

	if (pending.size) {
		throw invalid;
	}

	if (request.tools) {
		for (const tool of request.tools) {
			if (!tool.name || typeof tool.parameters !== "object" || tool.parameters === null) {
				throw createError("CONFIG_INVALID", "ToolDefinition 需要 name 与 parameters", {
					provider,
				});
			}

			validateCacheControl(tool.cacheControl, provider);
		}
	}

	if (request.toolChoice && request.toolChoice.type === "tool" && !request.toolChoice.name) {
		throw createError("CONFIG_INVALID", "toolChoice.type=tool 时需要 name", {
			provider,
		});
	}

	if (request.responseFormat && request.responseFormat.type === "json_schema" && !request.responseFormat.name) {
		throw createError("CONFIG_INVALID", "responseFormat.type=json_schema 时需要 name 与 schema", {
			provider,
		});
	}

	validateReasoning(request.reasoning, provider);
	const reasoning = request.reasoning;

	if (reasoning) {
		if (reasoning.ultracode != null || reasoning.summaryMode === "none" || (reasoning.summaryMode && protocol !== "responses")) {
			throw createError("CONFIG_INVALID", "该协议不支持请求的思考选项", { provider });
		}

		const effort = reasoning.effort ?? "";

		if (["ultra", "persistent"].includes(effort) || (protocol === "gemini" && ["xhigh", "max"].includes(effort))) {
			throw createError("CONFIG_INVALID", "该协议不支持请求的思考档位", { provider });
		}
	}
}

/**
 * 校验 reasoning 字段的公共约束，厂商自身的取值范围由厂商校验
 */
export function validateReasoning(reasoning: Reasoning | null | undefined, provider: string): void {
	if (reasoning === undefined || reasoning === null) {
		return;
	}

	const hasEffort = reasoning.effort !== undefined && reasoning.effort !== null;
	const hasBudgetTokens = reasoning.budgetTokens !== undefined && reasoning.budgetTokens !== null;

	if (reasoning.summaryMode != null && (!["none", "auto", "concise", "detailed"].includes(reasoning.summaryMode) || reasoning.effort === "none")) {
		throw createError("CONFIG_INVALID", "摘要参数无效", { provider });
	}

	if (hasEffort && !REASONING_EFFORTS.has(String(reasoning.effort))) {
		throw createError("CONFIG_INVALID", `不支持的 reasoning.effort：${String(reasoning.effort)}`, {
			provider,
		});
	}

	if (hasEffort && hasBudgetTokens) {
		throw createError("CONFIG_INVALID", "reasoning.effort 与 reasoning.budgetTokens 只能二选一", {
			provider,
		});
	}

	if (hasBudgetTokens && (!Number.isInteger(reasoning.budgetTokens) || Number(reasoning.budgetTokens) <= 0)) {
		throw createError("CONFIG_INVALID", "reasoning.budgetTokens 必须是正整数", {
			provider,
		});
	}

	if (reasoning.effort === "none" && reasoning.includeContent === true) {
		throw createError("CONFIG_INVALID", "reasoning.effort 为 none 时不能要求返回思考内容", {
			provider,
		});
	}
}

/**
 * 判断请求是否设置了需要发送给厂商的 reasoning 参数，includeContent 为 false 时不算
 */
export function hasReasoningSettings(reasoning: Reasoning | null | undefined): reasoning is Reasoning {
	if (reasoning === undefined || reasoning === null) {
		return false;
	}

	const hasEffort = reasoning.effort !== undefined && reasoning.effort !== null;
	const hasBudgetTokens = reasoning.budgetTokens !== undefined && reasoning.budgetTokens !== null;

	return hasEffort || hasBudgetTokens || reasoning.summaryMode != null || reasoning.includeContent === true;
}

function validateMessage(message: Message, provider: string): void {
	if (!MESSAGE_ROLES.has(message.role)) {
		throw createError("CONFIG_INVALID", `不支持的消息角色：${String(message.role)}`, {
			provider,
		});
	}

	if (!Array.isArray(message.content) || message.content.length === 0) {
		throw createError("CONFIG_INVALID", "Message.content 至少需要 1 个内容片段", {
			provider,
		});
	}

	for (const part of message.content) {
		validatePartCacheControl(part, provider);

		// 空文本的 system 片段会被跳过，不能承载缓存断点
		if (message.role === "system" && part.type === "text" && part.text === "" && isCacheControlSet(part)) {
			throw createError("CONFIG_INVALID", "空文本的 system 片段不能设置 cacheControl", {
				provider,
			});
		}

		if (part.type === "tool_call" && message.role !== "assistant") {
			throw createError("CONFIG_INVALID", "tool_call 只能出现在 assistant 消息中", {
				provider,
			});
		}

		if (part.type === "reasoning" && message.role !== "assistant") {
			throw createError("CONFIG_INVALID", "reasoning 只能出现在 assistant 消息中", {
				provider,
			});
		}

		if (part.type === "tool_result" && message.role !== "tool") {
			throw createError("CONFIG_INVALID", "tool_result 只能出现在 tool 消息中", {
				provider,
			});
		}

		if (part.type === "file") {
			validateFilePart(part, message.role, provider);
			continue;
		}

		if (part.type === "image") {
			const hasUrl = typeof part.url === "string" && part.url !== "";
			const hasBase64 = typeof part.base64 === "string" && part.base64 !== "";

			if (hasUrl === hasBase64 || (hasBase64 && !part.mimeType)) {
				throw createError("CONFIG_INVALID", "image 片段需要 url，或 base64 加 mimeType，二者只能选一种", {
					provider,
				});
			}
		}
	}
}

/**
 * 校验片段的 cacheControl，reasoning 片段未定义该字段，出现时报 CONFIG_INVALID
 */
function validatePartCacheControl(part: ContentPart, provider: string): void {
	const cacheControl: unknown = (part as {
		cacheControl?: unknown;
	}).cacheControl;

	if (part.type !== "reasoning") {
		validateCacheControl(cacheControl, provider);
		return;
	}

	if (cacheControl !== undefined && cacheControl !== null) {
		throw createError("CONFIG_INVALID", `${part.type} 片段不支持 cacheControl`, {
			provider,
		});
	}
}

/**
 * 校验 cacheControl 的取值：type 只允许 ephemeral，ttl 只允许 5m 或 1h，缺省与 null 表示不设断点
 */
function validateCacheControl(cacheControl: unknown, provider: string): void {
	if (cacheControl === undefined || cacheControl === null) {
		return;
	}

	if (typeof cacheControl !== "object" || Array.isArray(cacheControl)) {
		throw createError("CONFIG_INVALID", "cacheControl 必须是对象", {
			provider,
		});
	}

	const fields = cacheControl as Record<string, unknown>;

	if (fields.type !== "ephemeral") {
		throw createError("CONFIG_INVALID", `不支持的 cacheControl.type：${String(fields.type)}`, {
			provider,
		});
	}

	if (fields.ttl !== undefined && fields.ttl !== null && !CACHE_CONTROL_TTLS.has(String(fields.ttl))) {
		throw createError("CONFIG_INVALID", `不支持的 cacheControl.ttl：${String(fields.ttl)}`, {
			provider,
		});
	}
}

/**
 * 判断请求的内容片段或工具定义是否设置了缓存断点
 */
export function hasCacheControl(request: ModelRequest): boolean {
	for (const message of request.messages) {
		for (const part of message.content) {
			if (isCacheControlSet(part)) {
				return true;
			}
		}
	}

	for (const tool of request.tools ?? []) {
		if (tool.cacheControl !== undefined && tool.cacheControl !== null) {
			return true;
		}
	}

	return false;
}

/**
 * 判断 text、image、file、tool_call、tool_result 片段是否设置了缓存断点，reasoning 片段一律返回 false
 */
export function isCacheControlSet(part: ContentPart): part is ContentPart & {
	cacheControl: CacheControl;
} {
	if (part.type === "reasoning") {
		return false;
	}

	return part.cacheControl !== undefined && part.cacheControl !== null;
}

/**
 * 校验 file 片段的公共约束，厂商对来源与 mimeType 的限制在映射时校验
 */
function validateFilePart(part: FilePart, role: string, provider: string): void {
	if (role !== "user") {
		throw createError("CONFIG_INVALID", "file 只能出现在 user 消息中", {
			provider,
		});
	}

	if (typeof part.mimeType !== "string" || part.mimeType === "") {
		throw createError("CONFIG_INVALID", "file 片段需要非空的 mimeType", {
			provider,
		});
	}

	const sources = [
		part.base64,

		part.url,

		part.fileId,
	];
	let sourceCount = 0;

	for (const source of sources) {
		if (source === undefined || source === null) {
			continue;
		}

		if (typeof source !== "string" || source === "") {
			throw createError("CONFIG_INVALID", "file 片段的 base64、url、fileId 不能为空字符串", {
				provider,
			});
		}

		sourceCount += 1;
	}

	if (sourceCount !== 1) {
		throw createError("CONFIG_INVALID", "file 片段需要 base64、url、fileId 三者之一，且只能选一种", {
			provider,
		});
	}
}

/**
 * 取 file 片段唯一的来源，调用前须已通过 validateModelRequest 校验
 */
export function resolveFileSource(part: FilePart): FileSource {
	if (typeof part.base64 === "string") {
		return {
			kind: "base64",
			value: part.base64,
		};
	}

	if (typeof part.url === "string") {
		return {
			kind: "url",
			value: part.url,
		};
	}

	return {
		kind: "fileId",
		value: String(part.fileId),
	};
}

/**
 * 取请求模型名，缺省时使用配置的 default_model
 */
export function resolveModelName(request: ModelRequest, defaultModel: string | undefined, provider: string): string {
	const model = request.model ?? defaultModel;

	if (!model) {
		throw createError("CONFIG_INVALID", "请求未指定 model，且配置中没有 default_model", {
			provider,
		});
	}

	return model;
}

/**
 * 合并配置 native_options 与请求 providerOptions，键与已映射字段重名时报 CONFIG_INVALID
 */
export function mergeProviderOptions(
	nativeOptions: Record<string, unknown>,
	providerOptions: Record<string, unknown> | null | undefined,
	mappedKeys: ReadonlySet<string>,
	provider: string,
): Record<string, unknown> {
	const merged: Record<string, unknown> = {
		...nativeOptions,
		...providerOptions,
	};

	for (const key of Object.keys(merged)) {
		if (mappedKeys.has(key)) {
			throw createError("CONFIG_INVALID", `providerOptions 的键 ${key} 与已映射字段重名`, {
				provider,
			});
		}
	}

	return merged;
}

/**
 * 计算单次请求超时毫秒数，请求级覆盖配置级
 */
export function resolveTimeoutMilliseconds(request: ModelRequest, timeoutSeconds: number): number {
	const effectiveSeconds = request.timeoutSeconds ?? timeoutSeconds;

	return Math.round(effectiveSeconds * 1000);
}

/**
 * 按顺序拼接全部非空 system text 片段，片段之间用空行分隔
 */
export function collectSystemText(messages: readonly Message[]): string | null {
	const systemTexts: string[] = [];

	for (const message of messages) {
		if (message.role !== "system") {
			continue;
		}

		for (const part of message.content) {
			if (part.type === "text" && part.text !== "") {
				systemTexts.push(part.text);
			}
		}
	}

	if (systemTexts.length === 0) {
		return null;
	}

	return systemTexts.join("\n\n");
}

/**
 * 解析工具参数 JSON 字符串，Anthropic 与 Gemini 需要对象形式
 */
export function parseToolArguments(argumentsText: string, provider: string): Record<string, unknown> {
	try {
		return parseArgumentObject(argumentsText);
	} catch {
		throw createError("CONFIG_INVALID", "工具调用参数无效", { provider });
	}
}

export function createEmptyUsage(): Usage {
	return {
		inputTokens: null,
		outputTokens: null,
		cachedInputTokens: null,
		reasoningTokens: null,
		totalTokens: null,
	};
}

export function sumNullableCounts(first: number | null, second: number | null): number | null {
	if (first === null || second === null) {
		return null;
	}

	return first + second;
}

/**
 * 校验工具参数对象中的数值和重复键
 */
export function parseArgumentObject(text: string): Record<string, unknown> {
	if (text.length > 1048576) {
		throw new Error("工具参数超过限制");
	}

	const parsed: unknown = JSON.parse(text, (_key, value: unknown) => {
		if (typeof value === "number" && !Number.isFinite(value)) {
			throw new Error("工具参数数值无效");
		}

		return value;
	});

	if (parsed === null || typeof parsed !== "object" || Array.isArray(parsed)) {
		throw new Error("工具参数必须为对象");
	}

	// JSON.parse 只保留重名键的最后一个值，按原始对象边界核对各层键名
	const levels: Set<string>[] = [];
	for (const match of text.matchAll(/"(?:[^"\\]|\\.)*"\s*:?|[{}]/g)) {
		const token = match[0];
		if (token === "{") {
			levels.push(new Set());
		} else if (token === "}") {
			levels.pop();
		} else if (token.endsWith(":")) {
			const key: string = JSON.parse(token.slice(0, -1));
			const keys = levels[levels.length - 1];
			if (keys.has(key)) {
				throw new Error("工具参数键重复");
			}

			keys.add(key);
		}
	}

	return parsed as Record<string, unknown>;
}

export function buildModelResponse(fields: ModelResponseFields): ModelResponse {
	const execution: ExecutionInfo = {
		dispatch: "sent",
		failureConfirmed: null,
		vendorFinishReason: fields.vendorFinishReason,
		truncated: fields.finishReason === "length",
		filtered: fields.finishReason === "content_filter",
		usage: fields.usage,
	};
	recordTier(execution, fields.effectiveTier);

	function invalidCall(message: string): CommonLlmError {
		const failure = createError("PROVIDER_ERROR", message, fields);
		recordExecution(failure.info, execution);
		return failure;
	}

	const textParts: string[] = [];
	const toolCalls: ToolCall[] = [];

	const identifiers = new Set<string>();
	const contentParts: ResponseContentPart[] = [];
	for (const part of fields.contentParts) {
		if (part.type === "tool_call") {
			if (fields.finishReason === "length" || fields.finishReason === "content_filter") {
				continue;
			}

			if (fields.finishReason !== "tool_calls" || isBlankToolField(part.id) || isBlankToolField(part.name) || identifiers.has(part.id)) {
				throw invalidCall("工具调用标识、名称或终止状态无效");
			}

			try {
				parseArgumentObject(part.arguments);
			} catch {
				throw invalidCall("工具调用参数无效");
			}

			identifiers.add(part.id);
		}

		contentParts.push(part);
		if (part.type === "text") {
			textParts.push(part.text);
			continue;
		}

		if (part.type === "tool_call") {
			toolCalls.push(Object.defineProperty({
				id: part.id,
				name: part.name,
				arguments: part.arguments,
			}, "idSource", { value: part.idSource ?? "vendor" }));
		}
	}

	if (fields.finishReason === "tool_calls" && (!identifiers.size || identifiers.size > 1024)) {
		throw invalidCall("工具调用数量无效");
	}

	const response: ModelResponse = {
		provider: fields.provider,
		model: fields.model,
		id: fields.id,
		contentParts,
		text: textParts.join(""),
		toolCalls,
		finishReason: fields.finishReason,
		vendorFinishReason: fields.vendorFinishReason,
		usage: fields.usage,
		traceId: fields.traceId,
		requestId: fields.requestId,
	};

	execution.failureConfirmed = false;
	recordExecution(response, execution);

	if (fields.rawResponse !== undefined && fields.rawResponse !== null) {
		response.rawResponse = fields.rawResponse;
	}

	return response;
}

/**
 * 为单个流生成带递增 sequence 的 ModelEvent
 */
export class ModelEventSequencer {
	readonly execution: ExecutionInfo = {
		dispatch: "unknown",
		failureConfirmed: null,
	};
	requestId: string | null = null;
	private nextSequence = 0;
	private startedEmitted = false;

	constructor(
		readonly provider: string,
		readonly traceId: string,
	) {}

	get hasStarted(): boolean {
		return this.startedEmitted;
	}

	started(model: string | null, id: string | null): ModelStartedEvent {
		this.startedEmitted = true;

		return {
			type: "started",
			traceId: this.traceId,
			sequence: this.takeSequence(),
			provider: this.provider,
			model,
			id,
		};
	}

	textDelta(text: string): ModelTextDeltaEvent {
		return {
			type: "text_delta",
			traceId: this.traceId,
			sequence: this.takeSequence(),
			provider: this.provider,
			text,
		};
	}

	reasoningDelta(text: string): ModelReasoningDeltaEvent {
		return {
			type: "reasoning_delta",
			traceId: this.traceId,
			sequence: this.takeSequence(),
			provider: this.provider,
			text,
		};
	}

	toolCallDelta(index: number, id: string | null, name: string | null, argumentsDelta: string): ModelToolCallDeltaEvent {
		return {
			type: "tool_call_delta",
			traceId: this.traceId,
			sequence: this.takeSequence(),
			provider: this.provider,
			index,
			id,
			name,
			argumentsDelta,
		};
	}

	usage(usage: Usage): ModelUsageEvent {
		this.execution.usage = usage;
		return {
			type: "usage",
			traceId: this.traceId,
			sequence: this.takeSequence(),
			provider: this.provider,
			usage,
		};
	}

	completed(response: ModelResponse): ModelCompletedEvent {
		return {
			type: "completed",
			traceId: this.traceId,
			sequence: this.takeSequence(),
			provider: this.provider,
			response,
		};
	}

	error(error: ErrorInfo): ModelErrorEvent {
		const execution = error.execution ?? this.execution;
		if (!error.requestId && this.requestId) {
			error.requestId = redactText(this.requestId);
		}

		if (error.requestId || this.nextSequence || this.execution.usage) {
			execution.dispatch = "sent";
		}

		execution.usage ??= this.execution.usage;
		execution.hasOutput = this.execution.hasOutput;
		execution.requestedServiceTier = this.execution.requestedServiceTier;
		recordExecution(error, execution);
		return {
			type: "error",
			traceId: this.traceId,
			sequence: this.takeSequence(),
			provider: this.provider,
			error,
		};
	}

	private takeSequence(): number {
		const sequence = this.nextSequence;
		this.nextSequence += 1;

		return sequence;
	}
}

/**
 * 创建跟随调用方信号的 AbortController，调用方取消时同步取消底层请求
 */
export function createLinkedAbortController(parent?: AbortSignal): AbortController {
	const controller = new AbortController();

	if (!parent) {
		return controller;
	}

	if (parent.aborted) {
		controller.abort(parent.reason);
		return controller;
	}

	parent.addEventListener("abort", () => controller.abort(parent.reason), {
		once: true,
	});

	return controller;
}

/**
 * 编排一次流式调用，保证只有一个终止事件，调用方提前停止时关闭底层流
 */
export async function* runModelStream(run: ModelStreamRun): AsyncGenerator<ModelEvent> {
	const sequencer = new ModelEventSequencer(run.provider, run.traceId);
	sequencer.execution.requestedServiceTier = requestedTier(run);
	const controller = createLinkedAbortController(run.signal);
	const startedAt = Date.now();
	let hasTerminal = false;

	try {
		for await (const event of run.produce(sequencer, controller.signal)) {
			if (hasTerminal) {
				break;
			}

			if (event.type === "text_delta" || event.type === "reasoning_delta" || event.type === "tool_call_delta") {
				sequencer.execution.hasOutput = true;
			}

			if (event.type === "completed" && event.response.execution) {
				event.response.execution.requestedServiceTier = sequencer.execution.requestedServiceTier;
			}

			if (event.type === "completed" && run.client && run.protocol) {
				bindResponse(event.response, run.client, run.protocol);
			}

			if (event.type === "completed" || event.type === "error") {
				hasTerminal = true;
				logModelCall(run, startedAt, event);
			}

			yield event;
		}

		if (!hasTerminal) {
			const error = createError("PROVIDER_ERROR", "厂商流在完成事件之前结束", {
				provider: run.provider,
				retriable: true,
			});
			const errorEvent = sequencer.error(error.info);
			hasTerminal = true;
			logModelCall(run, startedAt, errorEvent);
			yield errorEvent;
		}
	} catch (caught) {
		if (hasTerminal) {
			return;
		}

		const isCallerAborted = run.signal?.aborted === true;
		let error: CommonLlmError;

		if (isCallerAborted) {
			error = createError("CANCELLED", "调用方取消了流式请求", {
				provider: run.provider,
			});
		} else if (isCommonLlmError(caught)) {
			error = caught;
		} else {
			error = run.convertError(caught, false);
		}

		const errorEvent = sequencer.error(error.info);
		hasTerminal = true;
		logModelCall(run, startedAt, errorEvent);
		yield errorEvent;
	} finally {
		controller.abort();
	}
}

export interface ModelCallRun {
	request?: ModelRequest;
	client?: object;
	protocol?: string;
	provider: string;
	traceId: string;
	model: string | null;
	signal?: AbortSignal | undefined;
	logger: CommonLlmLogger;
	convertError: (error: unknown, isCallerAborted: boolean) => CommonLlmError;
	call: (signal: AbortSignal) => Promise<ModelResponse>;
}

/**
 * 执行一次非流式调用，统一处理取消、错误转换与调用日志
 */
export async function runModelCall(run: ModelCallRun): Promise<ModelResponse> {
	const controller = createLinkedAbortController(run.signal);
	const startedAt = Date.now();

	try {
		const response = await run.call(controller.signal);
		if (response.execution) {
			response.execution.requestedServiceTier = requestedTier(run);
		}

		if (run.client && run.protocol) {
			bindResponse(response, run.client, run.protocol);
		}

		run.logger.info("模型调用完成", {
			provider: run.provider,
			model: response.model ?? run.model,
			durationMs: Date.now() - startedAt,
			traceId: run.traceId,
			usage: response.usage,
		});

		return response;
	} catch (caught) {
		const isCallerAborted = run.signal?.aborted === true;
		let error: CommonLlmError;

		if (isCallerAborted) {
			error = createError("CANCELLED", "调用方取消了请求", {
				provider: run.provider,
			});
		} else if (isCommonLlmError(caught)) {
			error = caught;
		} else {
			error = run.convertError(caught, false);
		}

		if (error.info.execution) {
			error.info.execution.requestedServiceTier = requestedTier(run);
		}

		run.logger.warn("模型调用失败", {
			provider: run.provider,
			model: run.model,
			durationMs: Date.now() - startedAt,
			traceId: run.traceId,
			category: error.category,
		});
		throw error;
	} finally {
		controller.abort();
	}
}

/**
 * 校验请求用到的能力是否在 Provider 能力集合内，不支持时报 SDK_UNSUPPORTED_FEATURE
 */
export function assertRequestFeatures(request: ModelRequest, features: readonly ProviderFeature[], provider: string): void {
	const requiredFeatures: ProviderFeature[] = [];

	if (request.tools && request.tools.length > 0) {
		requiredFeatures.push("tool_calls");
	}

	if (request.responseFormat && request.responseFormat.type === "json_schema") {
		requiredFeatures.push("structured_output");
	}

	for (const message of request.messages) {
		const hasImage = message.content.some((part) => part.type === "image");

		if (hasImage) {
			requiredFeatures.push("vision");
			break;
		}
	}

	for (const message of request.messages) {
		const hasFile = message.content.some((part) => part.type === "file");

		if (hasFile) {
			requiredFeatures.push("file_input");
			break;
		}
	}

	if (hasReasoningSettings(request.reasoning)) {
		requiredFeatures.push("reasoning");
	}

	if (hasCacheControl(request)) {
		requiredFeatures.push("prompt_caching");
	}

	for (const feature of requiredFeatures) {
		if (!features.includes(feature)) {
			throw createError("SDK_UNSUPPORTED_FEATURE", `Provider ${provider} 不支持能力：${feature}`, {
				provider,
			});
		}
	}
}

function logModelCall(run: ModelStreamRun, startedAt: number, event: ModelCompletedEvent | ModelErrorEvent): void {
	const durationMs = Date.now() - startedAt;

	if (event.type === "completed") {
		run.logger.info("模型流式调用完成", {
			provider: run.provider,
			model: event.response.model ?? run.model,
			durationMs,
			traceId: run.traceId,
			usage: event.response.usage,
		});
		return;
	}

	run.logger.warn("模型流式调用失败", {
		provider: run.provider,
		model: run.model,
		durationMs,
		traceId: run.traceId,
		category: event.error.category,
	});
}

/**
 * 判断工具调用字段是否为空，统一按 Unicode 空白字符和字节顺序标记判断
 */
export function isBlankToolField(value: string): boolean {
	return /^[\p{White_Space}\uFEFF]*$/u.test(value);
}

function requestedTier(run: ModelCallRun | ModelStreamRun): string | undefined {
	const protocol = run.protocol === "anthropic" || run.protocol === "gemini" ? run.protocol : "openai";
	try {
		return resolveTier(run.request?.reasoning, run.request?.modelInfo, protocol, run.provider);
	} catch {
		return undefined;
	}
}
