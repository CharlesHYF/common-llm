/**
 * CommonLlm Facade：按配置装配 Provider 与 Agent 客户端并路由调用
 * 创建日期：2026-11-16
 * 修改日期：2026-12-31
 */

import { bindCatalog, originOf, validateCatalogOptions } from "./core/catalog.js";
import { listClaudeModels } from "./agents/claude-code/claude-code-catalog.js";
import { ClaudeCodeAgentClient } from "./agents/claude-code/claude-code-client.js";
import { CodexAgentClient } from "./agents/codex/codex-client.js";
import { ConfigResolver } from "./config/resolver.js";
import { emptyQuota, QuotaWatch } from "./core/quota.js";
import { listApiModels, listCodexModels, resolveEfforts, withCodexProbe } from "./core/discovery.js";
import { createError, isCommonLlmError } from "./core/errors.js";
import { createLeveledLogger, SILENT_LOGGER } from "./observability/logger.js";
import { UUID_ID_GENERATOR } from "./observability/ids.js";
import { AnthropicModelClient } from "./providers/anthropic/anthropic-client.js";
import { GeminiModelClient } from "./providers/gemini/gemini-client.js";
import { GeminiEmbeddingClient } from "./providers/gemini/gemini-embedding-client.js";
import { GeminiImageClient } from "./providers/gemini/gemini-image-client.js";
import { OpenAiModelClient } from "./providers/openai/openai-client.js";
import { OpenAiEmbeddingClient } from "./providers/openai/openai-embedding-client.js";
import { OpenAiImageClient } from "./providers/openai/openai-image-client.js";

import type { ConfigProvider } from "./config/config-provider.js";
import type { CommonLlmConfig, CommonLlmConfigInput } from "./config/types.js";
import type { QuotaSnapshot } from "./core/quota.js";
import type { CatalogOptions, ModelCatalog } from "./core/catalog.js";
import type { EmbeddingClient, ImageClient, LoginAgentClient, ModelClient } from "./core/clients.js";
import type {
	AgentCapability,
	AgentName,
	CallOptions,
	EmbeddingRequest,
	EmbeddingResponse,
	ImageEvent,
	ImageRequest,
	ImageResponse,
	ModelErrorEvent,
	ModelEvent,
	ModelRequest,
	ModelResponse,
	ProviderCapability,
} from "./core/types.js";
import type { CommonLlmLogger } from "./observability/logger.js";
import type { IdGenerator } from "./observability/ids.js";

export interface CommonLlmOptions {
	configPath?: string;
	configProvider?: ConfigProvider;
	overrides?: CommonLlmConfigInput;
	logger?: CommonLlmLogger;
	idGenerator?: IdGenerator;
	environment?: NodeJS.ProcessEnv;
	workingDirectory?: string;
}

/**
 * 一次配置对应的一组客户端；reload 后旧的一组在进行中的调用结束后关闭
 */
interface ClientGeneration {
	config: CommonLlmConfig;
	models: Map<string, ModelClient>;
	images: Map<string, ImageClient>;
	embeddings: Map<string, EmbeddingClient>;
	agents: Map<AgentName, LoginAgentClient>;
	activeCalls: number;
	isRetired: boolean;
	isClosed: boolean;
}

export class CommonLlm {
	private readonly refreshes = new WeakMap<ClientGeneration, Map<string, Promise<ModelCatalog>>>();
	private generation: ClientGeneration;
	private readonly retiredGenerations = new Set<ClientGeneration>();

	private constructor(
		private readonly resolver: ConfigResolver,
		private readonly options: CommonLlmOptions,
		config: CommonLlmConfig,
	) {
		this.generation = this.buildGeneration(config);
	}

	/**
	 * 按配置装配客户端；未传 configProvider 与 configPath 时从默认路径加载文件配置
	 */
	static async create(options: CommonLlmOptions = {}): Promise<CommonLlm> {
		const resolver = new ConfigResolver({
			configPath: options.configPath,
			configProvider: options.configProvider,
			overrides: options.overrides,
			environment: options.environment,
			workingDirectory: options.workingDirectory,
		});
		const config = await resolver.resolve();

		return new CommonLlm(resolver, options, config);
	}

