package io.github.charleshyf.commonllm.examples;

import io.github.charleshyf.commonllm.CommonLlm;
import io.github.charleshyf.commonllm.core.CommonLlmException;
import io.github.charleshyf.commonllm.core.ContentPart;
import io.github.charleshyf.commonllm.core.Message;
import io.github.charleshyf.commonllm.core.MessageRole;
import io.github.charleshyf.commonllm.core.ModelRequest;
import io.github.charleshyf.commonllm.core.ModelResponse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;

/**
 * 文件输入示例：以 base64 发送本地 PDF 并要求一句话概括内容
 * 创建日期：2026-12-01
 * 修改日期：2026-12-01
 */
public final class FileInputExample {

	private FileInputExample() {
	}

	public static void main(String[] arguments) throws IOException {
		if (arguments.length == 0) {
			System.err.println("用法：FileInputExample <本地 PDF 路径> [Provider 实例名，默认 openai]");
			System.exit(1);
		}

		Path pdfPath = Path.of(arguments[0]);
		String provider = arguments.length > 1 ? arguments[1] : "openai";
		String base64 = Base64.getEncoder().encodeToString(Files.readAllBytes(pdfPath));
		// OpenAI 要求 base64 来源的文件必须带 filename
		Message message = new Message(MessageRole.USER, List.of(
			ContentPart.fileBase64(base64, "application/pdf", pdfPath.getFileName().toString()),
			ContentPart.text("用一句话概括这份文件的内容")));

		try (CommonLlm commonLlm = CommonLlm.create()) {
			ModelResponse response = commonLlm.generate(ModelRequest.builder()
				.provider(provider)
				.addMessage(message)
				.build());
			System.out.println(response.getText());
		} catch (CommonLlmException exception) {
			System.err.println("调用失败：" + exception.getErrorInfo());
		}
	}
}
