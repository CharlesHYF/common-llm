package io.github.charleshyf.commonllm.agents.claudecode;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import io.github.charleshyf.commonllm.config.AgentConfig;
import io.github.charleshyf.commonllm.core.CommonLlmException;
import io.github.charleshyf.commonllm.core.ErrorCategory;
import io.github.charleshyf.commonllm.core.ErrorInfo;
import io.github.charleshyf.commonllm.core.JsonSupport;
import io.github.charleshyf.commonllm.core.CatalogOptions;
import io.github.charleshyf.commonllm.core.ModelCatalog;
import io.github.charleshyf.commonllm.core.CatalogPages;
import io.github.charleshyf.commonllm.core.ModelInfo;
import io.github.charleshyf.commonllm.core.process.CommandRunner;
import io.github.charleshyf.commonllm.core.process.ExecutableResolver;
import io.github.charleshyf.commonllm.core.process.ManagedProcess;
import io.github.charleshyf.commonllm.core.process.ProcessLimits;
import io.github.charleshyf.commonllm.core.process.ProcessOutputHandler;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 通过 Claude Code 控制请求读取模型目录与应用中的设置
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */
public final class ClaudeModelCatalog implements ProcessOutputHandler {
	private static final String AGENT = AgentConfig.AGENT_CLAUDE_CODE;
	private static final List<String> REQUESTS = List.of("list_models", "get_settings", "initialize");
	private static final Pattern MODEL_ID = Pattern.compile("claude-([a-z]+)-([0-9]+)(?:-([0-9]{1,3}))?(?:-[0-9]{8})?(\\[.+])?");
	private final CountDownLatch finished = new CountDownLatch(1);
	private final Map<String, JsonNode> replies = new HashMap<>();
	private int exitCode;
	private boolean isLegacy;
	private ErrorInfo failure;

	private ClaudeModelCatalog() {
	}

	public static ModelCatalog listModels(AgentConfig config, Map<String, String> environment, String scope) {
		return listModels(config, environment, scope, new CatalogOptions());
	}

	public static ModelCatalog listModels(AgentConfig config, Map<String, String> environment, String scope, CatalogOptions options) {
		Path executable = ExecutableResolver.resolve(config.getExecutablePath(), environment.get("PATH"), AGENT);
		List<String> command = List.of(
			executable.toString(), "-p", "--verbose", "--no-session-persistence", "--strict-mcp-config",
			"--input-format", "stream-json", "--output-format", "stream-json",
			"--setting-sources", "user", "--settings", "{\"disableAllHooks\":true}"
		);
		ProcessLimits limits = new ProcessLimits(config.getMaxOutputBytes(), config.getMaxLineBytes(), config.getMaxStderrBytes(), Duration.ofMillis((long) (config.getKillGraceSeconds() * 1000)));
		ClaudeModelCatalog probe = new ClaudeModelCatalog();

		try {
			Path directory = Files.createTempDirectory("common-llm-");

			try {
				Map<String, String> child = new HashMap<>();
				child.put("PATH", environment.getOrDefault("PATH", ""));

				if (!"current_account".equals(scope)) {
					child.put("HOME", directory.toString());
					child.put("CLAUDE_CONFIG_DIR", directory.toString());
				} else {
					for (String key : List.of("HOME", "USER", "CLAUDE_CONFIG_DIR")) {
						if (environment.get(key) != null) {
							child.put(key, environment.get(key));
						}
					}
				}

				ManagedProcess process = ManagedProcess.start(command, directory, child, limits, probe, AGENT);
				try {
					return probe.queryModels(process, scope, options.timeout(config.getTimeoutSeconds()));
				} catch (CommonLlmException failure) {
					if (!probe.isLegacy || probe.replies.containsKey("list_models") || failure.getCategory() != ErrorCategory.CLI_PROTOCOL_ERROR) {
						throw failure;
					}

					JsonNode settings = probe.replies.get("get_settings");
					String configured = settings == null ? null : text(settings.path("applied"), "model");

					if (configured != null && !"default".equals(configured)) {
						ModelInfo model = new ModelInfo(configured, configured, null, List.of(), false, null, null, null);
						return new ModelCatalog(AGENT, "cli", "get_settings", scope, "partial", List.of(model), configured, null, null, null, List.of("configured_only"));
					}

					return help(executable, directory, child, scope, failure);
				}
			} finally {
				deleteDirectory(directory);
			}
		} catch (IOException exception) {
			throw CommonLlmException.of(ErrorCategory.CLI_PROCESS_FAILED, "无法创建或清理模型查询临时目录", AGENT);
		}
	}

