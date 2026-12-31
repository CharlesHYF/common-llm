/**
 * 在独立目录运行受限 CLI，校验单轮任务的线程、工具限制和图片来源
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */

import { spawn } from "node:child_process";
import { randomUUID } from "node:crypto";
import { constants } from "node:fs";
import { lstat, mkdtemp, open, realpath, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, extname, isAbsolute, join } from "node:path";
import { isDeepStrictEqual } from "node:util";

import { DEFAULT_CLAUDE_MAX_INPUT_IMAGE_BYTES, DEFAULT_CODEX_MAX_INPUT_IMAGE_BYTES } from "../config/defaults.js";
import { getAvailability, QuotaWatch } from "./quota.js";
import { isLoginError } from "./recovery.js";
import { VERSION } from "../version.js";
import { resolveTier } from "./catalog.js";
import { CommonLlmError, createError, isCommonLlmError, recordTier } from "./errors.js";
import { isRecord, readRecord, readString } from "./json.js";
import { buildIsolatedEnvironment, checkIdentity, readProbe, verifyProgram } from "./login.js";
import { parseArgumentObject } from "./model-support.js";

import type { ErrorCategory, ErrorInfo } from "./errors.js";
import type { AgentConfig } from "../config/types.js";
import type { AgentEventFactory } from "./agent-support.js";
import type { AgentArtifact, AgentEvent, AgentRequest, AgentUsage, ToolCall } from "./types.js";

type Packet = Record<string, unknown>;

const disabled = ["shell_tool", "unified_exec", "goals", "multi_agent", "multi_agent_v2", "view_image", "apps", "plugins", "tool_suggest", "apply_patch_freeform", "js_repl", "web_search_request", "request_rule", "memories"];
const maxImage = 10 * 1024 * 1024;

const authCodes = new Set(["invalid_api_key", "authentication_error", "authentication_failed", "cloud_credential_error", "unauthorized", "authenticationFailed"]);
const billingCodes = new Set(["insufficient_balance", "credit_balance_exhausted", "billing_error"]);
const quotaCodes = new Set(["insufficient_quota", "organization_spend_limit_exceeded", "organization_usage_limit_exceeded", "project_spend_limit_exceeded", "api_key_spend_limit_exceeded"]);
const usageCodes = new Set(["usageLimitExceeded", "usage_limit_reached"]);
const rateCodes = new Set(["rate_limit_exceeded", "rate_limit_error", "rateLimitExceeded", "rate_limit"]);
const permissionCodes = new Set(["oauth_org_not_allowed", "account_on_hold", "verification_required"]);
const otherClaudeCodes = new Set(["overloaded", "invalid_request", "server_error", "max_output_tokens"]);
const specificCodes = new Set([...authCodes, ...billingCodes, ...quotaCodes, ...usageCodes, ...permissionCodes, "model_not_found"]);

function readClaudeStatus(packet: Packet): number | null {
	const status = packet.api_error_status;
	return typeof status === "number" && Number.isInteger(status) && status >= 400 && status <= 599 ? status : null;
}

function parseClaudeError(code: string, message: string, previous: string): string {
	if (specificCodes.has(code)) {
		return code;
	}

	const text = message.toLowerCase();
	if (isLoginError(text) || text.includes("invalid api key") || text.includes("invalid x-api-key")) {
		return "authentication_failed";
	}

	if (text.includes("credit balance is too low") || text.includes("insufficient balance")) {
		return "insufficient_balance";
	}

	if (specificCodes.has(previous)) {
		return previous;
	}

	if (text.includes("hit your limit") || text.includes("hit your usage limit") || text.includes("hit your session limit")
		|| text.includes("hit your weekly limit") || text.includes("usage limit reached")) {
		return "usage_limit_reached";
	}

	return rateCodes.has(code) || otherClaudeCodes.has(code) ? code : previous;
}

function denied(): never {
	throw createError("SANDBOX_DENIED", "CLI 未满足受限执行要求");
}

function invalid(): never {
	throw createError("CLI_PROTOCOL_ERROR", "受限 CLI 响应不完整");
}

function validateTools(packet: Packet): void {
	for (const entries of [packet.tools, packet.dynamicTools, packet.mcp_servers]) {
		if (entries != null && (!Array.isArray(entries) || entries.length > 0)) {
			denied();
		}
	}
}

