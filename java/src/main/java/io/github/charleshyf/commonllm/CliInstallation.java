package io.github.charleshyf.commonllm;

import io.github.charleshyf.commonllm.core.JsonSupport;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 只读查找本机 Claude Code 和 Codex 的启动程序与安装版本
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */
public record CliInstallation(String agent, Path executable, String source, String version) {
	private static final Pattern VERSION = Pattern.compile("v?([0-9]{1,9})\\.([0-9]{1,9})\\.([0-9]{1,9})(?:[-+][\\w.-]+)?");
	private static final String SYSTEM = System.getProperty("os.name").toLowerCase(Locale.ROOT);
	private static final boolean WINDOWS = SYSTEM.startsWith("windows");
	private static final boolean MAC = SYSTEM.startsWith("mac");

	static CliInstallation discover(String agent, String executablePath) {
		if (!"codex".equals(agent) && !"claude_code".equals(agent)) {
			return null;
		}

		if (executablePath != null) {
			try {
				return inspect(agent, Path.of(executablePath), "explicit");
			} catch (IllegalArgumentException invalid) {
				return null;
			}
		}

		String name = ("codex".equals(agent) ? "codex" : "claude") + (WINDOWS ? ".exe" : "");
		for (String directory : System.getenv().getOrDefault("PATH", "").split(File.pathSeparator)) {
			CliInstallation installation = inspect(agent, Path.of(directory, name), "path");
			if (installation != null) {
				return installation;
			}
		}

		Path home = Path.of(System.getenv().getOrDefault(WINDOWS ? "USERPROFILE" : "HOME", System.getProperty("user.home")));
		Path nvm = Path.of(System.getenv().getOrDefault("NVM_DIR", home.resolve(".nvm").toString()));
		List<Path> managers = new ArrayList<>();
		addVersions(managers, nvm.resolve("versions/node"), "bin", readMetadata(nvm.resolve("alias/default")));
		for (String base : List.of(".local/share/fnm", "Library/Application Support/fnm", ".fnm")) {
			addVersions(managers, home.resolve(base).resolve("node-versions"), "installation/bin", "");
		}

		for (String directory : List.of(".volta/bin", ".asdf/shims", ".local/share/mise/shims")) {
			managers.add(home.resolve(directory));
		}

		List<Path> users = new ArrayList<>();
		for (String directory : List.of(".local/bin", "bin", ".npm-global/bin", ".npm/bin", "Library/pnpm", ".local/share/pnpm", ".yarn/bin", ".bun/bin")) {
			users.add(home.resolve(directory));
		}

		List<Path> system = new ArrayList<>();
		List<Path> desktop = new ArrayList<>();
		if (WINDOWS) {
			for (String directory : List.of("AppData/Local/Programs/OpenAI/Codex/bin", "AppData/Local/Microsoft/WindowsApps", "AppData/Roaming/npm", "scoop/shims", "AppData/Local/pnpm")) {
				users.add(home.resolve(directory));
			}

			for (String app : List.of("Codex", "ChatGPT")) {
				desktop.add(home.resolve("AppData/Local/Programs").resolve(app).resolve("resources/codex-cli/bin"));
			}
		} else {
			if (MAC) {
				system.add(Path.of("/opt/homebrew/bin"));
			}

			system.addAll(List.of(Path.of("/usr/local/bin"), Path.of("/usr/bin"), Path.of("/bin")));
			if (SYSTEM.startsWith("linux")) {
				system.addAll(List.of(Path.of("/home/linuxbrew/.linuxbrew/bin"), Path.of("/snap/bin")));
			}
		}

		if (MAC && agent.equals("codex")) {
			for (String suffix : List.of("codex-cli/bin", "")) {
				for (Path root : List.of(home.resolve("Applications"), Path.of("/Applications"))) {
					for (String app : List.of("ChatGPT.app", "Codex.app")) {
						desktop.add(root.resolve(app).resolve("Contents/Resources").resolve(suffix));
					}
				}
			}
		}

		record Group(String source, List<Path> directories) {}
		for (Group group : List.of(new Group("version_manager", managers), new Group("user", users), new Group("system", system), new Group("desktop", desktop))) {
			for (Path directory : group.directories) {
				CliInstallation result = inspect(agent, directory.resolve(name), group.source);
				if (result != null) {
					return result;
				}
			}
		}

		return null;
	}

