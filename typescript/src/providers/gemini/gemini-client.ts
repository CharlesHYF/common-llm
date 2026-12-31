/**
 * 基于官方 Google GenAI SDK 的 generateContent 实现 ModelClient
 * 创建日期：2026-11-16
 * 修改日期：2026-12-31
 */

import { validateContinuation } from "../../core/continuation.js";
import { resolveTier, validateNativeTier, validateSelection } from "../../core/catalog.js";
import { GoogleGenAI } from "@google/genai";

import { createError } from "../../core/errors.js";
import { hasFeature } from "../../core/capabilities.js";
import {
	assertRequestFeatures,
	mergeProviderOptions,
	resolveModelName,
	resolveTimeoutMilliseconds,
	runModelCall,
	runModelStream,
	validateModelRequest,
} from "../../core/model-support.js";
import { convertGeminiError } from "./gemini-errors.js";
import { fetchGemini } from "./gemini-response.js";
import {
	buildGeminiRequest,
	convertGeminiResponse,
	convertGeminiStream,
	GEMINI_MAPPED_KEYS,
} from "./gemini-mapper.js";

import type { GenerateContentParameters } from "@google/genai";
import type { ModelClient, ProviderClientOptions } from "../../core/clients.js";
import type { CommonLlmError } from "../../core/errors.js";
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
import type { GeminiConversionContext } from "./gemini-mapper.js";

const GEMINI_FEATURES: readonly ProviderFeature[] = [
	"streaming",

	"tool_calls",

	"structured_output",

	"vision",

	"reasoning",

	"file_input",
];

export class GeminiModelClient implements ModelClient {
	readonly provider: string;
	private isClosed = false;
	private readonly client: GoogleGenAI;
	private readonly config: ProviderConfig;
	private readonly logger: CommonLlmLogger;
	private readonly idGenerator: IdGenerator;

	constructor(options: ProviderClientOptions) {
		this.provider = options.name;
		this.config = options.config;
		this.logger = options.logger;
		this.idGenerator = options.idGenerator;
		this.client = new GoogleGenAI({
			apiKey: this.config.api_key ?? "",
			vertexai: false,
			httpOptions: {
				baseUrl: this.config.base_url,
				fetch: fetchGemini,
				timeout: Math.round(this.config.timeout_seconds * 1000),
				// Gemini 的 retryOptions.attempts 含首次请求，因此等于 max_retries + 1
				retryOptions: {
					attempts: this.config.max_retries + 1,
				},
			},
		});
	}

	generate(request: ModelRequest, options: CallOptions = {}): Promise<ModelResponse> {
		const traceId = request.traceId ?? this.idGenerator.createTraceId();

		return runModelCall({
			request,
			client: this,
			protocol: "gemini",
			provider: this.provider,
			traceId,
			model: request.model ?? this.config.default_model ?? null,
			signal: options.signal,
			logger: this.logger,
			convertError: (error) => this.convertError(error),
			call: async (signal) => {
				const response = await this.client.models.generateContent(this.buildParameters(request, signal));

				return convertGeminiResponse(response, this.buildContext(traceId, request));
			},
		});
	}

	stream(request: ModelRequest, options: CallOptions = {}): AsyncIterable<ModelEvent> {
		const traceId = request.traceId ?? this.idGenerator.createTraceId();

		return runModelStream({
			request,
			client: this,
			protocol: "gemini",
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
		return hasFeature(GEMINI_FEATURES, feature);
	}

	capability(): ProviderCapability {
		return {
			provider: this.provider,
			features: [
				...GEMINI_FEATURES,
			],
		};
	}

	nativeClient(): GoogleGenAI {
		return this.client;
	}

	async close(): Promise<void> {
		this.isClosed = true;
	}

	private async *produceStream(request: ModelRequest, traceId: string, sequencer: ModelEventSequencer, signal: AbortSignal): AsyncGenerator<ModelEvent> {
		const parameters = this.buildParameters(request, signal);
		try {
			const chunks = await this.client.models.generateContentStream(parameters);
			yield* convertGeminiStream(chunks, sequencer, this.buildContext(traceId, request));
		} catch (error) {
			if (error instanceof SyntaxError) {
				throw createError("PROVIDER_ERROR", "Gemini 流返回了无效分片", {
					provider: this.provider,
					retriable: true,
				});
			}

			throw error;
		}
	}

	/**
	 * providerOptions 经 httpOptions.extraBody 合并进请求体，超时按请求级覆盖
	 */
	private buildParameters(request: ModelRequest, signal: AbortSignal): GenerateContentParameters {
		if (this.isClosed) {
			throw createError("CONFIG_INVALID", "客户端已关闭", {
				provider: this.provider,
			});
		}

		validateModelRequest(request, this.provider, "gemini");
		const tier = resolveTier(request.reasoning, request.modelInfo, "gemini", this.provider);
		validateContinuation(request.messages, this, this.provider);
		validateSelection(request.modelInfo, this.provider, "api", request.model ?? this.config.default_model, request.reasoning?.effort, this);
		assertRequestFeatures(request, GEMINI_FEATURES, this.provider);
		const model = resolveModelName(request, this.config.default_model, this.provider);
		const extraBody = mergeProviderOptions(this.config.native_options, request.providerOptions, GEMINI_MAPPED_KEYS, this.provider);
		validateNativeTier(request.modelInfo, extraBody, this.provider);

		if (tier) {
			if ("serviceTier" in extraBody || "service_tier" in extraBody) {
				throw createError("CONFIG_INVALID", "速度与原生选项冲突", { provider: this.provider });
			}

			extraBody.serviceTier = tier;
		}
		const geminiRequest = buildGeminiRequest(request, this.provider);
		const httpOptions: Record<string, unknown> = {
			timeout: resolveTimeoutMilliseconds(request, this.config.timeout_seconds),
		};

		if (Object.keys(extraBody).length > 0) {
			httpOptions.extraBody = extraBody;
		}

		const parameters = {
			model,
			contents: geminiRequest.contents,
			config: {
				...geminiRequest.config,
				abortSignal: signal,
				httpOptions,
			},
		};

		return parameters as unknown as GenerateContentParameters;
	}

	private buildContext(traceId: string, request: ModelRequest): GeminiConversionContext {
		return {
			provider: this.provider,
			traceId,
			includeRawResponse: request.includeRawResponse === true,
		};
	}

	private convertError(error: unknown): CommonLlmError {
		return convertGeminiError(error, this.provider, [
			this.config.api_key,
		]);
	}
}