	private static ModelCatalog help(Path executable, Path directory, Map<String, String> child, String scope, CommonLlmException failure) {
		var output = CommandRunner.run(List.of(executable.toString(), "-p", "--help"), directory, child, Duration.ofSeconds(3), AGENT);
		Map<String, ModelInfo> models = new LinkedHashMap<>();
		Pattern pattern = Pattern.compile("['\"]([a-zA-Z0-9_.:-]+)['\"]");

		for (String line : output.getStdout().split("\\n")) {
			if (!line.trim().startsWith("--model ")) {
				continue;
			}

			Matcher match = pattern.matcher(line);

			while (match.find()) {
				String id = match.group(1);
				models.putIfAbsent(id, new ModelInfo(id, id, null, List.of(), false, null, null, null));
			}
		}

		if (models.isEmpty() || output.getExitCode() != 0) {
			throw failure;
		}

		return new ModelCatalog(AGENT, "cli", "help", scope, "partial", new ArrayList<>(models.values()), null, null, null, null, List.of("examples_only"));
	}

	private static void deleteDirectory(Path path) throws IOException {
		if (Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
			try (var paths = Files.newDirectoryStream(path)) {
				for (Path child : paths) {
					deleteDirectory(child);
				}
			}
		}

		Files.deleteIfExists(path);
	}

	private ModelCatalog queryModels(ManagedProcess process, String scope, double timeout) {
		StringBuilder input = new StringBuilder();

		for (String name : REQUESTS) {
			input.append("{\"type\":\"control_request\",\"request_id\":\"").append(name)
				.append("\",\"request\":{\"subtype\":\"").append(name).append("\"}}\n");
		}

		try {
			process.writeAndCloseStdin(input.toString());

			if (!finished.await((long) (Math.min(timeout, 15) * 1000), TimeUnit.MILLISECONDS)) {
				throw CommonLlmException.of(ErrorCategory.TIMEOUT, "Claude Code 目录查询超时", AGENT);
			}
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			throw CommonLlmException.of(ErrorCategory.CANCELLED, "Claude Code 目录查询已取消", AGENT);
		} finally {
			if (process.isAlive()) {
				process.terminate();
			}
		}

		if (failure != null) {
			throw new CommonLlmException(failure);
		}

		if (exitCode != 0) {
			throw CommonLlmException.of(ErrorCategory.CLI_PROCESS_FAILED, "Claude Code 目录查询失败", AGENT);
		}

		return parseCatalog(scope);
	}

	@Override
	public void onLine(String line) {
		JsonNode event;

		try {
			event = JsonSupport.parseTree(line);
		} catch (JsonProcessingException exception) {
			return;
		}

		if (event == null || !"control_response".equals(text(event, "type"))) {
			return;
		}

		JsonNode reply = event.path("response");
		String name = text(reply, "request_id");

		if ("list_models".equals(name) && "error".equals(text(reply, "subtype"))) {
			String reason = reply.path("error").asText("").toLowerCase(java.util.Locale.ROOT);
			isLegacy = reason.contains("unknown") || reason.contains("unsupported") || reason.contains("not supported");
		}

		if (name != null && REQUESTS.contains(name) && "success".equals(text(reply, "subtype")) && reply.path("response").isObject()) {
			replies.put(name, reply.path("response"));
		}
	}

	@Override
	public void onOutputViolation(ErrorInfo error) {
		failure = error;
	}

	@Override
	public void onExit(int code, String stderrTail) {
		exitCode = code;
		finished.countDown();
	}