	private static String readMetadata(Path path) {
		if (Files.isRegularFile(path)) {
			try (var input = Files.newInputStream(path)) {
				byte[] content = input.readNBytes(65537);
				if (content.length <= 65536) {
					return new String(content, java.nio.charset.StandardCharsets.UTF_8).strip();
				}
			} catch (IOException ignored) {
				return "";
			}
		}

		return "";
	}

	private static void addVersions(List<Path> directories, Path root, String suffix, String preferred) {
		List<Path> versions = new ArrayList<>();
		String prefix = preferred.replaceFirst("^v", "") + ".";
		try (var entries = Files.newDirectoryStream(root)) {
			int count = 0;
			for (Path entry : entries) {
				if (++count > 1024) {
					break;
				}

				if (VERSION.matcher(entry.getFileName().toString()).matches()) {
					versions.add(entry);
				}
			}
		} catch (IOException | java.nio.file.DirectoryIteratorException ignored) {
			return;
		}

		versions.sort((left, right) -> {
			String first = left.getFileName().toString().replaceFirst("^v", "");
			String second = right.getFileName().toString().replaceFirst("^v", "");
			int priority = Boolean.compare((second + ".").startsWith(prefix), (first + ".").startsWith(prefix));
			if (priority != 0) {
				return priority;
			}

			String[] firstParts = first.split("[.+-]");
			String[] secondParts = second.split("[.+-]");
			for (int i = 0; i < 3; i++) {
				int difference = Integer.compare(Integer.parseInt(secondParts[i]), Integer.parseInt(firstParts[i]));
				if (difference != 0) {
					return difference;
				}
			}

			return second.compareTo(first);
		});

		for (Path version : versions) {
			directories.add(version.resolve(suffix));
		}
	}

	private static CliInstallation inspect(String agent, Path path, String source) {
		if (!path.isAbsolute() || !Files.isRegularFile(path) || !Files.isExecutable(path)) {
			return null;
		}

		try {
			Path target = path.toRealPath();
			String filename = target.getFileName().toString();
			if (WINDOWS && !filename.toLowerCase(Locale.ROOT).endsWith(".exe")) {
				return null;
			}

			Path directory = target.getParent();
			if (agent.equals("codex") && filename.equals("codex.js") && directory.getParent() != null) {
				return resolveCodex(directory.getParent(), source);
			}

			boolean hasVersion = agent.equals("claude_code") && directory.endsWith("claude/versions") && VERSION.matcher(filename).matches();
			return new CliInstallation(agent, target, source, hasVersion ? filename : null);
		} catch (IOException | IllegalArgumentException invalid) {
			return null;
		}
	}

	private static CliInstallation resolveCodex(Path root, String source) throws IOException {
		var manifest = JsonSupport.mapper().readTree(readMetadata(root.resolve("package.json")));
		if (manifest == null || !"@openai/codex".equals(manifest.path("name").textValue())) {
			return null;
		}

		String version = manifest.path("version").asText("");
		String arch = switch (System.getProperty("os.arch")) {
			case "amd64", "x86_64" -> "x64";
			case "aarch64", "arm64" -> "arm64";
			default -> "";
		};
		if (arch.isEmpty() || !VERSION.matcher(version).matches()) {
			return null;
		}

		String platform = MAC ? "darwin" : "linux";
		String triple = (arch.equals("arm64") ? "aarch64-" : "x86_64-") + (MAC ? "apple-darwin" : "unknown-linux-musl");
		String module = "codex-" + platform + "-" + arch;
		for (Path base : List.of(root.resolve("node_modules/@openai").resolve(module), root.resolveSibling(module), root)) {
			for (String folder : List.of("bin", "codex")) {
				Path binary = base.resolve("vendor").resolve(triple).resolve(folder).resolve("codex");
				if (Files.isRegularFile(binary) && Files.isExecutable(binary)) {
					return new CliInstallation("codex", binary.toRealPath(), source, version);
				}
			}
		}

		return null;
	}
}