	get config(): CommonLlmConfig {
		return this.generation.config;
	}

	async generate(request: ModelRequest, options?: CallOptions): Promise<ModelResponse> {
		const generation = this.generation;
		const client = this.findModel(generation, request.provider);
		generation.activeCalls += 1;

		try {
			return await client.generate(request, options);
		} finally {
			this.finishCall(generation);
		}
	}

	async *stream(request: ModelRequest, options?: CallOptions): AsyncGenerator<ModelEvent> {
		const generation = this.generation;
		let client: ModelClient;

		try {
			client = this.findModel(generation, request.provider);
		} catch (error) {
			yield this.buildPreflightError(request, error);
			return;
		}

		generation.activeCalls += 1;

		try {
			yield* client.stream(request, options);
		} finally {
			this.finishCall(generation);
		}
	}

	async generateImage(request: ImageRequest, options?: CallOptions): Promise<ImageResponse> {
		const generation = this.generation;
		const client = this.findImage(generation, request.provider);
		generation.activeCalls += 1;

		try {
			return await client.generate(request, options);
		} finally {
			this.finishCall(generation);
		}
	}

	async *streamImage(request: ImageRequest, options?: CallOptions): AsyncGenerator<ImageEvent> {
		const generation = this.generation;
		let client: ImageClient;

		try {
			client = this.findImage(generation, request.provider);
		} catch (error) {
			yield this.buildPreflightError(request, error);
			return;
		}

		generation.activeCalls += 1;

		try {
			yield* client.stream(request, options);
		} finally {
			this.finishCall(generation);
		}
	}

	image(provider: string): ImageClient {
		return this.findImage(this.generation, provider);
	}

	async embed(request: EmbeddingRequest, options?: CallOptions): Promise<EmbeddingResponse> {
		const generation = this.generation;
		const client = this.findEmbedding(generation, request.provider);
		generation.activeCalls += 1;

		try {
			return await client.embed(request, options);
		} finally {
			this.finishCall(generation);
		}
	}

	embedding(provider: string): EmbeddingClient {
		return this.findEmbedding(this.generation, provider);
	}

	model(provider: string): ModelClient {
		return this.findModel(this.generation, provider);
	}

	agent(name: AgentName): LoginAgentClient {
		const client = this.generation.agents.get(name);

		if (!client) {
			throw createError("CONFIG_INVALID", `Agent ${name} 未启用或未配置`, {
				provider: name,
			});
		}

		return client;
	}

	/**
	 * 查询指定来源的模型，只有显式选择 current_account 才读取用户配置
	 */
	async listModels(sourceType: string, provider: string, scope: ModelCatalog["scope"] = "isolated", options: CatalogOptions = {}): Promise<ModelCatalog> {
		const generation = this.generation;

		if (generation.isClosed || generation.isRetired || (scope !== "isolated" && scope !== "current_account")) {
			throw createError("CONFIG_INVALID", "客户端已关闭或目录作用域无效", { provider });
		}

		generation.activeCalls += 1;

		try {
			validateCatalogOptions(sourceType, provider, options);
			let result: ModelCatalog;

			if (sourceType === "api") {
				this.model(provider);
				result = await listApiModels(provider, generation.config.providers[provider], scope, options);
			} else if (sourceType === "cli" && (provider === "claude_code" || provider === "codex")) {
				this.agent(provider);
				const query = provider === "codex" ? listCodexModels : listClaudeModels;
				const config = generation.config.agents[provider];
				result = await query({ ...config, timeout_seconds: options.timeoutSeconds ?? config.timeout_seconds }, this.options.environment ?? process.env, scope, options);
			} else {
				throw createError("SDK_UNSUPPORTED_FEATURE", "当前来源不支持模型目录查询", { provider });
			}

			if (this.generation !== generation || generation.isRetired) {
				throw createError("CONFIG_INVALID", "模型查询期间配置已失效", { provider });
			}

			if (options.source && result.source !== options.source) {
				throw createError("CONFIG_INVALID", "未取得指定目录来源", { provider });
			}

			bindCatalog(result, sourceType === "api" ? this.model(provider) : this.agent(provider as AgentName));
			return resolveEfforts(result, sourceType === "api" ? generation.config.providers[provider].type : "");
		} finally {
			this.finishCall(generation);
		}
	}

