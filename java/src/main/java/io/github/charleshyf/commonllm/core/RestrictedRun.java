package io.github.charleshyf.commonllm.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.charleshyf.commonllm.CommonLlm;
import io.github.charleshyf.commonllm.config.AgentConfig;
import io.github.charleshyf.commonllm.core.process.AgentRunTracker;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 在独立目录执行单轮 CLI 请求并校验线程、沙箱和本轮图片
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */
public final class RestrictedRun {
	private static final int MAX_IMAGE = 10 * 1024 * 1024;
	private static final Set<String> PERMISSION_CODES = Set.of("oauth_org_not_allowed", "account_on_hold", "verification_required");
	private static final Set<String> OTHER_CLAUDE_CODES = Set.of("overloaded", "invalid_request", "server_error", "max_output_tokens");
	private static final Set<String> AUTH_CODES = Set.of("invalid_api_key", "authentication_error", "authentication_failed", "cloud_credential_error", "unauthorized", "authenticationFailed");
	private static final Set<String> BILLING_CODES = Set.of("insufficient_balance", "credit_balance_exhausted", "billing_error");
	private static final Set<String> QUOTA_CODES = Set.of("insufficient_quota", "organization_spend_limit_exceeded", "organization_usage_limit_exceeded", "project_spend_limit_exceeded", "api_key_spend_limit_exceeded");
	private static final Set<String> USAGE_CODES = Set.of("usageLimitExceeded", "usage_limit_reached");
	private static final Set<String> RATE_CODES = Set.of("rate_limit_exceeded", "rate_limit_error", "rateLimitExceeded", "rate_limit");
	private final AgentConfig config;
	private final QuotaWatch quota;
	private final AgentRequest request;
	private final AgentEventEmitter emitter;
	private final AgentRunTracker tracker;
	private final ExecutionInfo execution;
	private final double seconds;
	private long remaining;
	private volatile Process process;
	private volatile boolean isCancelled;
	private volatile boolean isTimedOut;
	private Thread worker;
	private OutputStream input;
	private InputStream replies;
	private Path output;
	private AgentUsage usage;
	private AgentArtifact artifact;
	private String text = "";
	private boolean isKeyLogin;
	private String claudeError = "";
	private Integer claudeStatus;
	private final ObjectNode task = JsonSupport.newObject();
	private final List<String> names = new ArrayList<>();
	private final List<ToolCall> calls = new ArrayList<>();

	private RestrictedRun(AgentConfig config, AgentRequest request, AgentEventEmitter emitter, AgentRunTracker tracker) {
		this.config = config;
		this.quota = new QuotaWatch(config.getName(), () -> true);
		this.request = request;
		this.emitter = emitter;
		this.tracker = tracker;
		this.execution = emitter.getExecution();
		seconds = request.getTimeoutSeconds() == null ? config.getTimeoutSeconds() : request.getTimeoutSeconds();
		remaining = config.getMaxOutputBytes();
	}

	public static AgentStream start(AgentRequest request, AgentConfig config, Object client, AgentRunTracker tracker, String traceId, String runId) {
		AgentEventBuffer buffer = new AgentEventBuffer(config.getMaxBufferedEvents());
		AgentEventEmitter emitter = new AgentEventEmitter(traceId, runId, config.getName(), buffer);
		RestrictedRun run = new RestrictedRun(config, request, emitter, tracker);
		run.validate(client);
		tracker.acquire();
		run.worker = new Thread(run::execute, "common-llm-cli");
		run.worker.setDaemon(true);
		tracker.register(runId, run::cancel, run::cancel);
		run.worker.start();
		return new BufferedAgentStream(runId, buffer, run::cancel);
	}

	private CommonLlmException invalid() {
		return CommonLlmException.of(ErrorCategory.CLI_PROTOCOL_ERROR, "受限 CLI 响应不完整", config.getName());
	}

	private CommonLlmException denied() {
		return CommonLlmException.of(ErrorCategory.SANDBOX_DENIED, "CLI 未满足受限执行要求", config.getName());
	}

