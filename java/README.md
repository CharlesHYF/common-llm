<h1 align="center">common-llm for Java</h1>
<p align="center">用一套 Java API 调用 OpenAI、Anthropic、Gemini 模型与 Claude Code、Codex 两种 Coding Agent</p>

<div align="center">

![Java](https://img.shields.io/badge/Java-17%2B-orange) ![version](https://img.shields.io/badge/version-1.0.2-blue) ![License](https://img.shields.io/badge/License-MIT-green) ![Maven](https://img.shields.io/badge/Maven-io.github.charleshyf%3Acommon--llm-red) ![build](https://img.shields.io/badge/build-Maven%203.9%2B-blue)

</div>

## 介绍
common-llm for Java 把三家模型 API 与两种 Coding Agent 收敛到同一组请求、响应、事件与错误类型上，业务代码换厂商时只需要改配置里的 Provider 实例名。模型调用全部经过各厂商官方 Java SDK，Coding Agent 通过官方 CLI（`claude -p` 子进程、`codex app-server` JSON-RPC）接入。它是一个库，不是 HTTP 网关，也不做自动模型路由、成本优化或 Agent 编排。

## 特性
- [查询模型与可选档位](#查询模型与可选档位) 使用 `listModels` 获取 CLI 和 API 的模型版本、别名和默认项。
- [思考参数与内容](#思考参数与内容) 按型号选择思考档位，单独读取公开思考片段。
- [额度与恢复](#额度与恢复) 区分 5 小时限额、周额度、余额不足与普通限流。
- 模型 API：OpenAI（Responses API 与 Chat Completions）、Anthropic Messages、Gemini generateContent；统一的 `generate` / `stream`，支持工具调用、JSON Schema 结构化输出、图片输入、文件输入、思考（reasoning）配置与回传、Anthropic 缓存断点（prompt caching）、厂商原生参数透传。
- 图片生成：OpenAI（Images API 与 Responses API `image_generation` 工具两条路径）与 Gemini（`generateContent` 原生出图）；统一的 `generateImage` / `streamImage`，支持文生图、图生图、蒙版、部分图片流式输出与多张生成。
- Embeddings：OpenAI（`embeddings.create`）与 Gemini（`batchEmbedContents`）；统一的 `embed`，支持批量输入、输出维度与 Gemini 任务类型。
- Coding Agent：Claude Code 与 Codex；统一的 `run` / `runStream` / `resume` / `interrupt`，运行前探测可执行文件、版本与 CLI 参数集合。
- 配置：YAML 或 JSON 文件、`${ENV}` 环境变量引用、可注入的 `ConfigProvider`（例如数据库），按字段合并，`reload()` 失败时保留旧配置。
- 错误分类：19 个统一分类，携带 `retriable`、HTTP 状态码、厂商错误码与请求 ID，消息已脱敏。
- 可观测性：SLF4J 结构化日志（provider、model、耗时、traceId、usage），默认不记录 prompt、正文与密钥；traceId / runId 生成器可注入。
- 安全默认值：Codex 沙箱 `workspace-write` 且关闭网络，未提供审批处理器时一律拒绝；子进程只继承白名单环境变量；超时或取消时结束整个进程树。

## 环境要求
- Java 17 及以上，Maven 3.9 及以上。
- Coding Agent 需要本机安装对应 CLI 并能在 PATH 中找到（或在配置中写绝对路径）：

| Agent | CLI | 最低版本 |
| --- | --- | --- |
| Claude Code | `claude` | 2.1.325 |
| Codex | `codex` | 0.169.0 |

未安装 CLI 时模型 API 照常可用，Agent 调用以 `CLI_NOT_FOUND` 失败。

## 安装
发布版本 v1.0.2

方式一：从 Git 仓库构建并安装到本地 Maven 仓库，再在项目中声明依赖。
```bash
git clone https://github.com/CharlesHYF/common-llm.git
cd common-llm/java
mvn -q install
```

```xml
<dependency>
	<groupId>io.github.charleshyf</groupId>
	<artifactId>common-llm</artifactId>
	<version>1.0.2</version>
</dependency>
```

方式二：复制源码。
1. 把 `src/main/java/io/github/charleshyf/commonllm` 整个目录复制到你的工程源码目录。
2. 把 [依赖版本](#依赖版本) 表中的六个库依赖加入你的 `pom.xml`。
3. 复制 `common-llm.example.yaml` 为 `common-llm.yaml` 并按需修改。`common-llm.yaml` 可能含密钥，不要提交到仓库。

## 快速开始
在工作目录创建 `common-llm.yaml`：
```yaml
providers:
  openai:
    enabled: true
    api_key: ${OPENAI_API_KEY}
    default_model: ${OPENAI_MODEL}
```

设置 `OPENAI_API_KEY` 与 `OPENAI_MODEL` 两个环境变量后运行：
```java
import io.github.charleshyf.commonllm.CommonLlm;
import io.github.charleshyf.commonllm.core.Message;
import io.github.charleshyf.commonllm.core.ModelRequest;
import io.github.charleshyf.commonllm.core.ModelResponse;

public class QuickStart {

	public static void main(String[] args) {
		try (CommonLlm commonLlm = CommonLlm.create()) {
			ModelResponse response = commonLlm.generate(ModelRequest.builder()
				.provider("openai")
				.addMessage(Message.user("用一句话介绍上海"))
				.build());
			System.out.println(response.getText());
		}
	}
}
```

`CommonLlm.create()` 会读取当前目录的 `common-llm.yaml`，`provider` 填的是配置中的 Provider 实例名。

## 使用说明
### 文本生成
`generate` 同步阻塞并返回 `ModelResponse`。`model` 缺省时取配置的 `default_model`；`system` 消息会分别映射为 OpenAI `instructions`、Anthropic `system`、Gemini `systemInstruction`，多个 system text 片段在 Anthropic `system` 中按顺序各为一个 text 块（`system` 一律为数组），在 Gemini `systemInstruction` 中各为一个 part，在 OpenAI Responses 中以 `\n\n` 连接为 `instructions` 字符串；Chat Completions 中每条 system 消息保留为一条 system 角色消息，content 为该消息全部 text 片段直接拼接的字符串；空字符串的 system text 片段一律跳过，跳过后没有非空文本时不发送对应字段，空字符串片段带 `cacheControl` 报 `CONFIG_INVALID`。
```java
import io.github.charleshyf.commonllm.CommonLlm;
import io.github.charleshyf.commonllm.core.Message;
import io.github.charleshyf.commonllm.core.ModelRequest;
import io.github.charleshyf.commonllm.core.ModelResponse;

public class TextGeneration {

	public static void main(String[] args) {
		try (CommonLlm commonLlm = CommonLlm.create()) {
			ModelRequest request = ModelRequest.builder()
				.provider("openai")
				.addMessage(Message.system("你是天气助手"))
				.addMessage(Message.user("上海今天天气如何"))
				.temperature(0.3)
				.maxOutputTokens(512L)
				.timeoutSeconds(30.0)
				.traceId("trace-001")
				.build();
			ModelResponse response = commonLlm.generate(request);
			System.out.println(response.getText());
			System.out.println(response.getFinishReason().getValue());
			System.out.println(response.getUsage());
			System.out.println(response.getRequestId());
		}
	}
}
```

`ModelResponse` 提供 `getText()`、`getContentParts()`、`getToolCalls()`、`getFinishReason()`（`stop` / `length` / `tool_calls` / `content_filter` / `other`）、`getVendorFinishReason()` 与 `getUsage()`。`getUsage()` 中厂商没有提供的字段为 `null`，不会填 0。请求设置 `includeRawResponse(true)` 时 `getRawResponse()` 返回厂商原始响应。

### 流式输出
`stream` 返回 `ModelStream`，它实现了 `Iterator<ModelEvent>` 与 `AutoCloseable`。每个流第一个事件是 `started`，以且仅以一个 `completed` 或 `error` 结束；提前关闭流视为取消，底层连接随之关闭。
```java
import io.github.charleshyf.commonllm.CommonLlm;
import io.github.charleshyf.commonllm.core.Message;
import io.github.charleshyf.commonllm.core.ModelEvent;
import io.github.charleshyf.commonllm.core.ModelEventType;
import io.github.charleshyf.commonllm.core.ModelRequest;
import io.github.charleshyf.commonllm.core.ModelStream;

public class Streaming {

	public static void main(String[] args) {
		ModelRequest request = ModelRequest.builder()
			.provider("openai")
			.addMessage(Message.user("用三句话介绍上海"))
			.build();

		try (CommonLlm commonLlm = CommonLlm.create(); ModelStream stream = commonLlm.stream(request)) {
			while (stream.hasNext()) {
				ModelEvent event = stream.next();

				if (event.getType() == ModelEventType.TEXT_DELTA) {
					System.out.print(event.getText());
				} else if (event.getType() == ModelEventType.COMPLETED) {
					System.out.println();
					System.out.println(event.getResponse().getUsage());
				} else if (event.getType() == ModelEventType.ERROR) {
					System.err.println(event.getError());
				}
			}
		}
	}
}
```

事件类型：`started`、`text_delta`、`reasoning_delta`（思考摘要或思考文本增量）、`tool_call_delta`、`usage`（收到过厂商用量时发出一次，紧挨在 `completed` 之前）、`completed`（`getResponse()` 为累积后的完整响应）、`error`。

### 工具调用
用 `ToolDefinition` 声明工具，参数是 JSON Schema。模型返回的 `ToolCall.getArguments()` 是 JSON 字符串；执行工具后把调用与结果分别作为 assistant 与 tool 消息追加回去，再次调用即可。
```java
import io.github.charleshyf.commonllm.CommonLlm;
import io.github.charleshyf.commonllm.core.ContentPart;
import io.github.charleshyf.commonllm.core.Message;
import io.github.charleshyf.commonllm.core.MessageRole;
import io.github.charleshyf.commonllm.core.ModelRequest;
import io.github.charleshyf.commonllm.core.ModelResponse;
import io.github.charleshyf.commonllm.core.ToolCall;
import io.github.charleshyf.commonllm.core.ToolChoice;
import io.github.charleshyf.commonllm.core.ToolDefinition;

import java.util.List;
import java.util.Map;

public class ToolCalling {

	public static void main(String[] args) {
		Map<String, Object> parameters = Map.of(
			"type", "object",
			"properties", Map.of("city", Map.of("type", "string")),
			"required", List.of("city"));
		ToolDefinition weatherTool = new ToolDefinition("get_weather", "查询城市天气", parameters);

		try (CommonLlm commonLlm = CommonLlm.create()) {
			ModelRequest.Builder builder = ModelRequest.builder()
				.provider("openai")
				.addMessage(Message.user("上海今天天气如何"))
				.addTool(weatherTool)
				.toolChoice(ToolChoice.auto());
			ModelResponse response = commonLlm.generate(builder.build());

			for (ToolCall toolCall : response.getToolCalls()) {
				String toolOutput = "晴，18 到 25 度";
				builder.addMessage(new Message(MessageRole.ASSISTANT, List.of(ContentPart.toolCall(toolCall.getId(), toolCall.getName(), toolCall.getArguments()))));
				builder.addMessage(new Message(MessageRole.TOOL, List.of(ContentPart.toolResult(toolCall.getId(), toolOutput, false))));
			}

			System.out.println(commonLlm.generate(builder.build()).getText());
		}
	}
}
```

`ToolChoice` 可选 `auto()`、`none()`、`required()` 与 `tool("get_weather")`。

### 结构化输出
`ResponseFormat.jsonSchema` 让模型按 JSON Schema 输出，映射为 OpenAI `text.format` / `response_format`、Anthropic `output_config.format`、Gemini `responseJsonSchema`。
```java
import io.github.charleshyf.commonllm.CommonLlm;
import io.github.charleshyf.commonllm.core.Message;
import io.github.charleshyf.commonllm.core.ModelRequest;
import io.github.charleshyf.commonllm.core.ResponseFormat;

import java.util.List;
import java.util.Map;

public class StructuredOutput {

	public static void main(String[] args) {
		Map<String, Object> schema = Map.of(
			"type", "object",
			"properties", Map.of("city", Map.of("type", "string"), "temperature", Map.of("type", "number")),
			"required", List.of("city", "temperature"),
			"additionalProperties", false);

		try (CommonLlm commonLlm = CommonLlm.create()) {
			String json = commonLlm.generate(ModelRequest.builder()
				.provider("openai")
				.addMessage(Message.user("上海今天的气温是多少"))
				.responseFormat(ResponseFormat.jsonSchema("weather", schema, true))
				.build()).getText();
			System.out.println(json);
		}
	}
}
```

### 思考（Reasoning）
`Reasoning` 统一设置思考强度（`effort`：`NONE` / `MINIMAL` / `LOW` / `MEDIUM` / `HIGH` / `XHIGH` / `MAX`）、思考 token 预算（`budgetTokens`）与是否返回思考内容（`includeContent`）。`effort` 与 `budgetTokens` 不能同时设置，`effort = NONE` 时不能设置 `includeContent`，`budgetTokens` 必须为正整数，违反时报 `CONFIG_INVALID`。

| 字段 | OpenAI Responses | OpenAI Chat Completions | Anthropic | Gemini |
| --- | --- | --- | --- | --- |
| `effort` | `reasoning.effort` | `reasoning_effort` | `NONE` 为 `thinking.type=disabled`，`LOW` / `MEDIUM` / `HIGH` / `XHIGH` / `MAX` 为 `output_config.effort`，不支持 `MINIMAL` | `NONE` 为 `thinkingBudget=0`，`XHIGH`、`MAX` 不支持，其余为同名 `thinkingLevel` |
| `budgetTokens` | 不支持 | 不支持 | `thinking.type=enabled` 与 `budget_tokens` | `thinkingBudget` |
| `includeContent=true` | `reasoning.summary=auto` | 不支持 | `thinking.display=summarized`，没有 `thinking` 对象时使用 `type=adaptive` | `includeThoughts=true` |

"不支持" 报 `SDK_UNSUPPORTED_FEATURE`，不就近替换；厂商对具体模型不接受的取值由厂商返回错误。响应中的思考内容是 `ContentPartType.REASONING` 片段（`getId()`、`getText()`、`getSignature()`、`isRedacted()`），按厂商原始顺序保留在 `getContentParts()` 中，不计入 `getText()` 与 `getToolCalls()`。开启思考后的多轮工具调用需要把 assistant 回复的全部片段原样回传：
```java
import io.github.charleshyf.commonllm.CommonLlm;
import io.github.charleshyf.commonllm.core.ContentPart;
import io.github.charleshyf.commonllm.core.ContentPartType;
import io.github.charleshyf.commonllm.core.Message;
import io.github.charleshyf.commonllm.core.MessageRole;
import io.github.charleshyf.commonllm.core.ModelRequest;
import io.github.charleshyf.commonllm.core.ModelResponse;
import io.github.charleshyf.commonllm.core.Reasoning;
import io.github.charleshyf.commonllm.core.ReasoningEffort;
import io.github.charleshyf.commonllm.core.ToolCall;
import io.github.charleshyf.commonllm.core.ToolDefinition;

import java.util.List;
import java.util.Map;

public class ReasoningToolCalling {

	public static void main(String[] args) {
		Map<String, Object> parameters = Map.of(
			"type", "object",
			"properties", Map.of("city", Map.of("type", "string")),
			"required", List.of("city"));

		try (CommonLlm commonLlm = CommonLlm.create()) {
			ModelRequest.Builder builder = ModelRequest.builder()
				.provider("anthropic")
				.maxOutputTokens(4096L)
				.addMessage(Message.user("上海今天天气如何"))
				.addTool(new ToolDefinition("get_weather", "查询城市天气", parameters))
				.reasoning(Reasoning.builder().effort(ReasoningEffort.MEDIUM).includeContent(true).build());
			ModelResponse response = commonLlm.generate(builder.build());

			for (ContentPart contentPart : response.getContentParts()) {
				if (contentPart.getType() == ContentPartType.REASONING && contentPart.getText() != null) {
					System.out.println("思考：" + contentPart.getText());
				}
			}

			builder.addMessage(new Message(MessageRole.ASSISTANT, response.getContentParts()));

			for (ToolCall toolCall : response.getToolCalls()) {
				builder.addMessage(new Message(MessageRole.TOOL, List.of(ContentPart.toolResult(toolCall.getId(), "晴，18 到 25 度", false))));
			}

			System.out.println(commonLlm.generate(builder.build()).getText());
		}
	}
}
```

回传规则：reasoning 片段只能出现在 assistant 消息中，适配层只把它回传给同一 Provider，缺少回传所需数据的片段直接跳过（OpenAI Responses 缺 `id`、Anthropic 缺 `signature`、Chat Completions 缺 `text`）。Gemini 的 `thoughtSignature` 以标准 base64 字符串保存在 `getSignature()` 中。Anthropic 的 `reasoningTokens` 取 `usage.output_tokens_details.thinking_tokens`。

### 图片输入
图片作为 user 消息中的 `ContentPart`，可以是 URL，也可以是 base64 加 `mimeType`。
```java
import io.github.charleshyf.commonllm.CommonLlm;
import io.github.charleshyf.commonllm.core.ContentPart;
import io.github.charleshyf.commonllm.core.Message;
import io.github.charleshyf.commonllm.core.MessageRole;
import io.github.charleshyf.commonllm.core.ModelRequest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;

public class ImageInput {

	public static void main(String[] args) throws IOException {
		String base64 = Base64.getEncoder().encodeToString(Files.readAllBytes(Path.of("chart.png")));
		Message message = new Message(MessageRole.USER, List.of(
			ContentPart.text("比较这两张图"),
			ContentPart.imageUrl("https://example.com/photo.jpg"),
			ContentPart.imageBase64(base64, "image/png")));

		try (CommonLlm commonLlm = CommonLlm.create()) {
			System.out.println(commonLlm.generate(ModelRequest.builder().provider("openai").addMessage(message).build()).getText());
		}
	}
}
```

### 文件输入
文件作为 user 消息中的 `ContentPart`，必填 `mimeType`，来源为 base64（标准 base64，不带 `data:` 前缀）、URL、`fileId` 三选一，`filename` 可选。四个 Provider 均声明 `file_input` 能力。本库不上传文件、不管理 Files API，`fileId` 由调用方经 `nativeClient()` 上传后传入；Gemini 传 Files API 返回的 `File.uri`，不是 `name`。
```java
import io.github.charleshyf.commonllm.CommonLlm;
import io.github.charleshyf.commonllm.core.ContentPart;
import io.github.charleshyf.commonllm.core.Message;
import io.github.charleshyf.commonllm.core.MessageRole;
import io.github.charleshyf.commonllm.core.ModelRequest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;

public class FileInput {

	public static void main(String[] args) throws IOException {
		String base64 = Base64.getEncoder().encodeToString(Files.readAllBytes(Path.of("weather-report.pdf")));
		Message message = new Message(MessageRole.USER, List.of(
			ContentPart.fileBase64(base64, "application/pdf", "weather-report.pdf"),
			ContentPart.text("总结这份文件")));

		try (CommonLlm commonLlm = CommonLlm.create()) {
			System.out.println(commonLlm.generate(ModelRequest.builder().provider("openai").addMessage(message).build()).getText());
		}
	}
}
```

其他来源使用 `ContentPart.fileUrl(url, mimeType)` 与 `ContentPart.fileId(fileId, mimeType)`；`ContentPart.file(mimeType, base64, url, fileId, filename)` 按契约字段直接组装。

| Provider | base64 | URL | fileId | `filename` |
| --- | --- | --- | --- | --- |
| OpenAI Responses | `input_file.file_data`（data URL） | `input_file.file_url` | `input_file.file_id` | 只在 base64 时发送且必须非空，缺失或为空字符串时报 `CONFIG_INVALID` |
| OpenAI Chat Completions | `file.file_data`（data URL），只接受 `application/pdf` | 不支持 | `file.file_id`，只接受 `application/pdf` | 只在 base64 时发送且必须非空，缺失或为空字符串时报 `CONFIG_INVALID` |
| Anthropic | `document` 的 base64 来源，只接受 `application/pdf` | `document` 的 URL 来源，只接受 `application/pdf` | `document` 的 file 来源，接受 `application/pdf` 与 `text/plain`，不发送 beta 头 | 不发送 |
| Gemini | `inlineData` | `fileData.fileUri` | `fileData.fileUri` | 不发送 |

校验规则：`file` 片段出现在 user 以外的消息、`mimeType` 为空、来源不是恰好一个或选中的来源为空字符串时，在 Provider 映射之前报 `CONFIG_INVALID`；Provider 不接受的来源或 `mimeType` 报 `SDK_UNSUPPORTED_FEATURE`，本库不在本地下载、解码或转换文件。OpenAI Responses 与 Gemini 不在本地拦截 `mimeType`，由厂商返回错误。

### Prompt caching
在 text、image、file、tool_call、tool_result 片段或 `ToolDefinition` 上设置 `CacheControl` 表示缓存断点。只有 Anthropic 实例声明 `prompt_caching` 能力，可先用 `supports("prompt_caching")` 判断。
```java
import io.github.charleshyf.commonllm.CommonLlm;
import io.github.charleshyf.commonllm.core.CacheControl;
import io.github.charleshyf.commonllm.core.ContentPart;
import io.github.charleshyf.commonllm.core.Message;
import io.github.charleshyf.commonllm.core.MessageRole;
import io.github.charleshyf.commonllm.core.ModelRequest;

import java.util.List;

public class PromptCaching {

	public static void main(String[] args) {
		Message system = new Message(MessageRole.SYSTEM, List.of(
			ContentPart.text("你是天气助手"),
			ContentPart.text("以下是上海近十年的逐日气象记录。").withCacheControl(CacheControl.ephemeral(CacheControl.TTL_1H))));
		Message user = new Message(MessageRole.USER, List.of(ContentPart.text("今天适合户外跑步吗")));

		try (CommonLlm commonLlm = CommonLlm.create()) {
			ModelRequest request = ModelRequest.builder().provider("anthropic").addMessage(system).addMessage(user).build();
			System.out.println(commonLlm.generate(request).getText());
		}
	}
}
```

工具定义使用 `new ToolDefinition(name, description, parameters, CacheControl.ephemeral())`。缓存命中经 `usage.cachedInputTokens` 返回。

| Provider | 处理 |
| --- | --- |
| Anthropic | 同位置的 `text` / `image` / `document` / `tool_use` / `tool_result` 块或 `tools[]` 中的工具定义加 `cache_control`；`ttl` 为 `null` 时不发送，由厂商按 `5m` 处理；不发送 beta 头 |
| OpenAI Responses / Chat Completions | 任一片段或工具定义带 `cacheControl` 时报 `SDK_UNSUPPORTED_FEATURE`（官方为自动前缀缓存） |
| Gemini | 同 OpenAI，报 `SDK_UNSUPPORTED_FEATURE`（本库不管理 `cachedContent` 资源） |

Anthropic system 消息：`system` 一律为 text 块数组，每个 system text 片段一个块，块之间不插入分隔符，带 `cacheControl` 的片段对应块加 `cache_control`。system 中带 `cacheControl` 的 image 片段报 `SDK_UNSUPPORTED_FEATURE`。

校验规则：`type` 不是 `ephemeral`、`ttl` 不为 `null` 且不是 `5m` / `1h`、`cacheControl` 出现在 reasoning 片段上时，在 Provider 映射之前报 `CONFIG_INVALID`。断点数量上限（4 个）、TTL 顺序、空文本块与最小缓存长度属于厂商规则，不在本地校验，由厂商返回错误或按厂商行为处理。`cacheControl` 不新增 `providerOptions` 冲突键，Anthropic 顶层 `cache_control`（自动缓存）可经 `providerOptions` 透传。

### 厂商原生参数
没有统一的厂商参数通过 `providerOptions` 透传，配置中的 `native_options` 作为每次请求的默认值，请求级优先。透传走官方 SDK 的 extra body 机制（OpenAI / Anthropic 的 additional body properties，Gemini 的 `HttpOptions.extraBody`）。键名与本库已映射的字段重名时报 `CONFIG_INVALID`，不会静默覆盖。思考相关的键（OpenAI Responses `reasoning`、Chat Completions `reasoning_effort`、Anthropic `thinking`）只在请求设置了非空 `reasoning` 时才算已映射字段，OpenAI 与 Anthropic 可直接通过 `ReasoningEffort.XHIGH`、`ReasoningEffort.MAX` 设置高档位。Anthropic 的 `output_config` 按子键合并：本库写入的 `effort`（`reasoning.effort` 为 `LOW` / `MEDIUM` / `HIGH` / `XHIGH` / `MAX` 时）与 `format`（设置了 JSON Schema 输出时）与 `providerOptions.output_config` 中同名子键冲突时报 `CONFIG_INVALID`，其余子键原样合并；本库需要写入子键而 `providerOptions.output_config` 不是对象时同样报 `CONFIG_INVALID`。`reasoning` 为空对象或只含 `includeContent=false` 时视为未设置。
```java
import io.github.charleshyf.commonllm.CommonLlm;
import io.github.charleshyf.commonllm.core.Message;
import io.github.charleshyf.commonllm.core.ModelRequest;

import java.util.Map;

public class ProviderOptions {

	public static void main(String[] args) {
		try (CommonLlm commonLlm = CommonLlm.create()) {
			ModelRequest request = ModelRequest.builder()
				.provider("openai")
				.addMessage(Message.user("解释一下量子纠缠"))
				.putProviderOption("reasoning", Map.of("effort", "low"))
				.putProviderOption("store", false)
				.build();
			System.out.println(commonLlm.generate(request).getText());
		}
	}
}
```

### 多个 Provider 实例
`providers` 的键是实例名，`type` 指定厂商；实例名本身就是 `openai` / `anthropic` / `gemini` 时可省略 `type`。`type: openai` 的实例可用 `api: chat_completions` 接入只支持 Chat Completions 的兼容端点。
```yaml
providers:
  openai:
    enabled: true
    api_key: ${OPENAI_API_KEY}
    default_model: ${OPENAI_MODEL}
  deepseek:
    type: openai
    api: chat_completions
    enabled: true
    api_key: ${DEEPSEEK_API_KEY}
    base_url: https://api.deepseek.com/v1
    default_model: deepseek-chat
  local_vllm:
    type: openai
    api: chat_completions
    enabled: true
    api_key: ${LOCAL_VLLM_API_KEY:-none}
    base_url: http://127.0.0.1:8000/v1
    default_model: ${LOCAL_VLLM_MODEL}
```

```java
import io.github.charleshyf.commonllm.CommonLlm;
import io.github.charleshyf.commonllm.core.Message;
import io.github.charleshyf.commonllm.core.ModelRequest;
import io.github.charleshyf.commonllm.core.ProviderCapability;

public class MultipleProviders {

	public static void main(String[] args) {
		try (CommonLlm commonLlm = CommonLlm.create()) {
			for (ProviderCapability capability : commonLlm.listProviders()) {
				ModelRequest request = ModelRequest.builder()
					.provider(capability.getProvider())
					.addMessage(Message.user("只回复 ok"))
					.build();
				System.out.println(capability.getProvider() + ": " + commonLlm.generate(request).getText());
			}
		}
	}
}
```

### 图片生成
在 Provider 实例上配置图片模型 `default_image_model`；`type: openai` 的实例可用 `image_api` 选择 `images`（默认，Images API）或 `responses`（Responses API 的 `image_generation` 工具，对话模型取 `default_model`）。Anthropic 没有图片生成能力，调用时报 `SDK_UNSUPPORTED_FEATURE`。
```yaml
providers:
  openai:
    enabled: true
    api_key: ${OPENAI_API_KEY}
    default_model: ${OPENAI_MODEL}
    default_image_model: ${OPENAI_IMAGE_MODEL}
    image_api: images
  gemini:
    enabled: true
    api_key: ${GEMINI_API_KEY}
    default_image_model: ${GEMINI_IMAGE_MODEL}
```

文生图、图生图与蒙版：`ImageResponse.getImages()` 返回 `GeneratedImage` 列表，`getData()` 是图片字节。输入图片可用 `ImageInput.fromFile`、`fromBytes`、`fromBase64` 构造；`fromUrl` 只有 Responses 路径支持，本库不代为下载。
```java
import io.github.charleshyf.commonllm.CommonLlm;
import io.github.charleshyf.commonllm.core.GeneratedImage;
import io.github.charleshyf.commonllm.core.ImageInput;
import io.github.charleshyf.commonllm.core.ImageRequest;
import io.github.charleshyf.commonllm.core.ImageResponse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public class ImageGeneration {

	public static void main(String[] args) throws IOException {
		try (CommonLlm commonLlm = CommonLlm.create()) {
			ImageResponse created = commonLlm.generateImage(ImageRequest.builder()
				.provider("openai")
				.prompt("一只橘色的猫坐在窗台上，水彩风格")
				.size("1024x1024")
				.quality("low")
				.outputFormat("png")
				.imageCount(2)
				.build());

			for (GeneratedImage image : created.getImages()) {
				System.out.println(image.getMimeType() + " " + image.getData().length + " bytes, revisedPrompt=" + image.getRevisedPrompt());
			}

			ImageResponse edited = commonLlm.generateImage(ImageRequest.builder()
				.provider("openai")
				.prompt("把背景换成星空")
				.addImage(ImageInput.fromFile(Path.of("cat.png")))
				.mask(ImageInput.fromFile(Path.of("mask.png")))
				.build());
			Files.write(Path.of("edited.png"), edited.getImages().get(0).getData());

			ImageResponse gemini = commonLlm.generateImage(ImageRequest.builder()
				.provider("gemini")
				.prompt("一只橘色的猫坐在窗台上")
				.aspectRatio("16:9")
				.imageSize("2K")
				.build());
			System.out.println(gemini.getText() + " " + gemini.getUsage());
		}
	}
}
```

流式：`streamImage` 返回 `ImageStream`（`Iterator<ImageEvent>` 加 `AutoCloseable`），不抛异常。事件类型为 `started`、`partial_image`（只在厂商实际返回部分图片时发出，`getPartialData()` 为部分图片字节）、`image_completed`（`getImageIndex()` 区分第几张）、`usage`（只在厂商返回过用量时发出）、`completed` 与 `error`。流式结果不提供 `rawResponse`。
```java
import io.github.charleshyf.commonllm.CommonLlm;
import io.github.charleshyf.commonllm.core.ImageEvent;
import io.github.charleshyf.commonllm.core.ImageEventType;
import io.github.charleshyf.commonllm.core.ImageRequest;
import io.github.charleshyf.commonllm.core.ImageStream;

public class ImageStreaming {

	public static void main(String[] args) {
		ImageRequest request = ImageRequest.builder()
			.provider("openai")
			.prompt("一只橘色的猫坐在窗台上")
			.partialImages(2)
			.build();

		try (CommonLlm commonLlm = CommonLlm.create(); ImageStream stream = commonLlm.streamImage(request)) {
			while (stream.hasNext()) {
				ImageEvent event = stream.next();

				if (event.getType() == ImageEventType.PARTIAL_IMAGE) {
					System.out.println("部分图片 " + event.getPartialIndex() + "：" + event.getPartialData().length + " bytes");
				} else if (event.getType() == ImageEventType.IMAGE_COMPLETED) {
					System.out.println("第 " + event.getImageIndex() + " 张完成");
				} else if (event.getType() == ImageEventType.ERROR) {
					System.err.println(event.getError());
				}
			}
		}
	}
}
```

多张生成：`imageCount(n)` 对应契约字段 `n`。OpenAI Images API 原生支持 1-10 张，一次请求完成；Responses 路径与 Gemini 不支持原生多张，本库循环调用 n 次，并发数由 `image_concurrency` 控制（默认 1，即串行）。循环中任一次失败则整个调用失败并返回该次错误，未开始的请求不再发出，进行中的请求被中断；结果按调用顺序排列，`usage` 逐项求和，任一次为 `null` 则该项为 `null`。流式时按顺序逐次调用并按图片顺序发出事件，`imageIndex` 跨次连续编号。设置 `includeRawResponse(true)` 时，单次调用的 `getRawResponse()` 为厂商原始响应，库内循环时为各次原始响应组成的列表。

各路径支持的参数（不支持的字段一律报 `SDK_UNSUPPORTED_FEATURE`，不会静默忽略）：

| 参数 | OpenAI Images | OpenAI Responses | Gemini |
| --- | --- | --- | --- |
| `images`（图生图） | 是，最多 16 张，不支持 URL | 是，支持 URL | 是，不支持 URL |
| `mask` | 是 | 是 | 否 |
| `imageCount` | 原生 1-10 | 库内循环 | 库内循环 |
| `size` / `quality` / `outputFormat` / `outputCompression` / `background` | 是 | 是 | 否 |
| `aspectRatio` / `imageSize` | 否 | 否 | 是 |
| `partialImages`（仅 `streamImage`） | 是 | 是 | 否 |
| `providerOptions` | additional body properties | additional body properties | `HttpOptions.extraBody` |

`providerOptions` 与已映射字段重名时报 `CONFIG_INVALID`，例如 Images 路径的 `prompt`、`n`、`size`，Responses 路径的 `model`、`input`、`tools`、`tool_choice`，Gemini 的 `contents`、`generationConfig`。Responses 路径多轮修改图片可通过 `putProviderOption("previous_response_id", ...)` 透传。图片客户端复用同一 Provider 的 SDK 客户端，`commonLlm.image("openai").nativeClient()` 与 `commonLlm.model("openai").nativeClient()` 是同一个对象。

### Embeddings
在 Provider 实例上配置向量模型 `default_embedding_model`（请求未指定 `model` 时使用），超时沿用实例的 `timeout_seconds`。`type: openai` 的实例不区分 `api` 都调用 `embeddings.create`；Anthropic 没有 embedding 能力，调用时报 `SDK_UNSUPPORTED_FEATURE`。
```yaml
providers:
  openai:
    enabled: true
    api_key: ${OPENAI_API_KEY}
    default_embedding_model: ${OPENAI_EMBEDDING_MODEL}
  gemini:
    enabled: true
    api_key: ${GEMINI_API_KEY}
    default_embedding_model: ${GEMINI_EMBEDDING_MODEL}
```

`EmbeddingResponse.getEmbeddings()` 按 `inputs` 顺序返回 `EmbeddingVector`，`getIndex()` 为输入下标，`getVector()` 为 `List<Double>`（SDK 返回单精度，转换为双精度后精度不变）。
```java
import io.github.charleshyf.commonllm.CommonLlm;
import io.github.charleshyf.commonllm.core.EmbeddingRequest;
import io.github.charleshyf.commonllm.core.EmbeddingResponse;
import io.github.charleshyf.commonllm.core.EmbeddingTaskType;
import io.github.charleshyf.commonllm.core.EmbeddingVector;

import java.util.List;

public class Embeddings {

	public static void main(String[] args) {
		try (CommonLlm commonLlm = CommonLlm.create()) {
			EmbeddingResponse response = commonLlm.embed(EmbeddingRequest.builder()
				.provider("gemini")
				.inputs(List.of("上海今天天气如何", "北京明天会下雨吗"))
				.dimensions(256)
				.taskType(EmbeddingTaskType.RETRIEVAL_QUERY)
				.build());

			for (EmbeddingVector embedding : response.getEmbeddings()) {
				System.out.println(embedding.getIndex() + "：" + embedding.getVector().size() + " 维");
			}

			System.out.println(response.getModel() + " inputTokens=" + response.getUsage().getInputTokens());
		}
	}
}
```

| 字段 | OpenAI | Gemini |
| --- | --- | --- |
| `inputs` | `input`（始终为字符串数组），显式发送 `encoding_format: float` | 每条 input 对应 `requests[]` 中一项 |
| `dimensions` | `dimensions` | 每项的 `outputDimensionality` |
| `taskType` | 不支持，报 `SDK_UNSUPPORTED_FEATURE` | 每项的 `taskType`（大写，如 `RETRIEVAL_QUERY`） |
| `providerOptions` | additional body properties，与 `model`、`input`、`dimensions`、`encoding_format` 重名报 `CONFIG_INVALID` | `HttpOptions.extraBody`，与 `requests` 重名报 `CONFIG_INVALID` |
| `usage.inputTokens` | `usage.prompt_tokens` | `null` |
| `requestId` | 响应头 `x-request-id` | `null` |

发出请求前按以下顺序校验，失败时不发出 HTTP 请求：获取 EmbeddingClient（Anthropic 报 `SDK_UNSUPPORTED_FEATURE`）、`inputs` 不能为空且元素不能为 `null` 或空字符串、`dimensions` 不小于 1、模型名（请求与 `default_embedding_model` 都为空时报 `CONFIG_INVALID`）、`providerOptions` 冲突、Provider 专有字段。厂商自身的条数与 token 上限不在本地校验，本库不自动分批。`commonLlm.embedding("openai").nativeClient()` 与 `commonLlm.model("openai").nativeClient()` 是同一个对象。

### Coding Agent
在配置中启用 Agent 并指定工作目录：
```yaml
agents:
  claude_code:
    enabled: true
    auth_mode: api_key
    api_key: ${ANTHROPIC_API_KEY}
    working_directory: ./workspace
  codex:
    enabled: true
    auth_mode: cli_existing_session
    working_directory: ./workspace
```

`runAgent` 阻塞到运行结束并返回 `AgentResult`；`runAgentStream` 返回 `AgentStream`（`Iterator<AgentEvent>` 加 `AutoCloseable`，关闭即取消）。通过 `agent(name)` 拿到 `AgentClient` 后可以调用 `resume`、`interrupt` 与 `capabilities`。
```java
import io.github.charleshyf.commonllm.CommonLlm;
import io.github.charleshyf.commonllm.core.AgentClient;
import io.github.charleshyf.commonllm.core.AgentEvent;
import io.github.charleshyf.commonllm.core.AgentEventType;
import io.github.charleshyf.commonllm.core.AgentRequest;
import io.github.charleshyf.commonllm.core.AgentResult;
import io.github.charleshyf.commonllm.core.AgentStatus;
import io.github.charleshyf.commonllm.core.AgentStream;
import io.github.charleshyf.commonllm.core.ApprovalDecision;
import io.github.charleshyf.commonllm.core.ApprovalKind;

public class CodingAgent {

	public static void main(String[] args) {
		try (CommonLlm commonLlm = CommonLlm.create()) {
			AgentResult result = commonLlm.runAgent(AgentRequest.builder()
				.agent("claude_code")
				.prompt("阅读 README 并用一句话总结这个项目")
				.build());

			if (result.getStatus() == AgentStatus.COMPLETED) {
				System.out.println(result.getFinalText() + " " + result.getUsage());
			} else {
				System.err.println(result.getError());
			}

			AgentClient codex = commonLlm.agent("codex");
			AgentRequest request = AgentRequest.builder()
				.agent("codex")
				.prompt("运行单元测试并修复失败的用例")
				.approvalHandler(approval -> approval.getKind() == ApprovalKind.COMMAND ? ApprovalDecision.APPROVE : ApprovalDecision.DECLINE)
				.build();
			String sessionId = null;

			try (AgentStream stream = codex.runStream(request)) {
				while (stream.hasNext()) {
					AgentEvent event = stream.next();

					if (event.getType() == AgentEventType.TOOL_STARTED) {
						System.out.println(event.getField("toolName") + " " + event.getField("input"));
					} else if (event.getType() == AgentEventType.COMPLETED) {
						sessionId = event.getResult().getSessionId();
					}
				}
			}

			AgentResult followUp = codex.resume(sessionId, AgentRequest.builder().agent("codex").prompt("总结刚才的修改").build());
			System.out.println(followUp.getFinalText());
		}
	}
}
```

中断进行中的运行：在另一个线程调用 `agentClient.interrupt(stream.getRunId())`，Codex 发送 `turn/interrupt`，Claude Code 结束子进程，事件流以 `cancelled` 结束。

事件类型：`started`、`message`（`isDelta` 区分增量与完整消息）、`tool_started`、`tool_completed`（输出按 Unicode 码点截断到 `max_tool_output_chars`）、`file_changed`（仅 Codex）、`approval_requested`、`usage`、`completed`、`failed`、`cancelled`、`raw_vendor_event`。

权限与沙箱默认值：

| 项 | 默认 | 说明 |
| --- | --- | --- |
| Claude Code `permission_mode` | `default` | 本机 CLI 的可选值里没有 `default` 时不传该参数；不支持的其他取值报 `SDK_UNSUPPORTED_FEATURE` |
| Claude Code 审批 | 不支持运行中审批 | 只能预设 `permissionMode` 与 `allowedTools`；传入 `approvalHandler` 报 `SDK_UNSUPPORTED_FEATURE` |
| Codex `sandbox_mode` | `workspace-write` | 可选 `read-only` / `workspace-write` / `danger-full-access` |
| Codex 网络访问 | 关闭 | `nativeOptions.network_access=true` 时开启 |
| Codex 审批 | 未提供 `approvalHandler` 时一律拒绝 | 同时发出 `approval_requested` 事件，`decision` 为 `decline` |
| `bypassPermissions` / `danger-full-access` | 不作为默认值 | 显式指定时输出 WARN 日志 |

Agent 原生选项（`nativeOptions` 或配置 `native_options`）：Claude Code 支持 `max_turns`、`add_dirs`、`setting_sources`、`include_partial_messages`，本机 CLI 不支持对应参数时报 `SDK_UNSUPPORTED_FEATURE`；Codex 支持 `approval_policy`（默认 `on-request`）、`effort`、`network_access`、`config`。其他键报 `SDK_UNSUPPORTED_FEATURE`。

### 自定义配置来源
实现 `ConfigProvider` 即可接入数据库等配置来源。`load()` 返回与配置文件结构相同的部分配置树，只需包含要覆盖的字段。`reload()` 重新执行全部来源的加载与校验，失败时保留旧配置并抛出 `CONFIG_INVALID`；成功后旧客户端在进行中的调用结束后关闭。
```java
import io.github.charleshyf.commonllm.CommonLlm;
import io.github.charleshyf.commonllm.CommonLlmOptions;
import io.github.charleshyf.commonllm.config.ConfigProvider;

import java.nio.file.Path;
import java.util.Map;

public class CustomConfigSource {

	public static void main(String[] args) {
		ConfigProvider databaseProvider = () -> Map.of(
			"providers", Map.of(
				"openai", Map.of(
					"api_key", System.getenv().getOrDefault("OPENAI_API_KEY", ""),
					"default_model", System.getenv().getOrDefault("OPENAI_MODEL", ""))));

		try (CommonLlm commonLlm = CommonLlm.create(new CommonLlmOptions()
			.configPath(Path.of("common-llm.yaml"))
			.configProvider(databaseProvider)
			.overrides(Map.of("common", Map.of("max_retries", 3))))) {
			System.out.println(commonLlm.getConfig());
			commonLlm.reload();
		}
	}
}
```

`examples/DatabaseConfigProviderExample.java` 演示了把配置表的行映射为 `ConfigProvider`（JDBC 读取加内存实现）。

### 访问原生客户端
每个 `ModelClient` 的 `nativeClient()` 返回底层官方 SDK 客户端，用于调用本库尚未统一的能力：OpenAI 为 `com.openai.client.OpenAIClient`，Anthropic 为 `com.anthropic.client.AnthropicClient`，Gemini 为 `com.google.genai.Client`。
```java
import com.openai.client.OpenAIClient;
import io.github.charleshyf.commonllm.CommonLlm;

public class NativeClient {

	public static void main(String[] args) {
		try (CommonLlm commonLlm = CommonLlm.create()) {
			OpenAIClient openAiClient = (OpenAIClient) commonLlm.model("openai").nativeClient();
			System.out.println(openAiClient.models().list().data().size());
		}
	}
}
```

## 配置
配置文件查找顺序：`CommonLlmOptions.configPath(...)` 显式指定，其次环境变量 `COMMON_LLM_CONFIG`，最后是当前工作目录下的 `common-llm.yaml`。扩展名为 `.json` 时按 JSON 解析，其余按 YAML 解析。三者都不存在且没有其他配置来源时报 `CONFIG_INVALID`。

优先级从高到低：运行时覆盖（`CommonLlmOptions.overrides`）、注入的 `ConfigProvider`、配置文件、字段默认值。合并按字段进行，高优先级来源中出现的字段覆盖低优先级同名字段，未出现的字段保留。

环境变量只通过引用生效，不会自动覆盖任何字段，且只替换字符串值、不替换键名：

| 写法 | 结果 |
| --- | --- |
| `${NAME}` | 环境变量 `NAME` 的值；不存在时为空字符串，必填字段为空时报错并写出变量名 |
| `${NAME:-default}` | `NAME` 不存在时取 `default` |
| `$${NAME}` | 字面量 `${NAME}`，不做替换 |

常用字段（完整示例见本目录 [`common-llm.example.yaml`](common-llm.example.yaml)）：

| 字段 | 默认 | 说明 |
| --- | --- | --- |
| `common.timeout_seconds` | 120 | 单次模型请求超时 |
| `common.connect_timeout_seconds` | 10 | 连接超时 |
| `common.max_retries` | 2 | 交给 SDK 的重试次数 |
| `providers.<实例名>.type` | 实例名 | `openai` / `anthropic` / `gemini`，实例名不是这三者之一时必填 |
| `providers.<实例名>.api` | `responses` | 仅 `type=openai`：`responses` / `chat_completions` |
| `providers.<实例名>.enabled` | `false` | |
| `providers.<实例名>.api_key` | 无 | 启用时必填 |
| `providers.<实例名>.base_url` | SDK 默认值 | |
| `providers.<实例名>.default_model` | 无 | 请求未指定 `model` 时使用 |
| `providers.<实例名>.native_options` | `{}` | 每次模型请求附加的原生参数；Anthropic 的 `max_tokens` 默认值写在这里；不用于图片生成与 embeddings |
| `providers.<实例名>.default_image_model` | 无 | 图片模型；请求未指定 `model` 时使用 |
| `providers.<实例名>.image_api` | `images` | 仅 `type=openai`：`images` / `responses` |
| `providers.<实例名>.image_concurrency` | 1 | Responses 与 Gemini 路径 n 大于 1 时的循环并发数 |
| `providers.<实例名>.image_timeout_seconds` | 继承 `timeout_seconds` | 图片生成单次请求超时 |
| `providers.<实例名>.default_embedding_model` | 无 | 向量模型；请求未指定 `model` 时使用，仅 `type=openai` / `gemini` 生效 |
| `agents.<claude_code\|codex>.enabled` | `false` | |
| `agents.*.auth_mode` | `cli_existing_session` | `api_key` / `cli_existing_session` / `vendor_supported` |
| `agents.*.api_key` | 无 | `auth_mode=api_key` 时必填 |
| `agents.*.executable_path` | `claude` / `codex` | 在 PATH 中查找，也可写绝对路径 |
| `agents.codex.home_directory` | 无 | `auth_mode=api_key` 时必填，作为独立的 `CODEX_HOME` |
| `agents.*.working_directory` | 无 | 请求未指定 `workingDirectory` 时使用 |
| `agents.*.timeout_seconds` | 600 | 整次运行总时长 |
| `agents.*.permission_mode` | `default` | Claude Code |
| `agents.*.allowed_tools` | `[]` | Claude Code 工具白名单 |
| `agents.*.sandbox_mode` | `workspace-write` | Codex |
| `agents.*.env_allowlist` | `[]` | 允许子进程继承的环境变量 |
| `agents.*.max_concurrent_runs` | 4 | 超出报 `RATE_LIMITED` |
| `agents.*.max_input_images` | Claude Code 90，Codex 不限张数 | `ephemeral` 单次图片数量上限，配置时须为正整数 |
| `agents.*.max_input_image_bytes` | Claude Code 20000000，Codex 4194304 | `ephemeral` 单次图片解码后合计字节上限，配置时须为正整数 |
| `agents.*.max_tool_output_chars` | 4000 | `tool_completed.output` 截断长度 |
| `agents.*.kill_grace_seconds` | 5 | 结束进程到强制结束的等待时间 |
| `agents.*.collect_events` | `false` | `run` 的结果是否附带全部事件 |

认证：Claude Code 在 `auth_mode=api_key` 时向子进程注入 `ANTHROPIC_API_KEY`；Codex 普通模式在 `auth_mode=api_key` 时使用独立的 `home_directory` 作为 `CODEX_HOME` 并经 App Server 登录，不改写用户 `~/.codex`。面向第三方用户的产品不得复用个人订阅的 CLI 登录，应使用 API key 并遵守厂商条款。

## 错误处理
- `generate` 失败时抛出 `CommonLlmException`（unchecked），`getErrorInfo()` 返回 `ErrorInfo`。
- `stream` 不抛异常，以唯一的 `error` 终止事件结束，Provider 不存在、配置非法等预检失败也一样。
- `generateImage` 失败时抛出 `CommonLlmException`；`streamImage` 不抛异常，以唯一的 `error` 终止事件结束。图片生成复用模型调用的错误分类：OpenAI 内容审核拒绝（如 `moderation_blocked`）为不可重试的 `PROVIDER_ERROR`；Gemini 响应中没有图片时为 `PROVIDER_ERROR`，`vendorCode` 为 `finishReason`（如 `IMAGE_SAFETY`）；输入图片无法识别 MIME 类型为 `CONFIG_INVALID`。`image(name)` 对 Anthropic 抛出 `SDK_UNSUPPORTED_FEATURE`。
- `embed` 失败时抛出 `CommonLlmException`，没有流式接口。厂商返回的向量与输入不对应（OpenAI `data[].index` 缺失、重复、越界，Gemini 向量数量与输入不同或缺少 `values`）时为不可重试的 `PROVIDER_ERROR`，`statusCode` 与 `vendorCode` 为 `null`。`embedding(name)` 对 Anthropic 抛出 `SDK_UNSUPPORTED_FEATURE`。
- `runAgent` / `AgentClient.run` 不抛异常，返回 `status=failed` 且 `getError()` 非空的 `AgentResult`；`runAgentStream` / `AgentClient.runStream` 以唯一的 `failed` 终止事件结束。CLI 不存在、工作目录非法也走这条路径。
- `model(name)` / `agent(name)` 对未配置或未启用的实例抛出 `CONFIG_INVALID`。

```java
import io.github.charleshyf.commonllm.CommonLlm;
import io.github.charleshyf.commonllm.core.CommonLlmException;
import io.github.charleshyf.commonllm.core.ErrorInfo;
import io.github.charleshyf.commonllm.core.Message;
import io.github.charleshyf.commonllm.core.ModelRequest;

public class ErrorHandling {

	public static void main(String[] args) {
		try (CommonLlm commonLlm = CommonLlm.create()) {
			commonLlm.generate(ModelRequest.builder().provider("openai").addMessage(Message.user("你好")).build());
		} catch (CommonLlmException exception) {
			ErrorInfo error = exception.getErrorInfo();
			System.err.println(error.getCategory() + " retriable=" + error.isRetriable() + " status=" + error.getStatusCode() + " vendorCode=" + error.getVendorCode() + " requestId=" + error.getRequestId());
		}
	}
}
```

| 分类 | 触发条件 | 可重试 |
| --- | --- | --- |
| `CONFIG_INVALID` | 配置缺失、取值非法、`providerOptions` 键冲突 | 否 |
| `AUTH_MISSING` | 需要的 key 为空、CLI 未登录 | 否 |
| `AUTH_FAILED` | HTTP 401；Gemini 400 且详情含 `API_KEY_INVALID` | 否 |
| `PERMISSION_DENIED` | HTTP 403 | 否 |
| `MODEL_UNAVAILABLE` | HTTP 404 | 否 |
| `RATE_LIMITED` | HTTP 429（非额度类）、超过 `max_concurrent_runs` | 是 |
| `QUOTA_EXCEEDED` | HTTP 402 或 429，且厂商明确返回额度、余额、预算或账单错误 | 否 |
| `TIMEOUT` | HTTP 408、请求或运行超时 | 是 |
| `CANCELLED` | 调用方取消 | 否 |
| `NETWORK_ERROR` | 连接失败、连接中断 | 是 |
| `PROVIDER_ERROR` | 5xx（可重试）；其余 4xx 与 Agent 返回的失败结果（不可重试） | 视状态码 |
| `SDK_UNSUPPORTED_FEATURE` | 请求了 Provider、Agent 或本机 CLI 版本不支持的能力 | 否 |
| `CLI_NOT_FOUND` | 可执行文件不存在 | 否 |
| `CLI_VERSION_UNSUPPORTED` | `--version` 解析出的版本低于最低支持版本 | 否 |
| `CLI_PROCESS_FAILED` | 非零退出且没有可解析的结果、输出超过 `max_output_bytes`；`--version` 非零退出、被信号结束、超时或无法启动（消息含命令、退出码或原因与 stderr 末尾） | 否 |
| `CLI_PROTOCOL_ERROR` | JSONL / JSON-RPC 不符合协议、单行超过 `max_line_bytes`、握手失败；`--version` 退出码为 0 但解析不到版本号 | 否 |
| `AGENT_APPROVAL_REQUIRED` | 操作需要审批但被拒绝或无法审批，导致运行失败 | 否 |
| `SANDBOX_DENIED` | 沙箱拒绝的操作导致运行失败 | 否 |
| `INTERNAL_ERROR` | 本库自身缺陷 | 否 |

OpenAI Responses 和 Chat Completions 会在 SDK 重试前检查错误体。`insufficient_quota`、`credit_balance_exhausted` 和组织、项目、密钥预算耗尽只请求一次，保留厂商错误码。普通 429 仍按 `max_retries` 处理。兼容端的 HTTP 402 与 `Insufficient Balance`、Anthropic 的 HTTP 402 与 `billing_error` 也会归入额度错误。仅凭 402 无法确定欠费原因，此时保留 `PROVIDER_ERROR`。

重试交给各 SDK 的内置机制（`max_retries`），本库不再额外重试；流式请求收到首个事件后不重试。

## CLI 发现与受限调用
`v1.0.2` 的 `ephemeral` 模式支持 Claude Code 和 Codex 多图输入。使用 `auth_mode=api_key` 时，Codex 会核对登录回执。发现重复或错配的回复、登录报错或账号类型不符时停止发送。

Claude Code 可能把同一次回复分成多段。后续普通内容块不会清除先前的失败原因。出现 `is_error=true` 时，结合账单、权限、模型可用性及额度信息处理。`seven_day_overage_included` 与其他周额度窗口一样保留可得的重置时间。

Codex 发送正文或附件前会核对握手期间的限制通知、工具配置和指定型号。使用别名时请同时传入目录返回的模型信息，以便核实实际型号。临时执行会保留本轮确认的额度窗口和恢复时间。遇到冲突的工具快照或重复结束原因时，请停止执行整组工具，并从错误的执行信息读取可用的计量数据。

1. 调用 `CommonLlm.discoverCli("codex")` 只读查找安装位置，Claude Code 使用 `claude_code`。按 PATH、版本管理器、用户目录、系统目录与桌面应用查找。未找到时返回空值。安装版本可以未知，实际版本由运行时探测核对。
2. 宿主核验可执行文件后，把核准的绝对路径写入对应 Agent 的 `executable_path`。指定路径不可用时直接拒绝。启用 `cli_existing_session` 并取得授权后，用 `commonLlm.agent("codex").loginStatus("current_account")` 检查登录。仅返回状态和可得的到期时间。`isolated` 不读取本机身份。
3. `AgentRequest` 的 `executionMode` 默认 `standard`。设置 `ephemeral` 后直接通过 CLI 协议运行单轮任务。`scope` 默认为 `isolated`，使用本机登录须显式选择 `current_account`。受限模式不接受恢复会话、工作目录、工具白名单或原生配置覆盖。Claude Code 禁用持久化和内置工具，Codex 请求临时只读线程并禁止联网。握手不满足限制时拒绝发送提示词。
4. Codex 生图须单独选择 `ephemeral_image`，将 `outputDirectory` 指向宿主授权且存在的绝对目录。成功时从 `result.getArtifacts()` 读取本轮 PNG 文件的路径、线程和任务标识。只接收单个不超过 10 MiB 的普通文件。宿主复核归属和访问权限后使用，并负责清理交付文件。

### 单轮请求与模型目录
- API 目录单页默认最多 4194304 字节。通过 `CatalogOptions` 的 `maxResponseBytes` 指定 1 至 4194304，例如 2097152。仅丢弃无有效 ID 的记录时，`discardedRows()` 计数增加。分页未完成或能力声明含糊时检查 `partial` 和告警。重复型号明确否定优先，档位取交集，已知容量取小值。
- API 请求绑定 `modelInfo` 时，所选模型的 `vision`、`file_input` 或 `tools` 明确为 false，会在发送对应的图片、文件或工具定义前返回 `SDK_UNSUPPORTED_FEATURE`。能力缺失时仍按协议校验，宿主自行决定是否放行。
- 在 `ephemeral` 模式下，用 `AgentRequest` 的 `images(...)` 传入多张 `ContentPart.imageBase64`。提示词在前，图片按原顺序追加。只接受标准 Base64，禁止引用外部 URL、文件或本地路径。传入 `modelInfo` 时须与所选模型匹配。
- Claude Code 接受 PNG、JPEG、WebP。目录未声明 `vision` 时允许读图，明确为 `false` 时拒绝。默认最多 90 张，解码后合计最多 20 MB（20000000 字节）。Codex 只接受 PNG、JPEG，需明确声明 `vision=true`，默认合计最多 4 MiB。
- 在 `agents.claude_code` 或 `agents.codex` 下分别设置 `max_input_images` 和 `max_input_image_bytes`。超限时在启动 CLI 前拒绝，服务端仍可能有更严格的限制。仅 Codex `ephemeral` 支持 `tools(...)`，`ephemeral_image` 专用于生图。
- Claude Code 返回 `subtype=success` 且 `is_error=true` 时，任务失败。读取错误类别、用量和可得的额度窗口，区分未登录、余额不足、额度耗尽和临时限流。
- Codex 受限任务在 `auth_mode=api_key` 时使用临时 `CODEX_HOME`。建线程前通过 `account/login/start` 登录并核对 `apiKey` 回执。登录失败时不发送正文或图片，结束后清理临时目录。
- `ToolDefinition` 的名称必须唯一，参数定义须为对象类型。通过 [Codex App Server](https://developers.openai.com/codex/app-server/) 单轮 `outputSchema` 限制提案，成功时从 `result.getToolCalls()` 读取本地 ID、名称和 JSON 对象字符串。库检查名称和 JSON 完整性，宿主按工具定义校验参数值、确认权限并执行。提案不会注册为 CLI 内置工具。
- 取消单次 API 流使用 `ModelStream.close()`，CLI 用 `agent.interrupt(runId)`。保留发起请求时的客户端引用。断流先核对派发证据和用量，OpenAI 与 Anthropic 的 `getRequestId()` 在响应头可得时保留。Token 缺失记未知。关闭重试须将 `common.max_retries` 设为 0。

### 调用结果与兼容性
- 同一目录中重复型号的能力取更严格的声明，`contextWindowTokens()` 保存可得的上下文窗口。将选中的模型信息传入请求，`supportsFastMode()` 明确为 false 时拒绝等效的快速等级和原生选项。
- Fast 独立于思考档位。Anthropic Messages 在支持的模型上使用 `speed=fast/standard`，Gemini Developer API 使用 `serviceTier=priority/standard`。按回执判断实际等级，缺少回执时保留未知，禁止据此重发。
- 工具增量仅用于展示。只在正常终态使用校验通过的整组调用。截断、过滤时调用集合为空，非法标识、参数或流式快照冲突可触发 `PROVIDER_ERROR`。`getIdSource()` 为 `local` 的标识仅用于本地关联。
- 从 `result.getExecution()` 或错误信息的对应字段读取派发状态、失败确认、终止原因、计量和实际等级。默认序列化保留原格式，持久化这些证据时须单独提取。断流、存在输出或用量时，先核对实际执行情况再决定是否重试。

## 查询模型与可选档位
启用 `agents.claude_code` 后可调用 `llm.listModels("cli", "claude_code", "current_account")`。省略最后一个参数时使用隔离配置。只有显式指定 `current_account` 才读取本机 CLI 用户配置。探测在临时工作目录执行，仅发送模型列表、当前设置和初始化控制请求，不发送聊天消息。查询超时上限为 15 秒。

结果按具体版本去重，包含 displayName、aliases、isDefault、declaredEfforts。档位未声明时返回空值，明确不支持时返回空列表。档位表示 CLI 声明，调用时仍需核验权限与适配器支持。旧版明确拒绝控制请求时优先读取当前设置，其次读取帮助示例。降级目录均标为 `partial`，示例不能证明调用权限。

同一入口支持 CLI `codex` 和已启用的 API 实例。例如 `llm.listModels("api", "openai")`。API 按配置地址和协议分页读取，拒绝重定向。Codex 通过 `model/list` 读取版本、默认档位、档位描述和服务等级。`listModelsAll` 分来源报告失败，遇到重复游标或后页异常时保留已读结果和原因。重载会使旧查询结果失效，刷新不改当前选择。

`refreshModels` 对同一客户端、配置、来源和作用域的并发查询只发起一次探测。查询结束后不缓存结果。用 `getModel` 按具体 ID、别名或 `default` 选择模型。`getModelCapabilities` 额外接受宿主允许的档位列表，仅缩小可选范围。缺少能力声明时保留默认，不自行补全。以下片段只组装请求，`workspace` 为已有工作目录。

```java
ModelCatalog catalog = llm.refreshModels("cli", "claude_code", "current_account");
ModelInfo model = catalog.getModelCapabilities("opus", List.of("low", "medium", "high", "xhigh"));

if (model != null && model.selectableEfforts() != null && model.selectableEfforts().contains("xhigh")) {
	AgentRequest request = AgentRequest.builder()
		.agent("claude_code")
		.prompt("检查当前目录中的测试覆盖范围")
		.workingDirectory(workspace)
		.model(model.id())
		.modelInfo(model)
		.reasoning(Reasoning.builder().effort(ReasoningEffort.XHIGH).includeContent(true).build())
		.build();
}
```

### 分页与配置重载
下面的例子使用已启用的 Anthropic 实例。`limit` 控制上游单页数量，范围为 1 至 1000。`maxPages` 控制本次最多读取的页数，默认及上限均为 64。达到上限且还有下一页时，返回 `partial`、`page_limit` 和可续查的游标。仅在来源、实例和范围一致时复用游标。刷新合并时会区分所有查询选项。

```java
CatalogOptions options = new CatalogOptions("models", null, 50, 1, false, 8.0);
ModelCatalog page = llm.refreshModels("api", "anthropic", "isolated", options);
if (llm.isCatalogCurrent(page) && page.nextCursor() != null) {
    CatalogOptions next = new CatalogOptions("models", page.nextCursor(), 50, 1, false, 8.0);
    ModelCatalog second = llm.listModels("api", "anthropic", "isolated", next);
}
```

可用 `source` 限定来源，API 用 `models`，Codex 用 `model/list`，Claude Code 用 `list_models`。指定来源时不接受其他来源的降级结果。`includeHidden` 默认关闭，开启后仍会过滤已退役型号。Claude Code 不支持游标、每页数量和隐藏项选项。超时单位为秒，CLI 保留 15 秒上限。

目录的 `observedAt()` 是本次查询结束时的 Unix 秒。`isCatalogCurrent` 只检查本客户端配置是否仍有效，账号实时权限需另行核验。`ModelRequest` 和 `AgentRequest` 都可以携带 `modelInfo`。即使厂商没有声明档位，查询能力时传入的宿主限制也会生效。传入目录返回的原始对象，重载后重新查询。目录绑定、观测时间和续传消息的本地关联不会随 JSON 传递。

### 思考参数与内容
将 `modelInfo` 和请求一起传入可校验模型、声明档位和宿主限制。更换账号、模型或地址后重新查询。手填 ID 且没有目录信息时只做适配器校验。缺省档位不发送。只有模型与适配器都支持时，才能用 `none` 显式关闭。Claude Code 的 `ultracode` 单独传布尔值，开启要求 `xhigh`，退出传 false。Codex 支持声明中的 `ultra` 和 `persistent`。Codex 与 OpenAI Responses 的 `summaryMode` 可单独请求公开摘要。预算必须为正整数，不能和档位或同名原生参数同时传入。

Agent 默认不返回思考内容。打开 `includeContent` 后按顺序消费 `reasoning_started`、`reasoning_delta` 和 `reasoning_completed`。用运行 ID 和段 ID 关联，正文与 `reasoningParts` 分开。父工具 ID 只标识调用关系。完整结果直接读取 `reasoningParts`，无需开启事件收集。

API 响应仍保留原始协议片段。同一对话的工具续传使用 `continuation` 并传入原提供商实例名。展示只读 `response.getReasoningParts(true)`，其中不含签名和脱敏块。关闭展示时不要渲染思考增量、协议片段或原始事件。不要跨账号、地址或会话复用上下文。

`Reasoning` 的 `fast` 与 `serviceTier` 只能指定一项。Claude Code 的快速模式与 Ultracode 共同写入一次设置。Codex 优先使用目录声明的 `fast` 或 `priority`，关闭时使用 `default`。OpenAI 在未声明快速等级时使用 `priority`。未指定时不主动切换，启用前应核对服务价格和账号能力。Responses 不接受 `summaryMode=none`，关闭摘要时省略该字段并关闭内容选项。

续传辅助方法保留签名和片段顺序。Anthropic 与 Gemini 思考片段缺少签名，或 Responses 思考片段缺少条目标识时，返回 `CONFIG_INVALID`。旧配置创建的续传消息不能交给重载后的客户端。

### 缓存写入与耗时
Anthropic 和 Claude Code 的原生用量对象提供 `getCacheWriteTokens()`，默认契约 JSON 保留原字段。输入已包含缓存读取与写入。普通输入 10、读取 30、写入 20 时，输入为 60，输出 4 时总计 64。缺失值保持未知。

Agent 汇总结果的 `getFirstTextMs()`、`getReasoningMs()`、`getElapsedMs()` 分别表示从开始收集到首段助手正文、可观察的思考段合计和本地收集总耗时，单位均为毫秒。重叠的思考段只计一次。未收到对应事件时，该指标保持未知。耗时包含本地等待，不能用于推算计费用量。

### 额度与恢复
`llm.getQuota("cli", "codex", "current_account")` 只在 CLI 已有会话模式下读取当前 Codex 账户。`refreshQuota` 重新查询，`listQuotas` 保留各来源的成功结果和错误。无查询协议时返回 `unknown`。余额为字符串，`credits` 不能换算为货币。

每次运行创建一个 `watchQuota` 观察器。将 `rate_limit_event` 或 `account/rateLimits/updated` 原始事件的 payload 与当前模型传给 `observe`。返回值是去重后的变更名列表，`quota_updated`、`quota_warning`、`quota_exhausted`、`availability_changed` 独立于运行终态。仅处理实际收到的事件。读取观察器的 `snapshot` 后用 `getAvailability` 判断对应型号。5 小时为 300 分钟，周额度为 10080 分钟。时间使用 Unix 秒。多个阻塞取最晚恢复时间，有缺失时保持未知。预警允许继续，超额状态只读。

错误保留原有分类和厂商码。`Recovery.from(error.getErrorInfo(), true)` 中的布尔参数表示已有输出或工具副作用，此时禁止自动重放。OpenAI 协议的普通 429 按 `max_retries` 有限重试，`Retry-After` 可用秒数或 HTTP 日期，超过 60 秒时直接交给调用方。登录失效、余额和预算问题分别按恢复动作处理。

OpenAI 流内失败和目录失败会核对结构化额度错误码。收到用量耗尽信号后优先读取窗口和实际重置时间，只有错误文本时不推算时间。不同模型和限额标识的窗口分别保留。持续处于预警区间只更新用量，状态变化时才再次通知预警或耗尽。

## 依赖版本
| 依赖 | 版本 |
| --- | --- |
| Java（编译目标 `maven.compiler.release`） | 17 |
| `com.openai:openai-java` | 4.105.0 |
| `com.anthropic:anthropic-java` | 3.8.0 |
| `com.google.genai:google-genai` | 2.3.0 |
| `com.fasterxml.jackson.core:jackson-databind` | 2.23.0 |
| `com.fasterxml.jackson.dataformat:jackson-dataformat-yaml` | 2.23.0 |
| `org.slf4j:slf4j-api` | 2.0.20 |
| `org.apache.maven.plugins:maven-compiler-plugin` | 3.16.0 |
| `org.apache.maven.plugins:maven-surefire-plugin` | 3.6.1 |

本库只依赖 SLF4J 接口，日志绑定（如 Logback）由使用方提供；没有绑定时 SLF4J 输出一次提示并静默丢弃日志。

## 已知限制
- Anthropic 已弃用 `temperature`，`anthropic-java` 3.8.0 的 `MessageCreateParams` 也没有该字段：请求设置 `temperature` 时报 `SDK_UNSUPPORTED_FEATURE`，确需传入可通过 `providerOptions` 透传。
- Gemini Java SDK 不支持单独设置连接超时，`connect_timeout_seconds` 对 Gemini 不生效；重试次数按 `attempts = max_retries + 1` 映射（`attempts` 含首次请求）。
- Gemini 的 URL 图片必须带 MIME 类型，`ContentPart.imageUrl` 不带 `mimeType`，本库按扩展名（png / jpg / jpeg / gif / webp）推断，推断不了时报 `CONFIG_INVALID`，此时请改用 `ContentPart.imageBase64`。
- Chat Completions 的输出上限映射为 `max_completion_tokens`；兼容端点只认 `max_tokens` 时请经 `providerOptions` 传入。
- Chat Completions 没有请求思考内容的参数，`includeContent=true` 报 `SDK_UNSUPPORTED_FEATURE`；`openai-java` 4.105.0 的消息与 chunk 没有 `reasoning_content` 字段，本库从附加属性中读取兼容端点（如 DeepSeek）返回的 `reasoning_content`，回传时经附加属性写入 assistant 消息。
- OpenAI Responses 的多段思考摘要合并为一段（以空行连接），回传时作为一段 summary 发送；`reasoning_text` 类型的思考内容不映射。
- Gemini Java SDK 的 `inlineData.data` 为 `byte[]`，文件 base64 在本地解码后再由 SDK 编码，非法 base64 报 `CONFIG_INVALID`。
- OpenAI（Responses 与 Chat Completions）的 base64 文件必须传入非空 `filename`，缺失时在发出请求前报 `CONFIG_INVALID`（流式以 `error` 事件结束），本地不补默认文件名；厂商对不带 `filename` 的 `file_data` 返回 400。
- Anthropic 的 `text/plain` 文件只能经 `fileId` 使用，base64 纯文本请改用 `text` 片段。
- Gemini 图片生成不支持蒙版、部分图片（`partialImages`）、指定输出格式与压缩率、`size` / `quality` / `background`，也不支持 URL 输入图片；`google-genai` 2.3.0 的 `ImageConfig` 虽有 `outputMimeType` 等字段，本库按设计不映射。Gemini 不支持原生多张，由库内循环完成。
- OpenAI Images API 编辑多张图片时，SDK 以同一个 multipart 字段上传图片列表，各图使用第一张图片的 MIME 类型。
- 图片生成不使用配置中的 `native_options`，厂商原生参数请经请求的 `providerOptions` 传入。
- Embeddings 不使用配置中的 `native_options`；Gemini 的 `usage.inputTokens` 固定为 `null`（Go SDK 不提供该字段，为保持四语言一致不映射）。
- Claude Code 走 `claude -p` 子进程，不支持运行中审批回调，中断即结束子进程；本机 `claude -p --help` 没有 `--max-turns` 时，`max_turns` 选项报 `SDK_UNSUPPORTED_FEATURE`。Claude Code 不提供文件变更事件，不发出 `file_changed`。
- Codex 没有成本数据，`AgentUsage.costUsd` 为 `null`。
- Java 无法为子进程创建独立进程组，超时或取消时通过 `ProcessHandle.descendants()` 逐个结束子进程及其后代。

## 示例
| 示例 | 用途 |
| --- | --- |
| `TextGenerationExample` | 普通文本生成，参数为 Provider 实例名（默认 `openai`） |
| `StreamingGenerationExample` | 流式生成，参数为 Provider 实例名（默认 `anthropic`） |
| `CodingAgentExample` | Coding Agent 流式执行与审批处理，参数为 Agent 名（默认 `codex`）与工作目录 |
| `ProviderSwitchExample` | 同时配置官方 OpenAI 与本地 vLLM 兼容端点并按实例名切换 |
| `DatabaseConfigProviderExample` | 把配置表映射为 `ConfigProvider` 并演示 `reload()` |
| `ImageGenerationExample` | 文生图并把图片保存到文件，参数为 Provider 实例名（默认 `openai`）与输出目录（默认 `generated-images`） |
| `EmbeddingExample` | 对两条中文文本生成向量并打印维度与输入 token，参数为 Provider 实例名（默认 `openai`） |
| `ReasoningExample` | 开启思考并按顺序打印思考内容、正文与 reasoning token，参数为 Provider 实例名（默认 `anthropic`） |
| `FileInputExample` | 以 base64 发送本地 PDF 并要求一句话概括，参数为本地 PDF 路径（必填）与 Provider 实例名（默认 `openai`） |
| `PromptCachingExample` | 在长 system 文本上设置缓存断点并连续请求两次，打印输入 token 与缓存命中 token，参数为 Provider 实例名（默认 `anthropic`） |

先安装库，再编译示例并导出运行时类路径：
```bash
mvn -q install
mvn -q -f examples/pom.xml compile dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
```

在 `java/` 目录下运行任一示例（其余示例替换类名即可），示例从当前目录的 `common-llm.yaml` 读取配置：
```bash
java -cp "examples/target/classes:$(cat examples/target/classpath.txt)" io.github.charleshyf.commonllm.examples.TextGenerationExample openai
```

## 许可证
本项目基于 [MIT License](../LICENSE) 开源。
