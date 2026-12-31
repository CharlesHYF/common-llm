package io.github.charleshyf.commonllm.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.charleshyf.commonllm.config.AgentConfig;
import io.github.charleshyf.commonllm.core.process.CliVersion;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 在独立目录内核验登录来源并限制单轮任务可用的环境
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */
public final class CliSession implements AutoCloseable {
	final Path home;
	final AgentConfig config;
	final Map<String, String> environment = new HashMap<>();
	final boolean isCodex;
	final String provider;
	final long deadline;
	String program;

	CliSession(AgentConfig config, double seconds) throws IOException {
		this.config = config;
		provider = config.getName();
		isCodex = "codex".equals(provider);
		deadline = System.nanoTime() + (long) (seconds * 1e9);
		home = Files.createTempDirectory("common-llm-").toRealPath();
		environment.put("HOME", home.toString());
		environment.put("CODEX_HOME", home.toString());
		environment.put("TMPDIR", home.toString());
		environment.put("PATH", "/usr/bin:/bin:/usr/local/bin:/opt/homebrew/bin");
		environment.put("CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC", "1");
		environment.put("CLAUDE_CODE_DISABLE_AUTO_MEMORY", "1");
	}

	public static LoginStatus loginStatus(AgentConfig config, String scope) {
		if ("isolated".equals(scope)) {
			return new LoginStatus("unknown", null);
		}

		if (!"current_account".equals(scope)) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "请指定登录检查作用域", config.getName());
		}

		try (CliSession session = new CliSession(config, Math.min(15, config.getTimeoutSeconds()))) {
			session.verifyProgram();
			return session.checkIdentity();
		} catch (IOException exception) {
			return new LoginStatus("unknown", null);
		}
	}

	void verifyProgram() throws IOException {
		String path = config.getExecutablePath();
		if (path == null || !Path.of(path).isAbsolute() || Path.of(path).getFileName().toString().equals(isCodex ? "claude" : "codex")) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "请限定对应 CLI 的绝对路径", provider);
		}

		program = Path.of(path).toRealPath().toString();
		String output = readProbe("--version");
		CliVersion version = CliVersion.parse(output);
		CliVersion minimum = isCodex ? new CliVersion(0, 169, 0) : new CliVersion(2, 1, 325);
		String labeled = isCodex ? "codex-cli " + version : version + " (Claude Code)";
		if (version == null || version.compareTo(minimum) < 0 || (!output.equals(version.toString()) && !output.equals(labeled))) {
			throw CommonLlmException.of(ErrorCategory.CLI_VERSION_UNSUPPORTED, "无法核验指定 CLI 的版本", provider);
		}
	}

	ProcessBuilder buildProcess(List<String> args) {
		List<String> command = new ArrayList<>();
		command.add(program);
		command.addAll(args);
		ProcessBuilder builder = new ProcessBuilder(command).directory(home.toFile());
		builder.environment().clear();
		builder.environment().putAll(environment);
		return builder;
	}

	String readProbe(String... args) throws IOException {
		Path output = Files.createTempFile(home, "probe-", ".txt");
		ProcessBuilder probe = buildProcess(List.of(args)).redirectOutput(output.toFile());
		if (args.length == 1 && "--version".equals(args[0])) {
			probe.redirectError(ProcessBuilder.Redirect.DISCARD);
		} else {
			probe.redirectErrorStream(true);
		}

		Process process = probe.start();
		try {
			process.getOutputStream().close();
			if (!process.waitFor(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
				throw CommonLlmException.of(ErrorCategory.TIMEOUT, "检查登录状态超时", provider);
			}

			if (Files.size(output) > 65536) {
				return "";
			}

			String text = Files.readString(output, StandardCharsets.UTF_8).trim();
			return process.exitValue() == 0 || text.startsWith("Not logged in") ? text : "";
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			throw CommonLlmException.of(ErrorCategory.CANCELLED, "登录检查取消", provider);
		} finally {
			process.destroyForcibly();
			Files.deleteIfExists(output);
		}
	}

	LoginStatus checkIdentity() throws IOException {
		if (!AgentConfig.AUTH_MODE_CLI_EXISTING_SESSION.equals(config.getAuthMode()) || (config.getApiKey() != null && !config.getApiKey().isBlank())) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "本机身份与其他认证方式互斥", provider);
		}

		if (!home.getFileSystem().supportedFileAttributeViews().contains("unix")) {
			return new LoginStatus("unsupported", null);
		}

		LoginStatus status = stageIdentity();
		if (!"unknown".equals(status.status())) {
			return status;
		}

		if (isCodex) {
			String text = readProbe("login", "status");
			if (text.startsWith("Logged in")) {
				return new LoginStatus("authenticated", status.expiresAt());
			}

			if (text.startsWith("Not logged in")) {
				return new LoginStatus("unauthenticated", null);
			}
		} else {
			JsonNode reply = JsonSupport.mapper().readTree(readProbe("--setting-sources", "", "auth", "status", "--json"));
			if (reply != null && reply.path("loggedIn").isBoolean()) {
				return new LoginStatus(reply.path("loggedIn").asBoolean() ? "authenticated" : "unauthenticated", status.expiresAt());
			}
		}

		return status;
	}

	private LoginStatus stageIdentity() throws IOException {
		String configured = config.getHomeDirectory();
		if (configured == null || configured.isEmpty()) {
			configured = System.getenv(isCodex ? "CODEX_HOME" : "CLAUDE_CONFIG_DIR");
		}

		Path root = configured == null ? Path.of(System.getProperty("user.home"), isCodex ? ".codex" : ".claude") : Path.of(configured);
		Path path = root.resolve(isCodex ? "auth.json" : ".credentials.json");
		CommonLlmException denied = CommonLlmException.of(ErrorCategory.SANDBOX_DENIED, "本机登录文件权限或来源不符合要求", provider);
		if (!root.isAbsolute() || Files.isSymbolicLink(root)) {
			throw denied;
		}

		LoginStatus absent = new LoginStatus("unauthenticated", null);
		if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
			if (configured == null && !isCodex && System.getProperty("os.name").startsWith("Mac")) {
				return new LoginStatus("unknown", null);
			}

			return absent;
		}

		PosixFileAttributes info = Files.readAttributes(path, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
		if (!info.isRegularFile() || !Files.getOwner(home).equals(info.owner()) || info.size() > 1048576
			|| !PosixFilePermissions.toString(info.permissions()).endsWith("------")
			|| !Integer.valueOf(1).equals(Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS))) {
			throw denied;
		}

		JsonNode identity;
		try (var source = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
			identity = JsonSupport.mapper().readTree(source.readNBytes(1048577));
		}

		if (identity == null || !identity.isObject()) {
			return absent;
		}

		JsonNode tokens = identity.path(isCodex ? "tokens" : "claudeAiOauth");
		Long expiresAt = null;
		for (JsonNode value : List.of(tokens.path("expiresAt"), tokens.path("expires_at"), identity.path("expires_at"))) {
			if (value.isMissingNode() || value.isNull()) {
				continue;
			}

			if (!value.isIntegralNumber() || !value.canConvertToLong()) {
				return absent;
			}

			expiresAt = value.longValue();
			if (expiresAt >= 100000000000L) {
				expiresAt /= 1000;
			}

			if (expiresAt <= Instant.now().getEpochSecond()) {
				return new LoginStatus("expired", expiresAt);
			}

			break;
		}

		JsonNode access = tokens.path(isCodex ? "access_token" : "accessToken");
		JsonNode key = identity.path("OPENAI_API_KEY");
		ObjectNode selected = JsonSupport.mapper().createObjectNode();
		if (access.isTextual() && !access.asText().isBlank()) {
			if (!isCodex) {
				environment.put("CLAUDE_CODE_OAUTH_TOKEN", access.asText());
				return new LoginStatus("unknown", expiresAt);
			}

			selected.put("auth_mode", "chatgpt");
			ObjectNode allowed = selected.putObject("tokens");
			for (String name : List.of("access_token", "id_token", "account_id")) {
				if (tokens.path(name).isTextual()) {
					allowed.set(name, tokens.path(name));
				}
			}
		} else if (isCodex && key.isTextual() && !key.asText().isBlank()) {
			selected.set("OPENAI_API_KEY", key);
		} else {
			return absent;
		}

		Path auth = Files.createFile(home.resolve("auth.json"), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
		Files.write(auth, JsonSupport.mapper().writeValueAsBytes(selected), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
		return new LoginStatus("unknown", expiresAt);
	}

	private static void deleteDirectory(Path directory) throws IOException {
		try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
			for (Path entry : entries) {
				if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
					deleteDirectory(entry);
				} else {
					Files.deleteIfExists(entry);
				}
			}
		}

		Files.deleteIfExists(directory);
	}

	@Override
	public void close() throws IOException {
		deleteDirectory(home);
	}
}