	private void validate(Object client) {
		CommonLlmException conflict = CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "受限模式与请求或配置冲突", config.getName());
		if (!config.getName().equals(request.getAgent()) || request.getPrompt() == null || request.getPrompt().isBlank() || !Double.isFinite(seconds) || seconds <= 0
			|| !("ephemeral".equals(request.getExecutionMode()) || "ephemeral_image".equals(request.getExecutionMode()))
			|| !("isolated".equals(request.getScope()) || "current_account".equals(request.getScope()))
			|| request.getSessionId() != null || request.getWorkingDirectory() != null || request.getPermissionMode() != null
			|| (request.getSandboxMode() != null && !"read-only".equals(request.getSandboxMode()))
			|| (request.getAllowedTools() != null && !request.getAllowedTools().isEmpty()) || (request.getEnvAllowlist() != null && !request.getEnvAllowlist().isEmpty())
			|| !request.getNativeOptions().isEmpty() || !config.getNativeOptions().isEmpty() || !config.getAllowedTools().isEmpty() || !config.getEnvAllowlist().isEmpty()) {
			throw conflict;
		}

		request.validateReasoning(Map.of(), client);
		buildTurn(conflict);
		Reasoning reasoning = request.getReasoning();
		if (reasoning != null) {
			if (Boolean.TRUE.equals(reasoning.getUltracode()) || reasoning.shouldIncludeContent() || reasoning.getBudgetTokens() != null || reasoning.getSummaryMode() != null) {
				throw CommonLlmException.of(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "受限模式仅支持速度和思考档位", config.getName());
			}

			execution.recordRequest(reasoning.resolveTier(config.getName(), request.getModelInfo(), config.getName()));
			if ("claude_code".equals(config.getName()) && reasoning.getFast() != null) {
				execution.recordRequest(reasoning.getFast() ? "fast" : "standard");
			}
		}