	isCatalogCurrent(catalog: ModelCatalog): boolean {
		const generation = this.generation;
		const client = catalog.sourceType === "api" ? generation.models.get(catalog.provider) : generation.agents.get(catalog.provider as AgentName);
		return !generation.isClosed && !generation.isRetired && !!client && !!catalog.observedAt && originOf(catalog) === originOf(client);
	}

	async refreshModels(sourceType: string, provider: string, scope: ModelCatalog["scope"] = "isolated", options: CatalogOptions = {}): Promise<ModelCatalog> {
		const generation = this.generation;
		validateCatalogOptions(sourceType, provider, options);
		const key = JSON.stringify([sourceType, provider, scope, options.source, options.cursor, options.limit, options.maxPages, options.includeHidden, options.timeoutSeconds, options.maxResponseBytes]);
		const pending = this.refreshes.get(generation) ?? new Map<string, Promise<ModelCatalog>>();
		this.refreshes.set(generation, pending);
		let query = pending.get(key);

		if (!query) {
			query = this.listModels(sourceType, provider, scope, options);
			pending.set(key, query);
		}

		try {
			const result = await query;

			if (generation !== this.generation || generation.isRetired || generation.isClosed) {
				throw createError("CONFIG_INVALID", "模型刷新配置已失效", { provider });
			}

			return bindCatalog(structuredClone(result), sourceType === "api" ? this.model(provider) : this.agent(provider as AgentName), result.observedAt);
		} finally {
			if (pending.get(key) === query) {
				pending.delete(key);
			}
		}
	}

	watchQuota(provider: AgentName): QuotaWatch {
		this.agent(provider);
		const generation = this.generation;
		return new QuotaWatch(provider, () => {
			return this.generation === generation && !generation.isRetired && !generation.isClosed;
		});
	}

	async getQuota(sourceType: string, provider: string, scope: ModelCatalog["scope"] = "isolated"): Promise<QuotaSnapshot> {
		const generation = this.generation;

		if (generation.isClosed || (scope !== "isolated" && scope !== "current_account")) {
			throw createError("CONFIG_INVALID", "客户端已关闭或额度作用域无效", { provider });
		}

		if (sourceType === "api") {
			this.model(provider);
			return emptyQuota(provider, sourceType);
		}

		if (sourceType !== "cli" || (provider !== "claude_code" && provider !== "codex")) {
			throw createError("CONFIG_INVALID", "额度来源无效", { provider });
		}

		const watch = this.watchQuota(provider);
		const config = generation.config.agents[provider];

		if (scope === "current_account" && provider === "codex" && config.auth_mode === "cli_existing_session") {
			const limits = await withCodexProbe(config, this.options.environment ?? process.env, scope, (call) => {
				return call("account/rateLimits/read", {});
			});
			watch.observe(limits);
		}

		return watch.snapshot;
	}

	refreshQuota(sourceType: string, provider: string, scope: ModelCatalog["scope"] = "isolated"): Promise<QuotaSnapshot> {
		return this.getQuota(sourceType, provider, scope);
	}

	async listQuotas(scope: ModelCatalog["scope"] = "isolated"): Promise<QuotaSnapshot[]> {
		const generation = this.generation;
		const results: QuotaSnapshot[] = [];

		for (const [kind, clients] of [["api", generation.models], ["cli", generation.agents]] as const) {
			for (const name of clients.keys()) {
				try {
					results.push(await this.getQuota(kind, name, scope));
				} catch (error) {
					results.push(emptyQuota(name, kind, isCommonLlmError(error) ? error.info.category : "PROVIDER_ERROR"));
				}
			}
		}

		if (generation !== this.generation || generation.isRetired || generation.isClosed) {
			throw createError("CONFIG_INVALID", "额度查询配置已失效");
		}

		return results;
	}