function validateConfig(packet: Packet, options: Packet): void {
	validateTools(packet);
	if (packet.config == null) {
		return;
	}

	if (typeof packet.config !== "object" || Array.isArray(packet.config)) {
		denied();
	}

	const config = readRecord(packet, "config");
	for (const [path, expected] of Object.entries(options)) {
		let section = config;
		let key = path;
		while (true) {
			if (key in section && !isDeepStrictEqual(section[key], expected)) {
				denied();
			}

			const index = key.indexOf(".");
			const group = key.slice(0, index);
			if (index < 0 || !(group in section)) {
				break;
			}

			const nested = section[group];
			if (!isRecord(nested)) {
				denied();
			}

			section = nested;
			key = key.slice(index + 1);
		}
	}
}

function buildTurn(request: AgentRequest, config: AgentConfig): { input: Packet[]; outputSchema?: Packet; names: string[] } {
	const flags = request.modelInfo?.capabilities;
	const conflict = createError("CONFIG_INVALID", "工具定义或图片输入不符合受限模式要求");
	const isClaude = request.agent === "claude_code";
	const canReadImages = isClaude ? flags?.vision !== false : flags?.vision === true;
	if ((request.tools?.length || request.images?.length) && request.executionMode !== "ephemeral"
		|| (request.tools?.length && (request.agent !== "codex" || flags?.tools === false))
		|| (request.images?.length && !canReadImages)) {
		throw createError("SDK_UNSUPPORTED_FEATURE", "当前模式或模型未开放所选能力");
	}

	if (config.max_input_images != null && (request.images?.length ?? 0) > config.max_input_images) {
		throw createError("CONFIG_INVALID", "输入图片最多 " + config.max_input_images + " 张");
	}

	const text: Packet = {
		type: "text",
		text: request.prompt,
	};
	if (!isClaude) {
		text.text_elements = [];
	}

	const input: Packet[] = [text];
	let remaining = config.max_input_image_bytes ?? (isClaude ? DEFAULT_CLAUDE_MAX_INPUT_IMAGE_BYTES : DEFAULT_CODEX_MAX_INPUT_IMAGE_BYTES);
	for (const image of request.images ?? []) {
		if (image.type !== "image" || image.url != null || typeof image.base64 !== "string" || !image.base64 || image.base64.length > 4 * Math.ceil(remaining / 3)) {
			throw conflict;
		}

		if (image.mimeType !== "image/png" && image.mimeType !== "image/jpeg" && !(isClaude && image.mimeType === "image/webp")) {
			throw conflict;
		}

		const bytes = Buffer.from(image.base64, "base64");
		remaining -= bytes.length;
		if (remaining < 0 || bytes.toString("base64") !== image.base64) {
			throw conflict;
		}

		if (isClaude) {
			input.push({
				type: "image",
				source: {
					type: "base64",
					media_type: image.mimeType,
					data: image.base64,
				},
			});
			continue;
		}

		input.push({
			type: "image",
			url: "data:" + image.mimeType + ";base64," + image.base64,
		});
	}

	const names: string[] = [];
	for (const tool of request.tools ?? []) {
		if (!tool.name?.trim() || names.includes(tool.name) || tool.parameters?.type !== "object" || tool.cacheControl) {
			throw conflict;
		}

		names.push(tool.name);
	}

	if (!names.length) {
		return { input, names };
	}

	const outputSchema = {
		type: "object",
		additionalProperties: false,
		required: ["text", "proposals"],
		properties: {
			text: { type: "string" },
			proposals: {
				type: "array",
				description: "仅提议调用，直接回答时返回空数组。可选工具 " + JSON.stringify(request.tools),
				items: {
					type: "object",
					additionalProperties: false,
					required: ["name", "arguments"],
					properties: {
						name: { type: "string", enum: names },
						arguments: { type: "string", description: "符合工具参数定义的 JSON 对象字符串" },
					},
				},
			},
		},
	};
	return { input, outputSchema, names };
}