		if ("ephemeral_image".equals(request.getExecutionMode())) {
			if (!"codex".equals(config.getName()) || request.getOutputDirectory() == null) {
				throw conflict;
			}

			Path folder = Path.of(request.getOutputDirectory());
			if (!folder.isAbsolute() || !Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
				throw conflict;
			}

			try {
				output = folder.toRealPath();
			} catch (IOException exception) {
				throw conflict;
			}
		} else if (request.getOutputDirectory() != null) {
			throw conflict;
		}
	}

	private void cancel() {
		isCancelled = true;
		stop();
	}

	private void stop() {
		worker.interrupt();
		Process current = process;
		if (current != null) {
			current.destroyForcibly();
		}
	}

	private void execute() {
		var timer = Executors.newSingleThreadScheduledExecutor();
		timer.schedule(() -> {
			isTimedOut = true;
			stop();
		}, Math.max(1, (long) (seconds * 1000)), TimeUnit.MILLISECONDS);
		ErrorInfo failure = null;
		try (CliSession session = new CliSession(config, seconds)) {
			session.verifyProgram();
			if ("current_account".equals(request.getScope())) {
				if (!"authenticated".equals(session.checkIdentity().status())) {
					throw CommonLlmException.of(ErrorCategory.AUTH_FAILED, "指定 CLI 没有可用的本机登录", config.getName());
				}
			} else {
				session.environment.put("CLAUDE_CONFIG_DIR", session.home.toString());
				if (!session.isCodex && AgentConfig.AUTH_MODE_API_KEY.equals(config.getAuthMode())) {
					session.environment.put("ANTHROPIC_API_KEY", config.getApiKey());
				}
			}

			runProcess(session);
		} catch (CommonLlmException exception) {
			failure = exception.getErrorInfo();
		} catch (IOException | RuntimeException exception) {
			failure = invalid().getErrorInfo();
		} finally {
			timer.shutdownNow();
			tracker.release(emitter.getRunId());
		}

		if (artifact != null && (isCancelled || isTimedOut || failure != null)) {
			try {
				Files.deleteIfExists(Path.of(artifact.path()));
			} catch (IOException exception) {
				failure = denied().getErrorInfo();
			}
		}

		if (isTimedOut) {
			failure = ErrorInfo.builder(ErrorCategory.TIMEOUT, "受限任务超时").provider(config.getName()).build();
		}

		if (isCancelled) {
			emitter.emit(AgentEvent.builder(AgentEventType.CANCELLED));
		} else if (failure != null) {
			emitter.emit(AgentEvent.builder(AgentEventType.FAILED).error(failure));
		} else {
			AgentResult result = new AgentResult(emitter.getRunId(), null, AgentStatus.COMPLETED, text, null, usage, null, null);
			result.withToolCalls(calls);
			if (artifact != null) {
				result.withArtifacts(List.of(artifact));
			}

			emitter.emit(AgentEvent.builder(AgentEventType.COMPLETED).result(result));
		}
	}

	private void runProcess(CliSession session) throws IOException {
		List<String> args = new ArrayList<>();
		if (session.isCodex) {
			String policy = "[analytics]\nenabled = false\n[features]\napps = false\nplugins = false\ntool_suggest = false\nimage_generation = ";
			if (AgentConfig.AUTH_MODE_API_KEY.equals(config.getAuthMode())) {
				policy = "cli_auth_credentials_store = \"file\"\n" + policy;
			}

			Files.writeString(session.home.resolve("config.toml"), policy + (output != null) + "\n");
			args.add("app-server");
		} else {
			List<String> options = Arrays.asList(session.readProbe("--help").split("\\s+"));
			if (!options.containsAll(List.of("--tools", "--no-session-persistence", "--strict-mcp-config", "--permission-mode"))) {
				throw CommonLlmException.of(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "CLI 未声明受限执行参数", config.getName());
			}

			args.addAll(List.of("--print", "--verbose", "--input-format", "stream-json", "--output-format", "stream-json", "--no-session-persistence", "--tools", "",
				"--strict-mcp-config", "--mcp-config", "{\"mcpServers\":{}}", "--setting-sources", "", "--disable-slash-commands", "--permission-mode", "dontAsk"));
			if (request.getModel() != null) {
				args.addAll(List.of("--model", request.getModel()));
			}

			Reasoning reasoning = request.getReasoning();
			if (reasoning != null && reasoning.getFast() != null) {
				args.addAll(List.of("--settings", JsonSupport.toJson(Map.of("fastMode", reasoning.getFast()))));
			}

			if (reasoning != null && reasoning.getEffort() != null) {
				args.addAll(List.of("--effort", reasoning.getEffort().getValue()));
			}
		}

		process = session.buildProcess(args).redirectError(ProcessBuilder.Redirect.DISCARD).start();
		try {
			input = process.getOutputStream();
			replies = new BufferedInputStream(process.getInputStream());
			emitter.emit(AgentEvent.builder(AgentEventType.STARTED).field("model", request.getModel()).field("workingDirectory", session.home.toString()));
			if (session.isCodex) {
				runCodex(session.home);
			} else {
				runClaude();
			}
		} finally {
			process.destroyForcibly().onExit().join();
		}
	}

	private void send(Object packet, boolean isTask) throws IOException {
		byte[] bytes = JsonSupport.mapper().writeValueAsBytes(packet);
		if (isCancelled || isTimedOut) {
			throw invalid();
		}

		if (isTask) {
			execution.recordDispatch("unknown");
		}

		input.write(bytes);
		input.write('\n');
		input.flush();
		if (isTask) {
			execution.recordDispatch("sent");
		}
	}

	private JsonNode read() throws IOException {
		ByteArrayOutputStream buffer = new ByteArrayOutputStream();
		while (--remaining >= 0 && buffer.size() < config.getMaxLineBytes()) {
			int value = replies.read();
			if (value < 0) {
				throw invalid();
			}

			if (value == '\n') {
				JsonNode packet = JsonSupport.mapper().readTree(buffer.toByteArray());
				if ("remoteControl/status/changed".equals(packet.path("method").asText()) && !"disabled".equals(packet.path("params").path("status").asText())) {
					throw denied();
				}

				if (isKeyLogin) {
					JsonNode params = packet.path("params");
					String method = packet.path("method").asText();
					JsonNode success = params.path("success");
					if ("account/login/completed".equals(method) && (!success.isBoolean() || !success.asBoolean() || params.hasNonNull("error"))) {
						throw CommonLlmException.of(ErrorCategory.AUTH_FAILED, "Codex API 密钥登录失败", config.getName());
					}

					if ("account/updated".equals(method) && params.has("authMode") && !Set.of("apikey", "apiKey").contains(params.path("authMode").asText(""))) {
						throw CommonLlmException.of(ErrorCategory.AUTH_FAILED, "Codex 登录方式与指定密钥不一致", config.getName());
					}
				}

				if ("rate_limit_event".equals(packet.path("type").asText()) || "account/rateLimits/updated".equals(packet.path("method").asText())) {
					quota.observe(JsonSupport.toMap(packet), request.getModel() == null ? "" : request.getModel());
				}

				return packet;
			}

			buffer.write(value);
		}

		throw invalid();
	}

	private JsonNode call(int index, String method, Object params) throws IOException {
		send(Map.of("id", index, "method", method, "params", params), "turn/start".equals(method));
		while (true) {
			JsonNode reply = read();
			if (reply.has("method") && reply.has("id")) {
				throw denied();
			}

			if (reply.has("id")) {
				// 受限调用串行等待单个回复，其他编号可能是重复或错配的回执。
				JsonNode id = reply.get("id");
				if (!id.isIntegralNumber() || !id.canConvertToInt() || id.intValue() != index) {
					throw invalid();
				}

				if ("account/login/start".equals(method) && reply.path("error").isObject()) {
					ErrorInfo failure = buildFailure(reply);
					if (failure.getCategory() == ErrorCategory.PROVIDER_ERROR) {
						throw CommonLlmException.of(ErrorCategory.AUTH_FAILED, "Codex 未接受 API 密钥登录", config.getName());
					}

					throw new CommonLlmException(failure);
				}

				if ("turn/start".equals(method) && reply.path("error").isObject()) {
					finish("error", false, reply);
				}

				if (!reply.path("result").isObject() || reply.hasNonNull("error")) {
					throw invalid();
				}

				return reply.get("result");
			}
		}
	}

	private static Integer readClaudeStatus(JsonNode packet) {
		JsonNode status = packet.path("api_error_status");
		if (!status.isIntegralNumber() || !status.canConvertToInt() || status.intValue() < 400 || status.intValue() > 599) {
			return null;
		}

		return status.intValue();
	}

	private static boolean isSpecificError(String code) {
		return AUTH_CODES.contains(code) || BILLING_CODES.contains(code) || QUOTA_CODES.contains(code) || USAGE_CODES.contains(code)
			|| PERMISSION_CODES.contains(code) || "model_not_found".equals(code);
	}

	private static String parseClaudeError(String code, String message, String previous) {
		if (isSpecificError(code)) {
			return code;
		}

		String text = message.toLowerCase(java.util.Locale.ROOT);
		if (Recovery.isLoginError(text) || text.contains("invalid api key") || text.contains("invalid x-api-key")) {
			return "authentication_failed";
		}

		if (text.contains("credit balance is too low") || text.contains("insufficient balance")) {
			return "insufficient_balance";
		}

		if (isSpecificError(previous)) {
			return previous;
		}

		if (text.contains("hit your limit") || text.contains("hit your usage limit") || text.contains("hit your session limit")
			|| text.contains("hit your weekly limit") || text.contains("usage limit reached")) {
			return "usage_limit_reached";
		}

		return RATE_CODES.contains(code) || OTHER_CLAUDE_CODES.contains(code) ? code : previous;
	}

	private ErrorInfo buildFailure(JsonNode packet) {
		JsonNode detail = packet.path("error").isObject() ? packet.get("error") : packet;
		JsonNode raw = detail.path("codexErrorInfo");
		String code = raw.isObject() && raw.size() == 1 ? raw.properties().iterator().next().getKey() :
			raw.asText(detail.path("code").asText(detail.path("error").asText("")));
		String model = request.getModel() == null ? "" : request.getModel();
		var snapshot = quota.snapshot();
		var availability = snapshot.getAvailability(model);
		String message = detail.path("message").asText("");
		if (message.isEmpty()) {
			JsonNode errors = packet.path("errors");
			message = errors.isArray() && !errors.isEmpty() ? errors.toString() : errors.asText("");
		}

		if (message.isEmpty()) {
			message = packet.path("result").asText("");
		}

		Integer status = null;
		if (AgentConfig.AGENT_CLAUDE_CODE.equals(config.getName())) {
			status = readClaudeStatus(packet);
			if (status == null) {
				status = claudeStatus;
			}

			if (detail != packet && code.isEmpty()) {
				code = detail.path("type").asText("");
			}

			code = parseClaudeError(code, message, claudeError);
		}

		ErrorCategory category = ErrorCategory.PROVIDER_ERROR;
		String description = "CLI 明确返回任务失败";
		boolean hasWindow = false;
		if (AUTH_CODES.contains(code) || "401".equals(code) || Integer.valueOf(401).equals(status) || Recovery.isLoginError(message)) {
			category = ErrorCategory.AUTH_FAILED;
			description = "CLI 登录失效或 API 密钥无效";
		} else if (BILLING_CODES.contains(code) || Integer.valueOf(402).equals(status)) {
			category = ErrorCategory.QUOTA_EXCEEDED;
			description = "CLI 账户余额不足或账单受限";
		} else if (QUOTA_CODES.contains(code)) {
			category = ErrorCategory.QUOTA_EXCEEDED;
			description = "CLI 账户额度或预算耗尽";
		} else if (PERMISSION_CODES.contains(code) || Integer.valueOf(403).equals(status)) {
			category = ErrorCategory.PERMISSION_DENIED;
			description = "CLI 账户无权执行本次请求";
		} else if ("model_not_found".equals(code) || Integer.valueOf(404).equals(status)) {
			category = ErrorCategory.MODEL_UNAVAILABLE;
			description = "CLI 请求的模型不可用";
		} else if ("blocked".equals(availability.status()) || USAGE_CODES.contains(code)) {
			category = ErrorCategory.QUOTA_EXCEEDED;
			description = "CLI 使用额度已达上限";
			hasWindow = "blocked".equals(availability.status());
		} else if (RATE_CODES.contains(code) || "429".equals(code) || Integer.valueOf(429).equals(status)) {
			category = ErrorCategory.RATE_LIMITED;
			description = "CLI 请求受到限流";
		}

		var failure = ErrorInfo.builder(category, description).provider(config.getName()).retriable(false).statusCode(status);
		if (isSpecificError(code) || RATE_CODES.contains(code) || OTHER_CLAUDE_CODES.contains(code)) {
			failure.vendorCode(code);
		}

		if (hasWindow) {
			for (var window : snapshot.windows()) {
				if ("blocked".equals(window.status()) && java.util.Objects.equals(window.resetAt(), availability.availableAt())
					&& ("account".equals(window.scope()) || ("model:" + model).equals(window.scope())
						|| Arrays.asList(model.toLowerCase(java.util.Locale.ROOT).split("[.-]")).contains(window.scope()))) {
					failure.limit(window.name(), availability.availableAt());
					break;
				}
			}
		}

		return failure.build();
	}

	private void finish(String reason, boolean success, JsonNode packet) {
		execution.recordTerminal(reason, !success);
		if (!success) {
			throw new CommonLlmException(buildFailure(packet));
		}
	}

	private void validateTools(JsonNode packet) {
		for (String key : List.of("tools", "dynamicTools", "mcp_servers")) {
			JsonNode entries = packet.path(key);
			if (!entries.isMissingNode() && !entries.isNull() && (!entries.isArray() || !entries.isEmpty())) {
				throw denied();
			}
		}
	}

	private void validateConfig(JsonNode packet, ObjectNode options) {
		validateTools(packet);
		JsonNode config = packet.path("config");
		if (config.isMissingNode() || config.isNull()) {
			return;
		}

		if (!config.isObject()) {
			throw denied();
		}

		for (Map.Entry<String, JsonNode> option : options.properties()) {
			String key = option.getKey();
			JsonNode section = config;
			while (true) {
				if (section.has(key) && !option.getValue().equals(section.get(key))) {
					throw denied();
				}

				int index = key.indexOf('.');
				if (index < 0 || !section.has(key.substring(0, index))) {
					break;
				}

				section = section.get(key.substring(0, index));
				if (!section.isObject()) {
					throw denied();
				}

				key = key.substring(index + 1);
			}
		}
	}

	private void runClaude() throws IOException {
		send(Map.of("type", "control_request", "request_id", "init", "request", Map.of("subtype", "initialize")), false);
		JsonNode packet = read();
		while ("system".equals(packet.path("type").asText())) {
			validateTools(packet);
			packet = read();
		}

		validateTools(packet);
		JsonNode response = packet.path("response");
		validateTools(response.path("response"));
		if (!"control_response".equals(packet.path("type").asText()) || !"init".equals(response.path("request_id").asText()) || !"success".equals(response.path("subtype").asText())) {
			throw denied();
		}

		ObjectNode message = JsonSupport.newObject();
		message.put("type", "user");
		message.put("session_id", "");
		message.putNull("parent_tool_use_id");
		ObjectNode user = message.putObject("message").put("role", "user");
		if (request.getImages().isEmpty()) {
			user.put("content", request.getPrompt());
		} else {
			user.set("content", task.get("input"));
		}

		send(message, true);
		while (true) {
			JsonNode reply = read();
			String type = reply.path("type").asText();
			validateTools(reply);
			if ("control_request".equals(type)) {
				throw denied();
			}

			if ("assistant".equals(type)) {
				// 同一回复的多个内容块可能只有一块携带失败原因。
				claudeError = parseClaudeError(reply.path("error").asText(""), "", claudeError);
				Integer status = readClaudeStatus(reply);
				if (status != null) {
					claudeStatus = status;
				}

				continue;
			}

			if ("result".equals(type)) {
				JsonNode row = reply.path("usage");
				if (row.isObject()) {
					Long inputs = JsonSupport.longOrNull(row, "input_tokens");
					Long cached = JsonSupport.longOrNull(row, "cache_read_input_tokens");
					Long written = JsonSupport.longOrNull(row, "cache_creation_input_tokens");
					Long outputs = JsonSupport.longOrNull(row, "output_tokens");
					if (inputs != null) {
						inputs += (cached == null ? 0 : cached) + (written == null ? 0 : written);
					}

					Long total = inputs != null && outputs != null ? inputs + outputs : null;
					usage = new AgentUsage(inputs, outputs, cached, null, total, null, null, written);
					execution.recordTier(JsonSupport.textOrNull(row, "speed"));
					emitter.emit(AgentEvent.builder(AgentEventType.USAGE).usage(usage));
				}

				String reason = reply.path("subtype").asText();
				JsonNode failed = reply.path("is_error");
				if (!failed.isBoolean() || (!"success".equals(reason) && !(failed.asBoolean() && reason.startsWith("error_")))) {
					throw invalid();
				}

				finish(reason, !failed.asBoolean(), reply);
				text = reply.path("result").asText("");
				return;
			}
		}
	}

	private void buildTurn(CommonLlmException conflict) {
		Map<String, Boolean> flags = request.getModelInfo() == null ? Map.of() : request.getModelInfo().capabilities();
		boolean isClaude = AgentConfig.AGENT_CLAUDE_CODE.equals(request.getAgent());
		boolean canReadImages = isClaude ? !Boolean.FALSE.equals(flags.get("vision")) : Boolean.TRUE.equals(flags.get("vision"));
		if ((!request.getTools().isEmpty() || !request.getImages().isEmpty()) && !"ephemeral".equals(request.getExecutionMode())
			|| (!request.getTools().isEmpty() && (isClaude || Boolean.FALSE.equals(flags.get("tools"))))
			|| (!request.getImages().isEmpty() && !canReadImages)) {
			throw CommonLlmException.of(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "当前模式或模型未开放所选能力", config.getName());
		}

		if (config.getMaxInputImages() > 0 && request.getImages().size() > config.getMaxInputImages()) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "输入图片最多 " + config.getMaxInputImages() + " 张", config.getName());
		}

		var inputs = task.putArray("input");
		var prompt = inputs.addObject().put("type", "text").put("text", request.getPrompt());
		if (!isClaude) {
			prompt.putArray("text_elements");
		}

		long remainingBytes = config.getMaxInputImageBytes();
		for (ContentPart image : request.getImages()) {
			String encoded = image.getBase64();
			String mime = image.getMimeType();
			boolean isSupported = "image/png".equals(mime) || "image/jpeg".equals(mime) || (isClaude && "image/webp".equals(mime));
			if (image.getType() != ContentPartType.IMAGE || image.getUrl() != null || !isSupported || encoded == null || encoded.isEmpty()) {
				throw conflict;
			}

			// 每组 Base64 对应 3 字节，末组最多含两个填充符，解码后再核对实际字节数。
			long minBytes = encoded.length() / 4 * 3L - 2;
			if (encoded.length() % 4 != 0 || minBytes > remainingBytes) {
				throw conflict;
			}

			try {
				byte[] bytes = Base64.getDecoder().decode(encoded);
				remainingBytes -= bytes.length;
				if (remainingBytes < 0 || !Base64.getEncoder().encodeToString(bytes).equals(encoded)) {
					throw conflict;
				}
			} catch (IllegalArgumentException malformed) {
				throw conflict;
			}

			var block = inputs.addObject().put("type", "image");
			if (isClaude) {
				block.putObject("source").put("type", "base64").put("media_type", mime).put("data", encoded);
			} else {
				block.put("url", "data:" + mime + ";base64," + encoded);
			}
		}

		if (request.getTools().isEmpty()) {
			return;
		}

		for (ToolDefinition tool : request.getTools()) {
			if (tool.getName() == null || tool.getName().isBlank() || names.contains(tool.getName()) || !"object".equals(tool.getParameters().get("type")) || tool.getCacheControl() != null) {
				throw conflict;
			}

			names.add(tool.getName());
		}

		ObjectNode schema = task.putObject("outputSchema").put("type", "object").put("additionalProperties", false);
		schema.putArray("required").add("text").add("proposals");
		ObjectNode fields = schema.putObject("properties");
		fields.putObject("text").put("type", "string");
		ObjectNode proposals = fields.putObject("proposals").put("type", "array");
		proposals.put("description", "仅提议调用，直接回答时返回空数组。可选工具 " + JsonSupport.toTree(request.getTools()));
		ObjectNode proposal = proposals.putObject("items").put("type", "object").put("additionalProperties", false);
		proposal.putArray("required").add("name").add("arguments");
		ObjectNode properties = proposal.putObject("properties");
		properties.putObject("name").put("type", "string").set("enum", JsonSupport.toTree(names));
		properties.putObject("arguments").put("type", "string").put("description", "符合工具参数定义的 JSON 对象字符串");
	}

	private void parseProposals(String turnId) throws IOException {
		if (!ToolCall.isValidArguments(text)) {
			throw invalid();
		}

		JsonNode reply = JsonSupport.mapper().readTree(text);
		JsonNode proposals = reply.path("proposals");
		if (reply.size() != 2 || !reply.path("text").isTextual() || !proposals.isArray() || proposals.size() > 1024) {
			throw invalid();
		}

		for (JsonNode proposal : proposals) {
			String name = proposal.path("name").textValue();
			String arguments = proposal.path("arguments").textValue();
			if (proposal.size() != 2 || !names.contains(name) || !ToolCall.isValidArguments(arguments)) {
				throw invalid();
			}

			calls.add(new ToolCall(turnId + "-" + calls.size(), name, arguments, "local"));
		}

		text = reply.path("text").asText();
	}

	private void runCodex(Path home) throws IOException {
		call(1, "initialize", Map.of("clientInfo", Map.of("name", "common-llm", "version", CommonLlm.VERSION)));
		send(Map.of("method", "initialized"), false);
		if ("current_account".equals(request.getScope())) {
			JsonNode account = call(2, "account/read", Map.of("refreshToken", false));
			if (account.path("requiresOpenaiAuth").asBoolean() && !account.hasNonNull("account")) {
				throw CommonLlmException.of(ErrorCategory.AUTH_FAILED, "CLI 未登录", config.getName());
			}
		} else if (AgentConfig.AUTH_MODE_API_KEY.equals(config.getAuthMode())) {
			isKeyLogin = true;
			JsonNode login = call(2, "account/login/start", Map.of(
				"type", "apiKey",
				"apiKey", config.getApiKey()
			));
			if (!"apiKey".equals(login.path("type").asText())) {
				throw invalid();
			}
		}

		ObjectNode params = JsonSupport.newObject();
		params.put("model", request.getModel());
		params.put("ephemeral", true);
		params.put("sandbox", "read-only");
		params.put("approvalPolicy", "never");
		ObjectNode options = params.putObject("config");
		options.put("features.image_generation", output != null);
		options.put("tools.experimental_request_user_input.enabled", false);
		options.put("tools.update_plan.enabled", false);
		options.put("web_search", "disabled");
		options.putObject("mcp_servers");
		for (String key : List.of("shell_tool", "unified_exec", "goals", "multi_agent", "multi_agent_v2", "view_image", "apps", "plugins", "tool_suggest", "apply_patch_freeform", "js_repl", "web_search_request", "request_rule", "memories")) {
			options.put("features." + key, false);
		}

		JsonNode start = call(3, "thread/start", params);
		JsonNode thread = start.path("thread");
		JsonNode sandbox = start.path("sandbox");
		String threadId = thread.path("id").asText("");
		if (threadId.isBlank() || !JsonSupport.isTrue(thread, "ephemeral") || !"readOnly".equals(sandbox.path("type").asText())
			|| !sandbox.path("networkAccess").isBoolean() || sandbox.path("networkAccess").asBoolean()
			|| !List.of("never", "on-request").contains(start.path("approvalPolicy").asText())) {
			throw denied();
		}

		validateConfig(start, options);
		validateConfig(thread, options);
		JsonNode turns = thread.path("turns");
		if (!turns.isMissingNode() && !turns.isNull() && (!turns.isArray() || !turns.isEmpty())) {
			throw denied();
		}

		String actual = JsonSupport.textOrNull(start, "model");
		if (request.getModel() != null && !request.getModel().equals(actual) && (request.getModelInfo() == null || !request.getModelInfo().id().equals(actual))) {
			throw denied();
		}

		task.put("threadId", threadId);
		if (execution.getRequestedServiceTier() != null) {
			task.put("serviceTierForTurn", execution.getRequestedServiceTier());
		}

		if (request.getReasoning() != null && request.getReasoning().getEffort() != null) {
			task.put("effort", request.getReasoning().getEffort().getValue());
		}

		String turnId = call(4, "turn/start", task).path("turn").path("id").asText("");
		if (turnId.isBlank()) {
			throw invalid();
		}

		readTurn(home, threadId, turnId);
	}

	private void readTurn(Path home, String threadId, String turnId) throws IOException {
		String imageId = null;
		JsonNode image = null;
		while (true) {
			JsonNode packet = read();
			String method = packet.path("method").asText("");
			JsonNode event = packet.path("params");
			if (packet.has("id")) {
				throw denied();
			}

			if (!List.of("turn/completed", "thread/tokenUsage/updated", "item/started", "item/completed").contains(method)) {
				continue;
			}

			if (!threadId.equals(event.path("threadId").asText())) {
				throw denied();
			}

			if ("turn/completed".equals(method)) {
				JsonNode turn = event.path("turn");
				if (!turnId.equals(turn.path("id").asText()) || !turn.hasNonNull("status")) {
					throw invalid();
				}

				String status = turn.path("status").asText();
				if ("interrupted".equals(status)) {
					execution.recordTerminal(status, null);
					isCancelled = true;
					return;
				}

				if (!"completed".equals(status) && !"failed".equals(status)) {
					throw invalid();
				}

				execution.recordTier(JsonSupport.textOrNull(turn, "serviceTier"));
				if ("completed".equals(status) && !names.isEmpty()) {
					parseProposals(turnId);
				}

				if ("completed".equals(status) && output != null) {
					if (image == null) {
						throw invalid();
					}

					saveImage(home, threadId, turnId, imageId, image);
				}

				finish(status, "completed".equals(status), turn);
				return;
			}

			if (!turnId.equals(event.path("turnId").asText())) {
				throw denied();
			}

			if ("thread/tokenUsage/updated".equals(method)) {
				JsonNode counts = event.path("tokenUsage").path("total");
				usage = new AgentUsage(JsonSupport.longOrNull(counts, "inputTokens"), JsonSupport.longOrNull(counts, "outputTokens"),
					JsonSupport.longOrNull(counts, "cachedInputTokens"), JsonSupport.longOrNull(counts, "reasoningOutputTokens"), JsonSupport.longOrNull(counts, "totalTokens"), null, null);
				emitter.emit(AgentEvent.builder(AgentEventType.USAGE).usage(usage));
				continue;
			}

			JsonNode block = event.path("item");
			String type = block.path("type").asText();
			if ("agentMessage".equals(type) && "item/completed".equals(method)) {
				text = block.path("text").asText("");
			} else if ("imageGeneration".equals(type) && output != null) {
				String id = block.path("id").asText("");
				if (id.isBlank() || image != null) {
					throw invalid();
				}

				if ("item/started".equals(method) && imageId == null) {
					imageId = id;
				} else if ("item/completed".equals(method) && id.equals(imageId) && "completed".equals(block.path("status").asText())) {
					image = block;
				} else {
					throw invalid();
				}
			} else if (!List.of("agentMessage", "userMessage", "reasoning").contains(type)) {
				throw denied();
			}
		}
	}

	private void saveImage(Path home, String threadId, String turnId, String imageId, JsonNode image) throws IOException {
		Path source = Path.of(image.path("savedPath").asText(""));
		Path folder = home.resolve("generated_images").resolve(threadId);
		if (!threadId.matches("[\\w-]+") || !folder.equals(source.getParent()) || !source.toString().endsWith(".png") || !folder.toRealPath().equals(folder) || !output.toRealPath().equals(output)) {
			throw denied();
		}

		BasicFileAttributes info = Files.readAttributes(source, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
		if (!info.isRegularFile() || info.size() <= 8 || info.size() > MAX_IMAGE || !Integer.valueOf(1).equals(Files.getAttribute(source, "unix:nlink", LinkOption.NOFOLLOW_LINKS))) {
			throw denied();
		}

		byte[] content;
		try (InputStream file = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)) {
			content = file.readNBytes(MAX_IMAGE + 1);
		}

		if (content.length != info.size() || !Arrays.equals(Arrays.copyOf(content, 8), "\u0089PNG\r\n\u001a\n".getBytes(StandardCharsets.ISO_8859_1))) {
			throw denied();
		}

		Path target = Files.createTempFile(output, "common-llm-", ".png");
		try {
			Files.write(target, content, LinkOption.NOFOLLOW_LINKS);
			artifact = new AgentArtifact(threadId, turnId, imageId, "image/png", target.toString());
		} catch (IOException exception) {
			Files.deleteIfExists(target);
			throw exception;
		}
	}
}
