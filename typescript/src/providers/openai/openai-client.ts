/**
 * 基于官方 OpenAI SDK 实现 Responses 与 Chat Completions 两种协议的 ModelClient
 * 创建日期：2026-11-16
 * 修改日期：2026-12-31
 */

import { validateContinuation } from "../../core/continuation.js";
import { resolveTier, validateNativeTier, validateSelection } from "../../core/catalog.js";
import OpenAI from "openai";

import { createError } from "../../core/errors.js";
import { hasFeature } from "../../core/capabilities.js";
import {
	assertRequestFeatures,
	hasReasoningSettings,
	mergeProviderOptions,
	resolveModelName,
	resolveTimeoutMilliseconds,
	runModelCall,
	runModelStream,
	validateModelRequest,
} from "../../core/model-support.js";
import {
	buildChatBody,
	CHAT_MAPPED_KEYS,
	CHAT_REASONING_MAPPED_KEYS,
	convertChatCompletion,
	convertChatStream,
} from "./chat-mapper.js";
import { convertOpenAiError, fetchOpenAi } from "./openai-errors.js";
import {
	buildResponsesBody,
	convertResponsesResponse,
	convertResponsesStream,
	RESPONSES_MAPPED_KEYS,
	RESPONSES_REASONING_MAPPED_KEYS,
} from "./responses-mapper.js";

import type { ChatCompletionCreateParamsNonStreaming, ChatCompletionCreateParamsStreaming } from "openai/resources/chat/completions";
import type { ResponseCreateParamsNonStreaming, ResponseCreateParamsStreaming } from "openai/resources/responses/responses";
import type { ModelClient, ProviderClientOptions } from "../../core/clients.js";
import type { CommonLlmError } from "../../core/errors.js";
import type { JsonRecord } from "../../core/json.js";
import type { ModelEventSequencer } from "../../core/model-support.js";
import type {
	CallOptions,
	ModelEvent,
	ModelRequest,
	ModelResponse,
	ProviderCapability,
	ProviderFeature,
} from "../../core/types.js";
import type { ProviderConfig } from "../../config/types.js";
import type { CommonLlmLogger } from "../../observability/logger.js";
import type { IdGenerator } from "../../observability/ids.js";
import type { ResponseConversionContext } from "./responses-mapper.js";

const RESPONSES_FEATURES: readonly ProviderFeature[] = [
	"streaming",

	"tool_calls",

	"structured_output",

	"vision",

	"reasoning",

	"file_input",
];

const CHAT_FEATURES: readonly ProviderFeature[] = [
	"streaming",

	"tool_calls",

	"structured_output",

	"vision",

	"reasoning",

	"file_input",
];

export class OpenAiModelClient implements ModelClient {
	readonly provider: string;
	private isClosed = false;
	private readonly client: OpenAI;
	private readonly config: ProviderConfig;
	private readonly logger: CommonLlmLogger;
	private readonly idGenerator: IdGenerator;
	private readonly features: readonly ProviderFeature[];

	constructor(options: ProviderClientOptions) {
		this.provider = options.name;
		this.config = options.config;
		this.logger = options.logger;
		this.idGenerator = options.idGenerator;
		this.features = this.config.api === "chat_completions" ? CHAT_FEATURES : RESPONSES_FEATURES;
		this.client = new OpenAI({
			apiKey: this.config.api_key ?? "",
			baseURL: this.config.base_url,
			timeout: Math.round(this.config.timeout_seconds * 1000),
			maxRetries: this.config.max_retries,
			fetch: fetchOpenAi,
			organization: null,
			project: null,
		});
	}

	generate(request: ModelRequest, options: CallOptions = {}): Promise<ModelResponse> {
		const traceId = request.traceId ?? this.idGenerator.createTraceId();

		return runModelCall({
			request,
			client: this,
			protocol: this.config.api,
			provider: this.provider,
			traceId,
			model: request.model ?? this.config.default_model ?? null,
			signal: options.signal,
			logger: this.logger,
			convertError: (error) => this.convertError(error),
			call: async (signal) => {
				const prepared = this.prepareRequest(request);
				const requestOptions = {
					signal,
					timeout: resolveTimeoutMilliseconds(request, this.config.timeout_seconds),
				};

				if (this.config.api === "chat_completions") {
					const body = buildChatBody(request, prepared.model, prepared.extraBody) as unknown as ChatCompletionCreateParamsNonStreaming;
					const result = await this.client.chat.completions.create(body, requestOptions).withResponse();

					return convertChatCompletion(result.data, this.buildContext(traceId, result.request_id, request));
				}

				const body = buildResponsesBody(request, prepared.model, prepared.extraBody) as unknown as ResponseCreateParamsNonStreaming;
				const result = await this.client.responses.create(body, requestOptions).withResponse();

				return convertResponsesResponse(result.data, this.buildContext(traceId, result.request_id, request));
			},
		});
	}