function parseProposals(text: string, names: string[], turnId: string): { text: string; calls: ToolCall[] } {
	try {
		const reply = parseArgumentObject(text);
		if (Object.keys(reply).length !== 2 || typeof reply.text !== "string" || !Array.isArray(reply.proposals) || reply.proposals.length > 1024) {
			invalid();
		}

		const calls: ToolCall[] = [];
		for (const proposal of reply.proposals) {
			if (!isRecord(proposal) || Object.keys(proposal).length !== 2 || typeof proposal.name !== "string" || !names.includes(proposal.name) || typeof proposal.arguments !== "string") {
				invalid();
			}

			parseArgumentObject(proposal.arguments);
			calls.push(Object.defineProperty({
				id: turnId + "-" + calls.length,
				name: proposal.name,
				arguments: proposal.arguments,
			}, "idSource", { value: "local" }));
		}

		return { text: reply.text, calls };
	} catch {
		invalid();
	}
}

async function validateLimits(request: AgentRequest, config: AgentConfig): Promise<string | null> {
	const mode = request.executionMode;
	const conflict = createError("CONFIG_INVALID", "受限模式与请求或配置冲突", { provider: request.agent });
	if ((mode !== "ephemeral" && mode !== "ephemeral_image") || !["current_account", "isolated"].includes(request.scope ?? "isolated")
		|| request.sessionId != null || request.permissionMode != null || (request.sandboxMode != null && request.sandboxMode !== "read-only")
		|| request.workingDirectory || request.allowedTools?.length || request.envAllowlist?.length || Object.keys(request.nativeOptions ?? {}).length
		|| Object.keys(config.native_options).length || config.allowed_tools.length || config.env_allowlist.length || !request.prompt?.trim()) {
		throw conflict;
	}

	const reasoning = request.reasoning;
	if (reasoning?.ultracode || reasoning?.includeContent || reasoning?.summaryMode || reasoning?.budgetTokens != null) {
		throw createError("SDK_UNSUPPORTED_FEATURE", "受限模式仅支持速度和思考档位");
	}

	const folder = request.outputDirectory;
	if (mode === "ephemeral_image") {
		if (request.agent !== "codex" || !folder || !isAbsolute(folder) || !(await lstat(folder)).isDirectory()) {
			throw conflict;
		}

		return realpath(folder);
	}

	if (folder != null) {
		throw conflict;
	}

	return null;
}

