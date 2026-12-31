package io.github.charleshyf.commonllm.agents.codex;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.charleshyf.commonllm.config.AgentConfig;
import io.github.charleshyf.commonllm.core.CatalogPages;
import io.github.charleshyf.commonllm.core.CommonLlmException;
import io.github.charleshyf.commonllm.core.ErrorCategory;
import io.github.charleshyf.commonllm.core.ErrorInfo;
import io.github.charleshyf.commonllm.core.JsonSupport;
import io.github.charleshyf.commonllm.core.CatalogOptions;
import io.github.charleshyf.commonllm.core.ModelCatalog;
import io.github.charleshyf.commonllm.core.process.ExecutableResolver;
import io.github.charleshyf.commonllm.core.process.ManagedProcess;
import io.github.charleshyf.commonllm.core.process.ProcessLimits;
import io.github.charleshyf.commonllm.core.process.ProcessOutputHandler;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * 使用临时 App Server 查询 Codex 目录和账号额度
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */
public final class CodexProbe implements ProcessOutputHandler {
	private static final String AGENT = "codex";
	private final long deadline;
	private volatile int requestId;
	private volatile CompletableFuture<JsonNode> reply = new CompletableFuture<>();
	private ManagedProcess process;

	private CodexProbe(double seconds) {
		deadline = System.nanoTime() + (long) (Math.min(seconds, 15) * 1e9);
	}

	public static ModelCatalog listModels(AgentConfig config, Map<String, String> environment, String scope) {
		return listModels(config, environment, scope, new CatalogOptions());
	}

	public static ModelCatalog listModels(AgentConfig config, Map<String, String> environment, String scope, CatalogOptions options) {
		return query(config, environment, scope, options, probe -> CatalogPages.read(AGENT, AGENT, scope, null, options, cursor -> {
			var params = JsonSupport.newObject().put("includeHidden", options.includeHidden());
			if (options.limit() != null) {
				params.put("limit", options.limit());
			}

			if (cursor != null) {
				params.put("cursor", cursor);
			}

			return probe.call("model/list", params);
		}));
	}

	public static JsonNode readLimits(AgentConfig config, Map<String, String> environment) {
		return query(config, environment, "current_account", new CatalogOptions(), probe -> probe.call("account/rateLimits/read", JsonSupport.newObject()));
	}

	private static <T> T query(AgentConfig config, Map<String, String> environment, String scope, CatalogOptions options, Function<CodexProbe, T> query) {
		Path executable = ExecutableResolver.resolve(config.getExecutablePath(), environment.get("PATH"), AGENT);
		ProcessLimits limits = new ProcessLimits(config.getMaxOutputBytes(), config.getMaxLineBytes(), config.getMaxStderrBytes(), Duration.ofMillis((long) (config.getKillGraceSeconds() * 1000)));
		CodexProbe probe = new CodexProbe(options.timeout(config.getTimeoutSeconds()));

		try {
			Path directory = Files.createTempDirectory("common-llm-");

			try {
				Map<String, String> child = new HashMap<>();
				child.put("PATH", environment.getOrDefault("PATH", ""));

				if ("current_account".equals(scope)) {
					for (String key : List.of("HOME", "USER", "CODEX_HOME")) {
						if (environment.get(key) != null) {
							child.put(key, environment.get(key));
						}
					}

					if (config.getHomeDirectory() != null && !config.getHomeDirectory().isBlank()) {
						child.put("CODEX_HOME", config.getHomeDirectory());
					}
				} else {
					child.put("HOME", directory.toString());
					child.put("CODEX_HOME", directory.toString());
				}

				probe.process = ManagedProcess.start(List.of(executable.toString(), "app-server", "--listen", "stdio://"), directory, child, limits, probe, AGENT);
				var params = JsonSupport.newObject();
				params.putObject("clientInfo").put("name", CodexRun.CLIENT_NAME).put("version", CodexRun.CLIENT_VERSION);
				params.putObject("capabilities").put("experimentalApi", true);
				probe.call("initialize", params);
				probe.process.writeLine("{\"method\":\"initialized\"}");
				return query.apply(probe);
			} finally {
				if (probe.process != null) {
					probe.process.terminate();
				}

				deleteDirectory(directory);
			}
		} catch (IOException exception) {
			throw CommonLlmException.of(ErrorCategory.CLI_PROCESS_FAILED, "无法创建或清理查询临时目录", AGENT);
		}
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

	private JsonNode call(String method, JsonNode params) {
		var message = JsonSupport.newObject().put("method", method).put("id", ++requestId);
		message.set("params", params);
		reply = new CompletableFuture<>();

		if (!process.writeLine(JsonSupport.toJson(message))) {
			throw CommonLlmException.of(ErrorCategory.CLI_PROCESS_FAILED, "Codex 控制请求发送失败", AGENT);
		}

		try {
			return reply.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			throw CommonLlmException.of(ErrorCategory.CANCELLED, "Codex 控制请求已取消", AGENT);
		} catch (TimeoutException exception) {
			throw CommonLlmException.of(ErrorCategory.TIMEOUT, "Codex 控制请求超时", AGENT);
		} catch (ExecutionException exception) {
			throw CommonLlmException.of(ErrorCategory.CLI_PROTOCOL_ERROR, "Codex 控制请求未返回有效响应", AGENT);
		}
	}

	@Override
	public void onLine(String line) {
		try {
			var message = JsonSupport.parseTree(line);

			if (message == null || message.has("method") || message.path("id").asInt() != requestId) {
				return;
			}

			if (!message.path("result").isObject() || message.hasNonNull("error")) {
				reply.completeExceptionally(new IOException());
				return;
			}

			reply.complete(message.path("result"));
		} catch (IOException exception) {
			reply.completeExceptionally(exception);
		}
	}

	@Override
	public void onOutputViolation(ErrorInfo error) {
		reply.completeExceptionally(new CommonLlmException(error));
	}

	@Override
	public void onExit(int code, String stderrTail) {
		reply.completeExceptionally(new IOException());
	}
}
