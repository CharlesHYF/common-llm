/**
 * 基于 OpenAI SDK 的 embeddings.create 实现文本向量化
 * 创建日期：2026-11-30
 * 修改日期：2026-12-17
 */

import { hasFeature } from "../../core/capabilities.js";
import { createError } from "../../core/errors.js";
import {
	buildEmbeddingMismatchError,
	resolveEmbeddingModel,
	runEmbeddingCall,
	validateEmbeddingRequest,
} from "../../core/embedding-support.js";
import { mergeProviderOptions } from "../../core/model-support.js";
import { convertOpenAiError } from "./openai-errors.js";

import type OpenAI from "openai";
import type { CreateEmbeddingResponse, EmbeddingCreateParams } from "openai/resources/embeddings";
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

const OPENAI_EMBEDDING_FEATURES: readonly ProviderFeature[] = [
	"embeddings",
];

// 这些键始终由本库写入请求体，与请求是否设置对应字段无关
const OPENAI_EMBEDDING_MAPPED_KEYS: ReadonlySet<string> = new Set([
	"model",

	"input",

	"dimensions",

	"encoding_format",
]);

export class OpenAiEmbeddingClient implements EmbeddingClient {
	readonly provider: string;
	private isClosed = false;
	private readonly config: ProviderConfig;
	private readonly logger: CommonLlmLogger;
	private readonly idGenerator: IdGenerator;

	/**
	 * 复用 OpenAiModelClient 创建的 SDK 客户端，不另建连接
	 */
	constructor(
		options: ProviderClientOptions,
		private readonly client: OpenAI,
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
				const body = this.buildBody(request);
				const result = await this.client.embeddings.create(body, {
					signal,
					timeout: Math.round((request.timeoutSeconds ?? this.config.timeout_seconds) * 1000),
				}).withResponse();

				return {
					provider: this.provider,
					model: result.data.model,
					embeddings: this.convertEmbeddings(result.data, request.inputs.length),
					usage: {
						inputTokens: typeof result.data.usage?.prompt_tokens === "number" ? result.data.usage.prompt_tokens : null,
					},
					traceId,
					requestId: result.request_id,
				};
			},
		});
	}

	supports(feature: string): boolean {
		return hasFeature(OPENAI_EMBEDDING_FEATURES, feature);
	}

	nativeClient(): OpenAI {
		return this.client;
	}

	async close(): Promise<void> {
		this.isClosed = true;
	}

	/**
	 * 按公共校验、providerOptions 冲突、taskType 的顺序校验后组装请求体，显式发送 float 编码避免 SDK 默认改为 base64
	 */
	private buildBody(request: EmbeddingRequest): EmbeddingCreateParams {
		if (this.isClosed) {
			throw createError("CONFIG_INVALID", "客户端已关闭", {
				provider: this.provider,
			});
		}

		validateEmbeddingRequest(request, this.provider);
		const model = resolveEmbeddingModel(request, this.config.default_embedding_model, this.provider);
		const extraBody = mergeProviderOptions({}, request.providerOptions, OPENAI_EMBEDDING_MAPPED_KEYS, this.provider);

		if (request.taskType !== undefined && request.taskType !== null) {
			throw createError("SDK_UNSUPPORTED_FEATURE", "OpenAI embeddings 不支持 taskType", {
				provider: this.provider,
			});
		}

		const body: Record<string, unknown> = {
			...extraBody,
			model,
			input: [
				...request.inputs,
			],
			encoding_format: "float",
		};

		if (request.dimensions !== undefined && request.dimensions !== null) {
			body.dimensions = request.dimensions;
		}

		return body as unknown as EmbeddingCreateParams;
	}

	/**
	 * 按 data[].index 排回 inputs 顺序，下标缺失、重复、越界或未覆盖全部输入时报 PROVIDER_ERROR
	 */
	private convertEmbeddings(response: CreateEmbeddingResponse, inputCount: number): Embedding[] {
		const vectors: (number[] | undefined)[] = new Array<number[] | undefined>(inputCount);
		const items: unknown[] = Array.isArray(response.data) ? response.data : [];

		for (const item of items) {
			const index = (item as { index?: unknown }).index;
			const vector = (item as { embedding?: unknown }).embedding;

			if (typeof index !== "number" || !Number.isInteger(index) || index < 0 || index >= inputCount) {
				throw buildEmbeddingMismatchError(this.provider, `data[].index 缺失或越界：${String(index)}`);
			}

			if (vectors[index] !== undefined) {
				throw buildEmbeddingMismatchError(this.provider, `data[].index 重复：${index}`);
			}

			if (!Array.isArray(vector)) {
				throw buildEmbeddingMismatchError(this.provider, `data[${index}].embedding 不是数组`);
			}

			vectors[index] = vector as number[];
		}

		const embeddings: Embedding[] = [];

		for (let index = 0; index < inputCount; index += 1) {
			const vector = vectors[index];

			if (vector === undefined) {
				throw buildEmbeddingMismatchError(this.provider, `缺少 index ${index} 的向量`);
			}

			embeddings.push({
				index,
				vector,
			});
		}

		return embeddings;
	}

	private convertError(error: unknown): CommonLlmError {
		return convertOpenAiError(error, this.provider, [
			this.config.api_key,
		]);
	}
}
