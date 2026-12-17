/**
 * 基于 Google GenAI SDK 的 embedContent 实现文本向量化
 * 创建日期：2026-11-30
 * 修改日期：2026-12-17
 */

import { createError } from "../../core/errors.js";
import { hasFeature } from "../../core/capabilities.js";
import {
	buildEmbeddingMismatchError,
	resolveEmbeddingModel,
	runEmbeddingCall,
	validateEmbeddingRequest,
} from "../../core/embedding-support.js";
import { mergeProviderOptions } from "../../core/model-support.js";
import { convertGeminiError } from "./gemini-errors.js";

import type {
	Content,
	EmbedContentConfig,
	EmbedContentParameters,
	EmbedContentResponse,
	GoogleGenAI,
	HttpOptions,
} from "@google/genai";
import type { EmbeddingClient, ProviderClientOptions } from "../../core/clients.js";
import type { CommonLlmError } from "../../core/errors.js";
import type {
	CallOptions,
	Embedding,
	EmbeddingRequest,
	EmbeddingResponse,
	ProviderFeature,
} from "../../core/types.js";
import type { ProviderConfig } from "../../config/types.js";
import type { CommonLlmLogger } from "../../observability/logger.js";
import type { IdGenerator } from "../../observability/ids.js";

const GEMINI_EMBEDDING_FEATURES: readonly ProviderFeature[] = [
	"embeddings",
];

// batchEmbedContents 请求体顶层只有 requests 由本库写入
const GEMINI_EMBEDDING_MAPPED_KEYS: ReadonlySet<string> = new Set([
	"requests",
]);

export class GeminiEmbeddingClient implements EmbeddingClient {
	readonly provider: string;
	private isClosed = false;
	private readonly config: ProviderConfig;
	private readonly logger: CommonLlmLogger;
	private readonly idGenerator: IdGenerator;

	/**
	 * 复用 GeminiModelClient 创建的 SDK 客户端，不另建连接
	 */
	constructor(
		options: ProviderClientOptions,
		private readonly client: GoogleGenAI,
	) {
		this.provider = options.name;
		this.config = options.config;
		this.logger = options.logger;
		this.idGenerator = options.idGenerator;
	}

	embed(request: EmbeddingRequest, options: CallOptions = {}): Promise<EmbeddingResponse> {
		const traceId = request.traceId ?? this.idGenerator.createTraceId();

		return runEmbeddingCall({
			provider: this.provider,
			traceId,
			model: request.model || this.config.default_embedding_model || null,
			signal: options.signal,
			logger: this.logger,
			convertError: (error) => this.convertError(error),
			call: async (signal) => {
				const parameters = this.buildParameters(request, signal);
				const response = await this.client.models.embedContent(parameters);

				// Go SDK 的 EmbedContentResponse 没有 usageMetadata，为保持四语言一致 inputTokens 固定为 null
				return {
					provider: this.provider,
					model: removeModelPrefix(parameters.model),
					embeddings: this.convertEmbeddings(response, request.inputs.length),
					usage: {
						inputTokens: null,
					},
					traceId,
					requestId: null,
				};
			},
		});
	}

	supports(feature: string): boolean {
		return hasFeature(GEMINI_EMBEDDING_FEATURES, feature);
	}

	nativeClient(): GoogleGenAI {
		return this.client;
	}

	async close(): Promise<void> {
		this.isClosed = true;
	}

	/**
	 * 每条 input 构造一个只含 text 片段的 Content，不传字符串列表，避免 SDK 对 gemini-embedding-2 合并相邻文本
	 */
	private buildParameters(request: EmbeddingRequest, signal: AbortSignal): EmbedContentParameters {
		if (this.isClosed) {
			throw createError("CONFIG_INVALID", "客户端已关闭", {
				provider: this.provider,
			});
		}

		validateEmbeddingRequest(request, this.provider);
		const model = resolveEmbeddingModel(request, this.config.default_embedding_model, this.provider);
		const extraBody = mergeProviderOptions({}, request.providerOptions, GEMINI_EMBEDDING_MAPPED_KEYS, this.provider);
		const contents: Content[] = [];

		for (const input of request.inputs) {
			contents.push({
				parts: [
					{
						text: input,
					},
				],
			});
		}

		const httpOptions: HttpOptions = {
			timeout: Math.round((request.timeoutSeconds ?? this.config.timeout_seconds) * 1000),
		};

		if (Object.keys(extraBody).length > 0) {
			httpOptions.extraBody = extraBody;
		}

		const config: EmbedContentConfig = {
			abortSignal: signal,
			httpOptions,
		};

		if (request.dimensions !== undefined && request.dimensions !== null) {
			config.outputDimensionality = request.dimensions;
		}

		if (request.taskType !== undefined && request.taskType !== null) {
			config.taskType = request.taskType.toUpperCase();
		}

		return {
			model,
			contents,
			config,
		};
	}

	/**
	 * embeddings[i] 对应 inputs[i]，数量不同或某项缺少 values 时报 PROVIDER_ERROR
	 */
	private convertEmbeddings(response: EmbedContentResponse, inputCount: number): Embedding[] {
		const items = response.embeddings ?? [];

		if (items.length !== inputCount) {
			throw buildEmbeddingMismatchError(this.provider, `返回 ${items.length} 个向量，inputs 有 ${inputCount} 条`);
		}

		const embeddings: Embedding[] = [];

		for (let index = 0; index < items.length; index += 1) {
			const values = items[index]?.values;

			if (!Array.isArray(values)) {
				throw buildEmbeddingMismatchError(this.provider, `embeddings[${index}] 缺少 values`);
			}

			embeddings.push({
				index,
				vector: values,
			});
		}

		return embeddings;
	}

	private convertError(error: unknown): CommonLlmError {
		return convertGeminiError(error, this.provider, [
			this.config.api_key,
		]);
	}
}

/**
 * 去掉模型名的 models/ 前缀，响应中的 model 与请求使用的模型名一致
 */
function removeModelPrefix(model: string): string {
	if (model.startsWith("models/")) {
		return model.slice("models/".length);
	}

	return model;
}
