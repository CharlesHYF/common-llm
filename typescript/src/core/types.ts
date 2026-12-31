/**
 * 定义模型调用与 Agent 调用的跨语言契约类型
 * 创建日期：2026-11-16
 * 修改日期：2026-12-31
 */

import type { ErrorInfo, ExecutionInfo } from "./errors.js";

export type MessageRole = "system" | "user" | "assistant" | "tool";

export type CacheControlTtl = "5m" | "1h";

/**
 * 缓存断点，type 只允许 ephemeral，ttl 缺省时不发送并由厂商按 5m 处理
 */
export interface CacheControl {
	type: "ephemeral";
	ttl?: CacheControlTtl | null;
}

export interface TextPart {
	type: "text";
	text: string;
	cacheControl?: CacheControl | null;
}

export interface ImagePart {
	type: "image";
	url?: string;
	base64?: string;
	mimeType?: string;
	cacheControl?: CacheControl | null;
}

/**
 * 文件输入片段，base64、url、fileId 三选一，只能出现在 user 消息中
 */
export interface FilePart {
	type: "file";
	mimeType: string;
	base64?: string | null;
	url?: string | null;
	fileId?: string | null;
	filename?: string | null;
	cacheControl?: CacheControl | null;
}

export interface ToolCallPart {
	readonly idSource?: "vendor" | "local";
	readonly vendorId?: string;
	type: "tool_call";
	id: string;
	name: string;
	arguments: string;
	cacheControl?: CacheControl | null;
}

export interface ToolResultPart {
	type: "tool_result";
	toolCallId: string;
	content: string;
	isError?: boolean;
	cacheControl?: CacheControl | null;
}

export interface ReasoningPart {
	type: "reasoning";
	id: string | null;
	text: string | null;
	signature: string | null;
	redacted: boolean;
}

export type ContentPart = TextPart | ImagePart | FilePart | ToolCallPart | ToolResultPart | ReasoningPart;

export type ResponseContentPart = TextPart | ToolCallPart | ReasoningPart;

export interface Message {
	role: MessageRole;
	content: ContentPart[];
}

export interface ToolDefinition {
	name: string;
	description?: string | null;
	parameters: Record<string, unknown>;
	cacheControl?: CacheControl | null;
}

export type ToolChoice =
	| {
		type: "auto" | "none" | "required";
	}
	| {
		type: "tool";
		name: string;
	};

export type ResponseFormat =
	| {
		type: "text";
	}
	| {
		type: "json_schema";
		name: string;
		schema: Record<string, unknown>;
		strict?: boolean | null;
	};

export type ReasoningEffort = "none" | "minimal" | "low" | "medium" | "high" | "xhigh" | "max" | "ultra" | "persistent";

export interface Reasoning {
	fast?: boolean | null;
	serviceTier?: string | null;
	summaryMode?: "auto" | "concise" | "detailed" | "none" | null;
	ultracode?: boolean | null;
	effort?: ReasoningEffort | null;
	budgetTokens?: number | null;
	includeContent?: boolean | null;
}

export interface ModelRequest {
	modelInfo?: import("./catalog.js").ModelInfo | null;
	provider: string;
	model?: string | null;
	messages: Message[];
	temperature?: number | null;
	maxOutputTokens?: number | null;
	timeoutSeconds?: number | null;
	tools?: ToolDefinition[] | null;
	toolChoice?: ToolChoice | null;
	responseFormat?: ResponseFormat | null;
	reasoning?: Reasoning | null;
	providerOptions?: Record<string, unknown> | null;
	includeRawResponse?: boolean | null;
	traceId?: string | null;
	requestId?: string | null;
	metadata?: Record<string, string> | null;
}

export interface ToolCall {
	readonly idSource?: "vendor" | "local";
	id: string;
	name: string;
	arguments: string;
}

export interface Usage {
	cacheWriteTokens?: number | null;
	inputTokens: number | null;
	outputTokens: number | null;
	cachedInputTokens: number | null;
	reasoningTokens: number | null;
	totalTokens: number | null;
}

export type FinishReason = "stop" | "length" | "tool_calls" | "content_filter" | "other";

export interface ModelResponse {
	execution?: ExecutionInfo;
	provider: string;
	model: string | null;
	id: string | null;
	contentParts: ResponseContentPart[];
	text: string;
	toolCalls: ToolCall[];
	finishReason: FinishReason;
	vendorFinishReason: string | null;
	usage: Usage;
	traceId: string;
	requestId: string | null;
	rawResponse?: Record<string, unknown> | null;
}

interface ModelEventBase {
	traceId: string;
	sequence: number;
	provider: string;
}

export interface ModelStartedEvent extends ModelEventBase {
	type: "started";
	model: string | null;
	id: string | null;
}

export interface ModelTextDeltaEvent extends ModelEventBase {
	type: "text_delta";
	text: string;
}

export interface ModelReasoningDeltaEvent extends ModelEventBase {
	type: "reasoning_delta";
	text: string;
}