	async listModelsAll(scope: ModelCatalog["scope"] = "isolated"): Promise<ModelCatalog[]> {
		const generation = this.generation;
		const results: ModelCatalog[] = [];

		for (const [sourceType, clients] of [["api", generation.models], ["cli", generation.agents]] as const) {
			for (const provider of clients.keys()) {
				try {
					results.push(await this.listModels(sourceType, provider, scope));
				} catch (error) {
					results.push({
						provider,
						scope,
						sourceType,
						source: "unavailable",
						status: "unavailable",
						models: [],
						currentModel: null,
						currentEffort: null,
						ultracode: null,
						nextCursor: null,
						warnings: [isCommonLlmError(error) ? error.info.category : "PROVIDER_ERROR"],
					});
				}
			}
		}

		if (generation !== this.generation || generation.isRetired) {
			throw createError("CONFIG_INVALID", "模型查询期间配置已失效");
		}

		return results;
	}

	listProviders(): ProviderCapability[] {
		const capabilities: ProviderCapability[] = [];

		for (const [name, client] of this.generation.models) {
			const features = [
				...client.capability().features,
			];

			if (this.generation.embeddings.has(name)) {
				features.push("embeddings");
			}

			const imageClient = this.generation.images.get(name);

			for (const feature of imageClient?.capability().features ?? []) {
				features.push(feature);
			}

			capabilities.push({
				provider: name,
				features,
			});
		}

		return capabilities;
	}

	async listAgents(): Promise<AgentCapability[]> {
		const capabilities: AgentCapability[] = [];

		for (const client of this.generation.agents.values()) {
			capabilities.push(await client.capabilities());
		}

		return capabilities;
	}

	/**
	 * 重新加载全部配置来源；失败时保留旧配置并抛出 CONFIG_INVALID
	 */
	async reload(): Promise<void> {
		let config: CommonLlmConfig;

		try {
			config = await this.resolver.resolve();
		} catch (error) {
			const reason = isCommonLlmError(error) ? error.message : "配置加载失败";

			throw createError("CONFIG_INVALID", `reload 失败，继续使用旧配置：${reason}`, {
				cause: error,
			});
		}

		const previous = this.generation;
		if (previous.isClosed) {
			throw createError("CONFIG_INVALID", "客户端已关闭");
		}

		this.generation = this.buildGeneration(config);
		previous.isRetired = true;
		this.retiredGenerations.add(previous);

		if (previous.activeCalls === 0) {
			await this.closeGeneration(previous);
		}
	}

	async close(): Promise<void> {
		this.generation.isRetired = true;
		const closing = [this.closeGeneration(this.generation)];

		for (const generation of this.retiredGenerations) {
			closing.push(this.closeGeneration(generation));
		}

		await Promise.all(closing);
	}

	private buildGeneration(config: CommonLlmConfig): ClientGeneration {
		const baseLogger = this.options.logger ?? SILENT_LOGGER;
		const logger = createLeveledLogger(baseLogger, config.common.log_level);
		const idGenerator = this.options.idGenerator ?? UUID_ID_GENERATOR;
		const models: Map<string, ModelClient> = new Map();
		const images: Map<string, ImageClient> = new Map();
		const embeddings: Map<string, EmbeddingClient> = new Map();
		const agents: Map<AgentName, LoginAgentClient> = new Map();

		for (const [name, providerConfig] of Object.entries(config.providers)) {
			if (!providerConfig.enabled) {
				continue;
			}

			const clientOptions = {
				name,
				config: providerConfig,
				logger,
				idGenerator,
			};

			// 图片与 embedding 客户端复用同一实例的 SDK 客户端，Anthropic 没有这两项能力
			if (providerConfig.type === "openai") {
				const modelClient = new OpenAiModelClient(clientOptions);
				models.set(name, modelClient);
				images.set(name, new OpenAiImageClient(clientOptions, modelClient.nativeClient()));
				embeddings.set(name, new OpenAiEmbeddingClient(clientOptions, modelClient.nativeClient()));
			} else if (providerConfig.type === "anthropic") {
				models.set(name, new AnthropicModelClient(clientOptions));
			} else {
				const modelClient = new GeminiModelClient(clientOptions);
				models.set(name, modelClient);
				images.set(name, new GeminiImageClient(clientOptions, modelClient.nativeClient()));
				embeddings.set(name, new GeminiEmbeddingClient(clientOptions, modelClient.nativeClient()));
			}
		}

		const generation: ClientGeneration = {
			config,
			models,
			images,
			embeddings,
			agents,
			activeCalls: 0,
			isRetired: false,
			isClosed: false,
		};

		const acquireRun = (provider: AgentName): (() => void) => {
			if (generation.isRetired) {
				throw createError("CONFIG_INVALID", "客户端已关闭", {
					provider,
				});
			}

			generation.activeCalls += 1;
			return () => this.finishCall(generation);
		};

		if (config.agents.claude_code.enabled) {
			agents.set("claude_code", new ClaudeCodeAgentClient({
				config: config.agents.claude_code,
				acquireRun: () => acquireRun("claude_code"),
				logger,
				idGenerator,
				environment: this.options.environment,
			}));
		}

		if (config.agents.codex.enabled) {
			agents.set("codex", new CodexAgentClient({
				config: config.agents.codex,
				acquireRun: () => acquireRun("codex"),
				logger,
				idGenerator,
				environment: this.options.environment,
			}));
		}

		return generation;
	}