async function saveImage(home: string, output: string, threadId: string, turnId: string, image: Packet): Promise<AgentArtifact> {
	const source = readString(image, "savedPath");
	const folder = join(home, "generated_images", threadId);
	if (!source || !/^[\w-]+$/.test(threadId) || dirname(source) !== folder || extname(source) !== ".png" || await realpath(folder) !== folder) {
		denied();
	}

	const info = await lstat(source);
	if (!info.isFile() || info.nlink !== 1 || info.size <= 8 || info.size > maxImage || await realpath(output) !== output) {
		denied();
	}

	const file = await open(source, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
	const bytes = Buffer.alloc(info.size);
	try {
		const current = await file.stat();
		if (current.ino !== info.ino || current.dev !== info.dev || (await file.read(bytes)).bytesRead !== info.size || bytes.subarray(0, 8).toString("hex") !== "89504e470d0a1a0a") {
			denied();
		}
	} finally {
		await file.close();
	}

	const path = join(output, randomUUID() + ".png");
	const target = await open(path, "wx", 0o600);
	try {
		await target.writeFile(bytes);
	} catch (error) {
		await rm(path, { force: true });
		throw error;
	} finally {
		await target.close();
	}

	return {
		threadId,
		turnId,
		itemId: String(image.id),
		mediaType: "image/png",
		path,
	};
}

function count(value: unknown): number | null {
	return typeof value === "number" && Number.isSafeInteger(value) && value >= 0 ? value : null;
}

function readUsage(row: Packet, claude: boolean): AgentUsage {
	let input = count(claude ? row.input_tokens : row.inputTokens);
	const output = count(claude ? row.output_tokens : row.outputTokens);
	const cached = count(claude ? row.cache_read_input_tokens : row.cachedInputTokens);
	const write = count(row.cache_creation_input_tokens);
	if (claude && input !== null) {
		input += (cached ?? 0) + (write ?? 0);
	}

	let total = count(row.totalTokens);
	if (claude && input !== null && output !== null) {
		total = input + output;
	}

	return {
		inputTokens: input,
		outputTokens: output,
		cachedInputTokens: cached,
		cacheWriteTokens: write,
		reasoningTokens: count(row.reasoningOutputTokens),
		totalTokens: total,
		costUsd: null,
		numTurns: null,
	};
}

async function* readPackets(stream: AsyncIterable<Buffer>, config: AgentConfig): AsyncGenerator<Packet> {
	let buffer = Buffer.alloc(0);
	let remaining = config.max_output_bytes;
	for await (const chunk of stream) {
		remaining -= chunk.length;
		if (remaining < 0) {
			invalid();
		}

		buffer = Buffer.concat([buffer, chunk]);
		let index = buffer.indexOf(10);
		while (index !== -1) {
			if (index > config.max_line_bytes) {
				invalid();
			}

			yield JSON.parse(buffer.subarray(0, index).toString());
			buffer = buffer.subarray(index + 1);
			index = buffer.indexOf(10);
		}

		if (buffer.length > config.max_line_bytes) {
			invalid();
		}
	}

	invalid();
}

async function buildArgs(request: AgentRequest, config: AgentConfig, program: string, env: NodeJS.ProcessEnv, signal: AbortSignal): Promise<string[]> {
	if (request.agent === "codex") {
		const storage = config.auth_mode === "api_key" ? 'cli_auth_credentials_store = "file"\n' : "";
		const features = "[analytics]\nenabled = false\n[features]\napps = false\nplugins = false\ntool_suggest = false\nimage_generation = ";
		await writeFile(join(env.HOME!, "config.toml"), storage + features + String(request.executionMode === "ephemeral_image") + "\n");
		return ["app-server"];
	}

	const help = await readProbe(program, ["--help"], env, signal);
	for (const option of ["--tools", "--no-session-persistence", "--strict-mcp-config", "--permission-mode"]) {
		if (!help.split(/\s+/).includes(option)) {
			throw createError("SDK_UNSUPPORTED_FEATURE", "CLI 未声明受限执行参数");
		}
	}

	const args = ["--print", "--verbose", "--input-format", "stream-json", "--output-format", "stream-json", "--no-session-persistence", "--tools", "", "--strict-mcp-config", "--mcp-config", '{"mcpServers":{}}', "--setting-sources", "", "--disable-slash-commands", "--permission-mode", "dontAsk"];
	if (request.model) {
		args.push("--model", request.model);
	}

	if (request.reasoning?.fast != null) {
		args.push("--settings", JSON.stringify({ fastMode: request.reasoning.fast }));
	}

	if (request.reasoning?.effort) {
		args.push("--effort", request.reasoning.effort);
	}

	return args;
}

export async function* executeRestricted(request: AgentRequest, config: AgentConfig, source: NodeJS.ProcessEnv, factory: AgentEventFactory, cancel: AbortSignal): AsyncGenerator<AgentEvent> {
	const seconds = request.timeoutSeconds ?? config.timeout_seconds;
	if (!(seconds > 0) || !Number.isFinite(seconds)) {
		throw createError("CONFIG_INVALID", "超时时间无效");
	}

	const signal = AbortSignal.any([cancel, AbortSignal.timeout(Math.min(2147483647, Math.ceil(seconds * 1000)))]);
	const home = await realpath(await mkdtemp(join(tmpdir(), "common-llm-")));
	const execution = factory.execution;
	const quota = new QuotaWatch(request.agent, () => true);
	const isClaude = request.agent === "claude_code";
	let claudeError = "";
	let claudeStatus: number | null = null;
	const failure = (packet: Packet): ErrorInfo => {
		const detail = isRecord(packet.error) ? packet.error : packet;
		const raw = detail.codexErrorInfo ?? detail.code ?? detail.error ?? (detail !== packet && isClaude ? detail.type : "");
		let code = String(isRecord(raw) ? Object.keys(raw)[0] : raw ?? "");
		const model = request.model ?? "";
		const snapshot = quota.snapshot;
		const availability = getAvailability(snapshot, model);
		const message = String(detail.message || String(packet.errors || "") || packet.result || "");
		let status: number | null = null;
		if (isClaude) {
			status = readClaudeStatus(packet) ?? claudeStatus;
			code = parseClaudeError(code, message, claudeError);
		}

		let category: ErrorCategory = "PROVIDER_ERROR";
		let description = "CLI 明确返回任务失败";
		let hasWindow = false;
		if (authCodes.has(code) || code === "401" || status === 401 || isLoginError(message)) {
			category = "AUTH_FAILED";
			description = "CLI 登录失效或 API 密钥无效";
		} else if (billingCodes.has(code) || status === 402) {
			category = "QUOTA_EXCEEDED";
			description = "CLI 账户余额不足或账单受限";
		} else if (quotaCodes.has(code)) {
			category = "QUOTA_EXCEEDED";
			description = "CLI 账户额度或预算耗尽";
		} else if (permissionCodes.has(code) || status === 403) {
			category = "PERMISSION_DENIED";
			description = "CLI 账户无权执行本次请求";
		} else if (code === "model_not_found" || status === 404) {
			category = "MODEL_UNAVAILABLE";
			description = "CLI 请求的模型不可用";
		} else if (availability.status === "blocked" || usageCodes.has(code)) {
			category = "QUOTA_EXCEEDED";
			description = "CLI 使用额度已达上限";
			hasWindow = availability.status === "blocked";
		} else if (rateCodes.has(code) || code === "429" || status === 429) {
			category = "RATE_LIMITED";
			description = "CLI 请求受到限流";
		}

		const info = createError(category, description, {
			provider: request.agent,
			vendorCode: specificCodes.has(code) || rateCodes.has(code) || otherClaudeCodes.has(code) ? code : null,
			statusCode: status,
			retriable: false,
		}).info;
		if (hasWindow) {
			info.availableAt = availability.availableAt ?? undefined;
			for (const window of snapshot.windows) {
				if (window.status === "blocked" && window.resetAt === availability.availableAt && (["account", "model:" + model].includes(window.scope) || model.toLowerCase().split(/[.-]/).includes(window.scope))) {
					info.limit = window.name;
					break;
				}
			}
		}

		return info;
	};
	try {
		const task = buildTurn(request, config);
		const output = await validateLimits(request, config);
		const env = buildIsolatedEnvironment(home);
		const program = await verifyProgram(request.agent, config, env, signal);
		if (request.scope === "current_account") {
			const status = await checkIdentity(request.agent, config, program, env, source, signal);
			if (status.status !== "authenticated") {
				throw createError("AUTH_FAILED", "指定 CLI 没有可用的本机登录");
			}
		} else {
			env.CLAUDE_CONFIG_DIR = home;
			if (isClaude && config.auth_mode === "api_key" && config.api_key) {
				env.ANTHROPIC_API_KEY = config.api_key;
			}
		}

		const args = await buildArgs(request, config, program, env, signal);
		execution.requestedServiceTier = resolveTier(request.reasoning, request.modelInfo, request.agent, request.agent);
		if (isClaude && request.reasoning?.fast != null) {
			execution.requestedServiceTier = request.reasoning.fast ? "fast" : "standard";
		}

		signal.throwIfAborted();
		const child = spawn(program, args, {
			cwd: home,
			env,
			stdio: ["pipe", "pipe", "ignore"],
		});
		const abort = (): void => {
			child.stdout.destroy();
			child.stdin.destroy();
			child.kill("SIGKILL");
		};
		signal.addEventListener("abort", abort, { once: true });
		const closed = new Promise<void>((resolve) => child.once("close", () => resolve()));
		child.on("error", abort);
		child.stdin.on("error", abort);
		try {
			const packets = readPackets(child.stdout, config);
			let isKeyLogin = false;

			const read = async (): Promise<Packet> => {
				const next = await packets.next();
				if (next.done || !next.value || typeof next.value !== "object") {
					invalid();
				}

				if (next.value.method === "remoteControl/status/changed" && readRecord(next.value, "params").status !== "disabled") {
					denied();
				}

				if (isKeyLogin) {
					const params = readRecord(next.value, "params");
					if (next.value.method === "account/login/completed" && (params.success !== true || params.error != null)) {
						throw createError("AUTH_FAILED", "Codex API 密钥登录失败", { provider: request.agent });
					}

					if (next.value.method === "account/updated" && "authMode" in params && params.authMode !== "apikey" && params.authMode !== "apiKey") {
						throw createError("AUTH_FAILED", "Codex 登录方式与指定密钥不一致", { provider: request.agent });
					}
				}

				if (next.value.type === "rate_limit_event" || next.value.method === "account/rateLimits/updated") {
					quota.observe(next.value, request.model ?? "");
				}

				return next.value;
			};

			const send = async (packet: Packet, task = false): Promise<void> => {
				signal.throwIfAborted();
				if (task) {
					execution.dispatch = "unknown";
				}

				await new Promise<void>((resolve, reject) => child.stdin.write(JSON.stringify(packet) + "\n", (error) => error ? reject(error) : resolve()));
				if (task) {
					execution.dispatch = "sent";
				}
			};

			const call = async (id: number, method: string, params: Packet): Promise<Packet> => {
				await send({ id, method, params }, method === "turn/start");
				while (true) {
					const reply = await read();
					if (reply.method && reply.id != null) {
						denied();
					}

					if ("id" in reply) {
						// 受限调用串行等待单个回复，其他编号可能是重复或错配的回执。
						if (reply.id !== id) {
							invalid();
						}

						if (method === "account/login/start" && isRecord(reply.error)) {
							const info = failure(reply);
							if (info.category === "PROVIDER_ERROR") {
								throw createError("AUTH_FAILED", "Codex 未接受 API 密钥登录", { provider: request.agent });
							}

							throw new CommonLlmError(info);
						}

						if (method === "turn/start" && isRecord(reply.error)) {
							execution.failureConfirmed = true;
							execution.vendorFinishReason = "error";
							throw new CommonLlmError(failure(reply));
						}

						if (reply.error != null || !isRecord(reply.result)) {
							invalid();
						}

						return readRecord(reply, "result");
					}
				}
			};

			yield factory.started(request.model ?? null, home);
			let text = "";
			let usage: AgentUsage | null = null;
			let artifacts: AgentArtifact[] | undefined;
			let success = false;
			let terminal: Packet = {};
			let calls: ToolCall[] | undefined;
			if (isClaude) {
				await send({
					type: "control_request",
					request_id: "init",
					request: { subtype: "initialize" },
				});

				let reply = await read();
				while (reply.type === "system") {
					validateTools(reply);
					reply = await read();
				}

				validateTools(reply);
				const response = readRecord(reply, "response");
				validateTools(readRecord(response, "response"));
				if (reply.type !== "control_response" || response.request_id !== "init" || response.subtype !== "success") {
					denied();
				}

				await send({
					type: "user",
					session_id: "",
					parent_tool_use_id: null,
					message: {
						role: "user",
						content: request.images?.length ? task.input : request.prompt,
					},
				}, true);

				while (true) {
					const packet = await read();
					validateTools(packet);
					if (packet.type === "control_request") {
						denied();
					}

					if (packet.type === "assistant") {
						// 同一回复的多个内容块可能只有一块携带失败原因。
						claudeError = parseClaudeError(readString(packet, "error") ?? "", "", claudeError);
						claudeStatus = readClaudeStatus(packet) ?? claudeStatus;
						continue;
					}

					if (packet.type === "result") {
						if (packet.usage) {
							const counts = readRecord(packet, "usage");
							recordTier(execution, counts.speed);
							usage = readUsage(counts, true);
							yield factory.usage(usage);
						}

						if (typeof packet.is_error !== "boolean" || (packet.subtype !== "success"
							&& !(packet.is_error && readString(packet, "subtype")?.startsWith("error_")))) {
							invalid();
						}

						execution.vendorFinishReason = readString(packet, "subtype");
						terminal = packet;
						success = !packet.is_error;
						text = readString(packet, "result") ?? "";
						break;
					}
				}
			} else {
				await call(1, "initialize", { clientInfo: { name: "common-llm", version: VERSION } });
				await send({ method: "initialized" });
				if (request.scope === "current_account") {
					const account = await call(2, "account/read", { refreshToken: false });
					if (account.requiresOpenaiAuth && !account.account) {
						throw createError("AUTH_FAILED", "CLI 未登录");
					}
				} else if (config.auth_mode === "api_key") {
					isKeyLogin = true;
					const login = await call(2, "account/login/start", {
						type: "apiKey",
						apiKey: config.api_key,
					});
					if (login.type !== "apiKey") {
						invalid();
					}
				}

				const options: Packet = {
					"features.image_generation": !!output,
					"tools.experimental_request_user_input.enabled": false,
					"tools.update_plan.enabled": false,
					web_search: "disabled",
					mcp_servers: {},
				};
				for (const key of disabled) {
					options["features." + key] = false;
				}

				const start = await call(3, "thread/start", {
					model: request.model,
					ephemeral: true,
					sandbox: "read-only",
					approvalPolicy: "never",
					config: options,
				});
				const thread = readRecord(start, "thread");
				validateConfig(start, options);
				validateConfig(thread, options);
				const threadId = readString(thread, "id");
				const sandbox = readRecord(start, "sandbox");
				if (!threadId || thread.ephemeral !== true || sandbox.type !== "readOnly" || sandbox.networkAccess !== false
					|| (start.approvalPolicy !== "never" && start.approvalPolicy !== "on-request")
					|| (thread.turns != null && (!Array.isArray(thread.turns) || thread.turns.length > 0))) {
					denied();
				}

				const actual = readString(start, "model");
				if (request.model && actual !== request.model && (!request.modelInfo || actual !== request.modelInfo.id)) {
					denied();
				}

				const result = await call(4, "turn/start", {
					threadId,
					input: task.input,
					outputSchema: task.outputSchema,
					serviceTierForTurn: execution.requestedServiceTier,
					effort: request.reasoning?.effort,
				});
				const turnId = readString(readRecord(result, "turn"), "id");
				if (!turnId) {
					invalid();
				}

				let imageId: string | null = null;
				let image: Packet | null = null;
				while (true) {
					const packet = await read();
					const method = readString(packet, "method");
					const event = readRecord(packet, "params");
					if ("id" in packet) {
						denied();
					}

					if (!method || !["turn/completed", "thread/tokenUsage/updated", "item/started", "item/completed"].includes(method)) {
						continue;
					}

					if (event.threadId !== threadId) {
						denied();
					}

					if (method === "turn/completed") {
						const turn = readRecord(event, "turn");
						if (turn.id !== turnId || !turn.status) {
							invalid();
						}

						if (turn.status === "interrupted") {
							execution.vendorFinishReason = "interrupted";
							yield factory.cancelled();
							return;
						}

						if (turn.status !== "failed" && turn.status !== "completed") {
							invalid();
						}

						terminal = turn;
						success = turn.status === "completed";
						execution.vendorFinishReason = readString(turn, "status");
						recordTier(execution, turn.serviceTier);
						if (success && task.outputSchema) {
							({ text, calls } = parseProposals(text, task.names, turnId));
						}

						if (success && output) {
							if (!image) {
								invalid();
							}

							artifacts = [await saveImage(home, output, threadId, turnId, image)];
						}

						break;
					}

					if (event.turnId !== turnId) {
						denied();
					}

					if (method === "thread/tokenUsage/updated") {
						usage = readUsage(readRecord(readRecord(event, "tokenUsage"), "total"), false);
						yield factory.usage(usage);
						continue;
					}

					const block = readRecord(event, "item");
					if (block.type === "agentMessage" && method === "item/completed") {
						text = readString(block, "text") ?? "";
					} else if (block.type === "imageGeneration" && output) {
						const id = readString(block, "id");
						if (image || !id) {
							invalid();
						}

						if (method === "item/started" && !imageId) {
							imageId = id;
						} else if (method === "item/completed" && imageId === id && block.status === "completed") {
							image = block;
						} else {
							invalid();
						}
					} else if (!["agentMessage", "userMessage", "reasoning"].includes(String(block.type))) {
						denied();
					}
				}
			}

			if (!success) {
				execution.failureConfirmed = true;
				yield factory.failed(failure(terminal));
				return;
			}

			const result = factory.buildResult({
				finalText: text,
				status: "completed",
				usage,
				exitCode: null,
				error: null,
			});
			if (calls) {
				result.toolCalls = calls;
			}

			if (artifacts) {
				result.artifacts = artifacts;
			}

			yield factory.completed(result);
		} finally {
			signal.removeEventListener("abort", abort);
			abort();
			await closed;
		}
	} catch (error) {
		if (cancel.aborted) {
			yield factory.cancelled();
		} else if (signal.aborted) {
			yield factory.failed(createError("TIMEOUT", "受限任务超时").info);
		} else if (isCommonLlmError(error)) {
			yield factory.failed(error.info);
		} else {
			yield factory.failed(createError("CLI_PROTOCOL_ERROR", "无法读取受限任务结果").info);
		}
	} finally {
		await rm(home, { recursive: true, force: true });
	}
}