export interface ModelToolCallDeltaEvent extends ModelEventBase {
	type: "tool_call_delta";
	index: number;
	id: string | null;
	name: string | null;
	argumentsDelta: string;
}

export interface ModelUsageEvent extends ModelEventBase {
	type: "usage";
	usage: Usage;
}

export interface ModelCompletedEvent extends ModelEventBase {
	type: "completed";
	response: ModelResponse;
}

export interface ModelErrorEvent extends ModelEventBase {
	type: "error";
	error: ErrorInfo;
}

export type ModelEvent =
	| ModelStartedEvent
	| ModelTextDeltaEvent
	| ModelReasoningDeltaEvent
	| ModelToolCallDeltaEvent
	| ModelUsageEvent
	| ModelCompletedEvent
	| ModelErrorEvent;

export type AgentName = "claude_code" | "codex";

export type SandboxMode = "read-only" | "workspace-write" | "danger-full-access";

export interface AgentArtifact {
	threadId: string;
	turnId: string;
	itemId: string;
	mediaType: string;
	path: string;
}

export interface AgentRequest {
	tools?: ToolDefinition[];
	images?: ImagePart[];
	executionMode?: "standard" | "ephemeral" | "ephemeral_image";
	scope?: "isolated" | "current_account";
	outputDirectory?: string;
	reasoning?: Reasoning | null;
	modelInfo?: import("./catalog.js").ModelInfo | null;
	agent: AgentName;
	prompt: string;
	workingDirectory?: string | null;
	sessionId?: string | null;
	model?: string | null;
	timeoutSeconds?: number | null;
	permissionMode?: string | null;
	sandboxMode?: SandboxMode | null;
	allowedTools?: string[] | null;
	envAllowlist?: string[] | null;
	nativeOptions?: Record<string, unknown> | null;
	traceId?: string | null;
}

export type ApprovalDecision = "approve" | "approve_for_session" | "decline" | "cancel";

export type ApprovalKind = "command" | "file_change" | "tool";

export interface ApprovalRequest {
	approvalId: string;
	kind: ApprovalKind;
	summary: string;
	toolName: string | null;
	input: Record<string, unknown> | null;
	runId: string;
	sessionId: string | null;
}

export type ApprovalHandler = (request: ApprovalRequest) => ApprovalDecision | Promise<ApprovalDecision>;

export interface AgentUsage extends Usage {
	costUsd: number | null;
	numTurns: number | null;
}

export type AgentStatus = "completed" | "failed" | "cancelled";

export interface AgentReasoningPart {
	segmentId: string;
	parentToolUseId: string | null;
	text: string;
}

export interface AgentReasoningEvent extends AgentEventBase {
	interrupted?: boolean;
	type: "reasoning_started" | "reasoning_delta" | "reasoning_completed";
	segmentId: string;
	parentToolUseId: string | null;
	delta: string | null;
}

export interface AgentResult {
	artifacts?: AgentArtifact[];
	toolCalls?: ToolCall[];
	execution?: ExecutionInfo;
	firstTextMs?: number;
	reasoningMs?: number;
	elapsedMs?: number;
	reasoningParts?: AgentReasoningPart[];
	runId: string;
	sessionId: string | null;
	status: AgentStatus;
	finalText: string;
	events?: AgentEvent[] | null;
	usage: AgentUsage | null;
	exitCode: number | null;
	error: ErrorInfo | null;
}

export type FileChangeKind = "add" | "update" | "delete";

export interface FileChange {
	path: string;
	kind: FileChangeKind;
}

interface AgentEventBase {
	traceId: string;
	runId: string;
	sessionId: string | null;
	sequence: number;
	agent: AgentName;
}

export interface AgentStartedEvent extends AgentEventBase {
	type: "started";
	model: string | null;
	workingDirectory: string;
}

export interface AgentMessageEvent extends AgentEventBase {
	type: "message";
	role: "assistant" | "user";
	text: string;
	isDelta: boolean;
}

export interface AgentToolStartedEvent extends AgentEventBase {
	type: "tool_started";
	toolCallId: string;
	toolName: string;
	input: Record<string, unknown> | null;
}

export interface AgentToolCompletedEvent extends AgentEventBase {
	type: "tool_completed";
	toolCallId: string;
	toolName: string | null;
	output: string | null;
	isError: boolean;
}

export interface AgentFileChangedEvent extends AgentEventBase {
	type: "file_changed";
	changes: FileChange[];
}

export interface AgentApprovalRequestedEvent extends AgentEventBase {
	type: "approval_requested";
	approvalId: string;
	kind: ApprovalKind;
	summary: string;
	decision: ApprovalDecision;
}

export interface AgentUsageEvent extends AgentEventBase {
	type: "usage";
	usage: AgentUsage;
}

export interface AgentCompletedEvent extends AgentEventBase {
	type: "completed";
	result: AgentResult;
}