	private buildPreflightError(request: ModelRequest | ImageRequest, error: unknown): ModelErrorEvent {
		if (!isCommonLlmError(error)) {
			throw error;
		}

		return {
			type: "error",
			provider: request.provider,
			traceId: request.traceId ?? (this.options.idGenerator ?? UUID_ID_GENERATOR).createTraceId(),
			sequence: 0,
			error: error.info,
		};
	}

	private findModel(generation: ClientGeneration, provider: string): ModelClient {
		const client = generation.models.get(provider);

		if (!client) {
			throw createError("CONFIG_INVALID", `Provider ${provider} 未启用或未配置`, {
				provider,
			});
		}

		return client;
	}

	/**
	 * 未启用的实例报 CONFIG_INVALID，已启用但厂商不支持图片生成时报 SDK_UNSUPPORTED_FEATURE
	 */
	private findImage(generation: ClientGeneration, provider: string): ImageClient {
		const client = generation.images.get(provider);

		if (client) {
			return client;
		}

		if (generation.models.has(provider)) {
			throw createError("SDK_UNSUPPORTED_FEATURE", `Provider ${provider} 不支持图片生成`, {
				provider,
			});
		}

		throw createError("CONFIG_INVALID", `Provider ${provider} 未启用或未配置`, {
			provider,
		});
	}

	/**
	 * 未启用的实例报 CONFIG_INVALID，已启用但厂商不支持 embeddings 时报 SDK_UNSUPPORTED_FEATURE
	 */
	private findEmbedding(generation: ClientGeneration, provider: string): EmbeddingClient {
		const client = generation.embeddings.get(provider);

		if (client) {
			return client;
		}

		if (generation.models.has(provider)) {
			throw createError("SDK_UNSUPPORTED_FEATURE", `Provider ${provider} 不支持 embeddings`, {
				provider,
			});
		}

		throw createError("CONFIG_INVALID", `Provider ${provider} 未启用或未配置`, {
			provider,
		});
	}

	private finishCall(generation: ClientGeneration): void {
		generation.activeCalls -= 1;

		if (generation.isRetired && generation.activeCalls === 0) {
			void this.closeGeneration(generation);
		}
	}

	private async closeGeneration(generation: ClientGeneration): Promise<void> {
		if (generation.isClosed) {
			return;
		}

		generation.isClosed = true;
		this.retiredGenerations.delete(generation);
		const closing: Promise<void>[] = [];

		for (const client of generation.models.values()) {
			closing.push(client.close());
		}

		for (const client of generation.images.values()) {
			closing.push(client.close());
		}

		for (const client of generation.embeddings.values()) {
			closing.push(client.close());
		}

		for (const client of generation.agents.values()) {
			closing.push(client.close());
		}

		await Promise.all(closing);
	}
}
