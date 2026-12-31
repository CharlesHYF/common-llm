/**
 * common-llm 的包入口，导出 Facade、契约类型、配置、Provider 与 Agent 客户端
 * 创建日期：2026-11-16
 * 修改日期：2026-12-31
 */

export { discoverCli } from "./core/installation.js";
export { ClaudeCodeAgentClient, MIN_CLAUDE_CODE_VERSION } from "./agents/claude-code/index.js";
export { CodexAgentClient, MIN_CODEX_VERSION } from "./agents/codex/index.js";
export { getModel, getModelCapabilities } from "./core/catalog.js";
export { continuation, getReasoningParts } from "./core/continuation.js";
export { getRecovery } from "./core/recovery.js";
export { QuotaWatch, getAvailability } from "./core/quota.js";
export { CommonLlm } from "./common-llm.js";
export {
	applyConfigDefaults,
	CONFIG_PATH_ENVIRONMENT_NAME,
	ConfigResolver,
	DEFAULT_CONFIG_FILE_NAME,
	FileConfigProvider,
	mergeConfigInputs,
	substituteEnvironmentVariables,
	validateConfigInput,
	validateResolvedConfig,
} from "./config/index.js";
export {
	AGENT_FEATURES,
	classifyHttpStatus,
	CommonLlmError,
	createError,
	createImageInputFromBytes,
	createImageInputFromFile,
	ERROR_CATEGORIES,
	hasFeature,
	isCommonLlmError,
	PROVIDER_FEATURES,
	redactObject,
	redactText,
	REDACTED_VALUE,
	serializeImageEvent,
	serializeImageResponse,
} from "./core/index.js";
export {
	createConsoleLogger,
	createLeveledLogger,
	SILENT_LOGGER,
	UUID_ID_GENERATOR,
} from "./observability/index.js";
export { AnthropicModelClient } from "./providers/anthropic/index.js";
export { GeminiEmbeddingClient, GeminiImageClient, GeminiModelClient } from "./providers/gemini/index.js";
export { OpenAiEmbeddingClient, OpenAiImageClient, OpenAiModelClient } from "./providers/openai/index.js";
export { VERSION } from "./version.js";

export type { CatalogOptions, ModelCatalog, ModelInfo } from "./core/catalog.js";
export type { CommonLlmOptions } from "./common-llm.js";
export type * from "./config/index.js";
export type * from "./core/index.js";
export type * from "./observability/index.js";
export type { AgentClientOptions, EmbeddingClient, ImageClient, ProviderClientOptions } from "./core/clients.js";

export type { Recovery } from "./core/recovery.js";
export type { QuotaSnapshot, QuotaWindow, Availability } from "./core/quota.js";

export type { CliInstallation } from "./core/installation.js";