export interface AgentFailedEvent extends AgentEventBase {
	type: "failed";
	error: ErrorInfo;
}

export interface AgentCancelledEvent extends AgentEventBase {
	execution?: ExecutionInfo;
	type: "cancelled";
}

export interface AgentRawVendorEvent extends AgentEventBase {
	type: "raw_vendor_event";
	vendorType: string;
	payload: Record<string, unknown>;
}

export type AgentEvent =
	| AgentStartedEvent
	| AgentReasoningEvent
	| AgentMessageEvent
	| AgentToolStartedEvent
	| AgentToolCompletedEvent
	| AgentFileChangedEvent
	| AgentApprovalRequestedEvent
	| AgentUsageEvent
	| AgentCompletedEvent
	| AgentFailedEvent
	| AgentCancelledEvent
	| AgentRawVendorEvent;

export type AgentEventType = AgentEvent["type"];

export type ProviderFeature =
	| "streaming"
	| "tool_calls"
	| "structured_output"
	| "vision"
	| "reasoning"
	| "file_input"
	| "prompt_caching"
	| "embeddings"
	| "image_generation"
	| "image_edit"
	| "image_mask"
	| "image_streaming"
	| "image_multiple";

export interface ProviderCapability {
	provider: string;
	features: ProviderFeature[];
}

export type AgentFeature = "streaming" | "session_resume" | "approvals" | "interrupt" | "cost";

export type AgentImplementation = "sdk" | "cli" | "app_server";

export interface AgentCapability {
	agent: AgentName;
	implementation: AgentImplementation;
	executablePath: string | null;
	version: string | null;
	features: AgentFeature[];
	eventTypes: AgentEventType[];
	supportedOptions: string[] | null;
}

export interface ImageInput {
	base64?: string;
	mimeType?: string;
	url?: string;
}

export interface ImageRequest {
	provider: string;
	model?: string | null;
	prompt: string;
	images?: ImageInput[] | null;
	mask?: ImageInput | null;
	n?: number | null;
	size?: string | null;
	aspectRatio?: string | null;
	imageSize?: string | null;
	quality?: string | null;
	outputFormat?: string | null;
	outputCompression?: number | null;
	background?: string | null;
	partialImages?: number | null;
	providerOptions?: Record<string, unknown> | null;
	timeoutSeconds?: number | null;
	includeRawResponse?: boolean | null;
	traceId?: string | null;
	requestId?: string | null;
	metadata?: Record<string, string> | null;
}

export interface GeneratedImage {
	data: Uint8Array;
	mimeType: string;
	url: string | null;
	revisedPrompt: string | null;
}

export interface ImageResponse {
	provider: string;
	model: string | null;
	id: string | null;
	images: GeneratedImage[];
	text: string;
	usage: Usage;
	traceId: string;
	requestId: string | null;
	rawResponse?: Record<string, unknown> | Record<string, unknown>[] | null;
}

interface ImageEventBase {
	traceId: string;
	sequence: number;
	provider: string;
}

export interface ImageStartedEvent extends ImageEventBase {
	type: "started";
	model: string | null;
	id: string | null;
}

export interface ImagePartialEvent extends ImageEventBase {
	type: "partial_image";
	imageIndex: number;
	partialIndex: number;
	data: Uint8Array;
	mimeType: string;
}

export interface ImageCompletedItemEvent extends ImageEventBase {
	type: "image_completed";
	imageIndex: number;
	image: GeneratedImage;
}

export interface ImageUsageEvent extends ImageEventBase {
	type: "usage";
	usage: Usage;
}

export interface ImageCompletedEvent extends ImageEventBase {
	type: "completed";
	response: ImageResponse;
}

export interface ImageErrorEvent extends ImageEventBase {
	type: "error";
	error: ErrorInfo;
}

export type ImageEvent =
	| ImageStartedEvent
	| ImagePartialEvent
	| ImageCompletedItemEvent
	| ImageUsageEvent
	| ImageCompletedEvent
	| ImageErrorEvent;

export type EmbeddingTaskType = "retrieval_query" | "retrieval_document" | "semantic_similarity" | "classification" | "clustering";

export interface EmbeddingRequest {
	provider: string;
	model?: string | null;
	inputs: string[];
	dimensions?: number | null;
	taskType?: EmbeddingTaskType | null;
	providerOptions?: Record<string, unknown> | null;
	timeoutSeconds?: number | null;
	traceId?: string | null;
}

export interface Embedding {
	index: number;
	vector: number[];
}

export interface EmbeddingUsage {
	inputTokens: number | null;
}

export interface EmbeddingResponse {
	provider: string;
	model: string;
	embeddings: Embedding[];
	usage: EmbeddingUsage;
	traceId: string;
	requestId: string | null;
}

export interface CallOptions {
	signal?: AbortSignal;
}

export interface AgentRunOptions {
	signal?: AbortSignal;
	approvalHandler?: ApprovalHandler;
}