	private ModelCatalog parseCatalog(String scope) {
		JsonNode listing = replies.get("list_models");

		if (listing == null || !listing.path("models").isArray()) {
			throw protocolError();
		}

		JsonNode settings = replies.get("get_settings");
		JsonNode applied = settings == null ? null : settings.path("applied");
		boolean isComplete = applied != null && applied.isObject() && replies.containsKey("initialize");
		Map<String, List<JsonNode>> rows = new LinkedHashMap<>();
		Map<String, List<String>> aliases = new HashMap<>();
		String defaultId = null;

		for (JsonNode row : listing.path("models")) {
			String value = text(row, "value");

			if (value == null) {
				isComplete = false;
				continue;
			}

			if (Boolean.TRUE.equals(flag(row, "disabled"))) {
				continue;
			}

			String resolved = text(row, "resolvedModel");

			if ("default".equals(value)) {
				defaultId = resolved;
				continue;
			}

			String id = resolved == null ? value : resolved;

			if (value.contains("[") && value.endsWith("]") && !id.contains("[")) {
				id += value.substring(value.lastIndexOf('['));
			}

			rows.computeIfAbsent(id, key -> new ArrayList<>()).add(row);
			aliases.putIfAbsent(id, new ArrayList<>());

			if (!value.equals(id) && !aliases.get(id).contains(value)) {
				aliases.get(id).add(value);
			}
		}

		if (rows.isEmpty()) {
			throw protocolError();
		}

		List<ModelInfo> models = new ArrayList<>();

		for (var entry : rows.entrySet()) {
			String id = entry.getKey();
			boolean isDefault = id.equals(defaultId) || aliases.get(id).contains(defaultId);
			ModelInfo model = null;
			for (JsonNode row : entry.getValue()) {
				ModelInfo declaration = new ModelInfo(id, displayName(id, text(row, "displayName")), text(row, "description"), aliases.get(id), isDefault,
					readEfforts(row), flag(row, "supportsFastMode"), flag(row, "supportsAutoMode")).withContextWindow(CatalogPages.readContextWindow(row));
				if (model == null) {
					model = declaration;
				} else if (id.equals(text(row, "value"))) {
					model = CatalogPages.mergeClaudeLimits(declaration, model);
				} else {
					model = CatalogPages.mergeClaudeLimits(model, declaration);
				}
			}

			models.add(model);
		}

		return new ModelCatalog(AGENT, "cli", "list_models", scope, isComplete ? "complete" : "partial", models,
			text(applied, "model"), text(applied, "effort"), flag(applied, "ultracode"));
	}

	private static String displayName(String id, String label) {
		Matcher match = MODEL_ID.matcher(id);

		if (!match.matches() || (label != null && !label.equalsIgnoreCase(match.group(1)) && !label.equalsIgnoreCase(id))) {
			return label == null ? id : label;
		}

		String family = match.group(1);
		String minor = match.group(3) == null ? "" : "." + match.group(3);
		String window = match.group(4) == null ? "" : match.group(4);
		return Character.toUpperCase(family.charAt(0)) + family.substring(1) + " " + match.group(2) + minor + window;
	}

	private static List<String> readEfforts(JsonNode row) {
		Boolean supported = flag(row, "supportsEffort");
		JsonNode levels = row.path("supportedEffortLevels");

		if (Boolean.FALSE.equals(supported)) {
			return List.of();
		}

		if (supported == null || !levels.isArray()) {
			return null;
		}

		List<String> efforts = new ArrayList<>();

		for (JsonNode level : levels) {
			if (!level.isTextual() || level.asText().isBlank()) {
				return null;
			}

			String value = level.asText().trim();

			if (!efforts.contains(value)) {
				efforts.add(value);
			}
		}

		return efforts;
	}

	private static String text(JsonNode node, String key) {
		if (node == null || !node.path(key).isTextual()) {
			return null;
		}

		String value = node.path(key).asText().trim();
		return value.isEmpty() ? null : value;
	}

	private static Boolean flag(JsonNode node, String key) {
		if (node == null || !node.path(key).isBoolean()) {
			return null;
		}

		return node.path(key).booleanValue();
	}

	private static CommonLlmException protocolError() {
		return CommonLlmException.of(ErrorCategory.CLI_PROTOCOL_ERROR, "Claude Code 未返回有效的模型目录", AGENT);
	}
}
