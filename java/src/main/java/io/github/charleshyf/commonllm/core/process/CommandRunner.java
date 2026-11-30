package io.github.charleshyf.commonllm.core.process;

import io.github.charleshyf.commonllm.core.CommonLlmException;
import io.github.charleshyf.commonllm.core.ErrorCategory;
import io.github.charleshyf.commonllm.core.ErrorInfo;
import io.github.charleshyf.commonllm.core.TextTruncator;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 执行探测类短命令并收集输出
 * 创建日期：2026-11-16
 * 修改日期：2026-11-30
 */
public final class CommandRunner {

	// 版本探测失败时消息中保留的 stderr 末尾码点数
	private static final int PROBE_STDERR_TAIL_CHARS = 500;

	// 版本号无法解析时消息中保留的 stdout 码点数
	private static final int PROBE_STDOUT_PREVIEW_CHARS = 200;

	private CommandRunner() {
	}

	/**
	 * 执行命令并等待结束，超时结束进程并报 TIMEOUT
	 */
	public static CommandOutput run(List<String> command, Path workingDirectory, Map<String, String> environment, Duration timeout, String agent) {
		Process process;

		try {
			process = startProcess(command, workingDirectory, environment);
		} catch (IOException exception) {
			throw new CommonLlmException(ErrorInfo.builder(ErrorCategory.CLI_NOT_FOUND, "无法执行 CLI：" + command.get(0)).provider(agent).cause(exception).build(), exception);
		}

		CommandOutput output = waitForOutput(process, timeout, agent);

		if (output == null) {
			throw CommonLlmException.of(ErrorCategory.TIMEOUT, "执行 CLI 探测命令超时：" + String.join(" ", command), agent);
		}

		return output;
	}

	/**
	 * 执行 --version 并校验最低版本，进程失败报 CLI_PROCESS_FAILED，输出无法解析报 CLI_PROTOCOL_ERROR，版本过低报 CLI_VERSION_UNSUPPORTED
	 */
	public static CliVersion probeVersion(Path executable, Map<String, String> environment, Duration timeout, CliVersion minimumVersion, String displayName, String agent) {
		String commandText = executable + " --version";
		Process process;

		try {
			process = startProcess(List.of(executable.toString(), "--version"), null, environment);
		} catch (IOException exception) {
			if (!Files.exists(executable)) {
				throw new CommonLlmException(ErrorInfo.builder(ErrorCategory.CLI_NOT_FOUND, "找不到可执行文件：" + executable).provider(agent).cause(exception).build(), exception);
			}

			throw new CommonLlmException(ErrorInfo.builder(ErrorCategory.CLI_PROCESS_FAILED, "无法启动 " + commandText + "：" + exception.getMessage()).provider(agent).retriable(false).cause(exception).build(), exception);
		}

		CommandOutput output = waitForOutput(process, timeout, agent);

		if (output == null) {
			throw new CommonLlmException(ErrorInfo.builder(ErrorCategory.CLI_PROCESS_FAILED, "执行 " + commandText + " 超时，超过 " + timeout.toSeconds() + " 秒未结束").provider(agent).retriable(false).build());
		}

		if (output.getExitCode() != 0) {
			String message = "执行 " + commandText + " 失败，退出码 " + output.getExitCode();
			String stderrTail = takeTail(output.getStderr().trim(), PROBE_STDERR_TAIL_CHARS);

			if (!stderrTail.isEmpty()) {
				message = message + "，stderr：" + stderrTail;
			}

			throw new CommonLlmException(ErrorInfo.builder(ErrorCategory.CLI_PROCESS_FAILED, message).provider(agent).retriable(false).statusCode(output.getExitCode()).build());
		}

		CliVersion version = CliVersion.parse(output.getStdout());

		if (version == null) {
			String stdoutText = TextTruncator.truncateCodePoints(output.getStdout().trim(), PROBE_STDOUT_PREVIEW_CHARS);
			throw CommonLlmException.of(ErrorCategory.CLI_PROTOCOL_ERROR, "无法从 " + commandText + " 的输出解析版本号：" + stdoutText, agent);
		}

		if (version.compareTo(minimumVersion) < 0) {
			throw CommonLlmException.of(ErrorCategory.CLI_VERSION_UNSUPPORTED, displayName + " 当前版本 " + version + "，最低要求 " + minimumVersion, agent);
		}

		return version;
	}

	private static Process startProcess(List<String> command, Path workingDirectory, Map<String, String> environment) throws IOException {
		ProcessBuilder processBuilder = new ProcessBuilder(command);
		processBuilder.redirectInput(ProcessBuilder.Redirect.PIPE);

		if (workingDirectory != null) {
			processBuilder.directory(workingDirectory.toFile());
		}

		processBuilder.environment().clear();
		processBuilder.environment().putAll(environment);
		Process process = processBuilder.start();
		closeQuietly(process);
		return process;
	}

	/**
	 * 等待进程结束并收集输出，超时结束进程树并返回 null
	 */
	private static CommandOutput waitForOutput(Process process, Duration timeout, String agent) {
		ByteArrayOutputStream stdout = new ByteArrayOutputStream();
		ByteArrayOutputStream stderr = new ByteArrayOutputStream();
		Thread stdoutThread = startCopy(process.getInputStream(), stdout);
		Thread stderrThread = startCopy(process.getErrorStream(), stderr);

		try {
			if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
				ProcessTreeTerminator.terminate(process.toHandle(), Duration.ZERO);
				return null;
			}

			stdoutThread.join(timeout.toMillis());
			stderrThread.join(timeout.toMillis());
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			ProcessTreeTerminator.terminate(process.toHandle(), Duration.ZERO);
			throw CommonLlmException.of(ErrorCategory.CANCELLED, "执行 CLI 探测命令被中断", agent);
		}

		return new CommandOutput(process.exitValue(), stdout.toString(StandardCharsets.UTF_8), stderr.toString(StandardCharsets.UTF_8));
	}

	/**
	 * 截取文本末尾 maxCodePoints 个码点
	 */
	private static String takeTail(String text, int maxCodePoints) {
		int codePointCount = text.codePointCount(0, text.length());

		if (codePointCount <= maxCodePoints) {
			return text;
		}

		int startIndex = text.offsetByCodePoints(0, codePointCount - maxCodePoints);
		return text.substring(startIndex);
	}

	private static void closeQuietly(Process process) {
		try {
			process.getOutputStream().close();
		} catch (IOException exception) {
			// 探测命令不读取 stdin，关闭失败无影响
		}
	}

	private static Thread startCopy(InputStream source, ByteArrayOutputStream target) {
		Thread copyThread = new Thread(() -> copyStream(source, target), "common-llm-probe-reader");
		copyThread.setDaemon(true);
		copyThread.start();
		return copyThread;
	}

	private static void copyStream(InputStream source, ByteArrayOutputStream target) {
		byte[] readBuffer = new byte[4096];

		try (InputStream input = source) {
			int readCount = input.read(readBuffer);

			while (readCount >= 0) {
				synchronized (target) {
					target.write(readBuffer, 0, readCount);
				}

				readCount = input.read(readBuffer);
			}
		} catch (IOException exception) {
			// 进程结束后管道关闭，读取异常属于预期
		}
	}
}