	stream(request: ModelRequest, options: CallOptions = {}): AsyncIterable<ModelEvent> {
		const traceId = request.traceId ?? this.idGenerator.createTraceId();

		return runModelStream({
			request,
			client: this,
			protocol: this.config.api,
			provider: this.provider,
			traceId,
			model: request.model ?? this.config.default_model ?? null,
			signal: options.signal,
			logger: this.logger,
			convertError: (error) => this.convertError(error),
			produce: (sequencer, signal) => this.produceStream(request, traceId, sequencer, signal),
		});
	}

	supports(feature: string): boolean {
		return hasFeature(this.features, feature);
	}

	capability(): ProviderCapability {
		return {
			provider: this.provider,
			features: [
				...this.features,
			],
		};
	}

	nativeClient(): OpenAI {
		return this.client;
	}

	async close(): Promise<void> {
		this.isClosed = true;
	}

	private async *produceStream(request: ModelRequest, traceId: string, sequencer: ModelEventSequencer, signal: AbortSignal): AsyncGenerator<ModelEvent> {
		const prepared = this.prepareRequest(request);
		const requestOptions = {
			signal,
			timeout: resolveTimeoutMilliseconds(request, this.config.timeout_seconds),
		};

		if (this.config.api === "chat_completions") {
			const body = {
				...buildChatBody(request, prepared.model, prepared.extraBody),
				stream: true,
				stream_options: {
					include_usage: true,
				},
			} as unknown as ChatCompletionCreateParamsStreaming;
			const result = await this.client.chat.completions.create(body, requestOptions).withResponse();
			sequencer.requestId = result.request_id ?? null;
			yield* convertChatStream(result.data, sequencer, this.buildContext(traceId, result.request_id, request));
			return;
		}

		const body = {
			...buildResponsesBody(request, prepared.model, prepared.extraBody),
			stream: true,
		} as unknown as ResponseCreateParamsStreaming;
		const result = await this.client.responses.create(body, requestOptions).withResponse();
		sequencer.requestId = result.request_id ?? null;
		yield* convertResponsesStream(result.data, sequencer, this.buildContext(traceId, result.request_id, request));
	}

	private prepareRequest(request: ModelRequest): {
		model: string;
		extraBody: JsonRecord;
	} {
		if (this.isClosed) {
			throw createError("CONFIG_INVALID", "客户端已关闭", {
				provider: this.provider,
			});
		}

		validateModelRequest(request, this.provider, this.config.api);
		validateContinuation(request.messages, this, this.provider);
		validateSelection(request.modelInfo, this.provider, "api", request.model ?? this.config.default_model, request.reasoning?.effort, this);
		assertRequestFeatures(request, this.features, this.provider);
		const mappedKeys = this.selectMappedKeys(request);
		const tier = resolveTier(request.reasoning, request.modelInfo, "openai", this.provider);
		const extraBody = mergeProviderOptions(this.config.native_options, request.providerOptions, mappedKeys, this.provider);
		validateNativeTier(request.modelInfo, extraBody, this.provider);

		if (tier) {
			if ("service_tier" in extraBody || "serviceTier" in extraBody) {
				throw createError("CONFIG_INVALID", "服务等级与原生选项冲突", { provider: this.provider });
			}

			extraBody.service_tier = tier;
		}

		return {
			model: resolveModelName(request, this.config.default_model, this.provider),
			extraBody,
		};
	}

	/**
	 * 请求设置了 reasoning 时，对应的厂商参数键也计入已映射字段
	 */
	private selectMappedKeys(request: ModelRequest): ReadonlySet<string> {
		const hasReasoning = hasReasoningSettings(request.reasoning);

		if (this.config.api === "chat_completions") {
			return hasReasoning ? CHAT_REASONING_MAPPED_KEYS : CHAT_MAPPED_KEYS;
		}

		return hasReasoning ? RESPONSES_REASONING_MAPPED_KEYS : RESPONSES_MAPPED_KEYS;
	}

	private buildContext(traceId: string, requestId: string | null, request: ModelRequest): ResponseConversionContext {
		return {
			provider: this.provider,
			traceId,
			requestId,
			includeRawResponse: request.includeRawResponse === true,
		};
	}

	private convertError(error: unknown): CommonLlmError {
		return convertOpenAiError(error, this.provider, [
			this.config.api_key,
		]);
	}
}
