<h1 align="center">common-llm for TypeScript</h1>
<p align="center">面向 Node.js 服务端的模型 API 与 Coding Agent 统一调用库</p>

<div align="center">

![Node.js](https://img.shields.io/badge/Node.js-22%2B-339933) ![TypeScript](https://img.shields.io/badge/TypeScript-7.0.2-3178C6) ![version](https://img.shields.io/badge/version-1.0.2-blue) ![module](https://img.shields.io/badge/module-ESM%20%7C%20CJS-informational) ![pnpm](https://img.shields.io/badge/pnpm-11-F69220) ![License](https://img.shields.io/badge/License-MIT-green)

</div>

## 介绍
`@charleshyf/common-llm` 用同一套请求、响应、事件与错误结构调用 OpenAI、Anthropic、Gemini 三家模型 API，以及 Claude Code、Codex 两个 Coding Agent，模型 API 和常规 Agent 调用使用官方 SDK，受限任务直接使用 CLI 协议。业务代码只依赖统一的 `ModelRequest` / `AgentRequest` 契约，切换厂商或实例只改配置。它是一个嵌入业务进程的库，不是 HTTP 网关，也不做自动模型路由、成本优化或 Agent 编排。

## 特性
- [查询模型与可选档位](#查询模型与可选档位) 使用 `listModels` 获取 CLI 和 API 的模型版本、别名和默认项。
- [思考参数与内容](#思考参数与内容) 按型号选择思考档位，单独读取公开思考片段。
- [额度与恢复](#额度与恢复) 区分 5 小时限额、周额度、余额不足与普通限流。
- 模型 API：OpenAI Responses 与 Chat Completions、Anthropic Messages、Gemini generateContent；支持非流式与流式、工具调用、结构化输出、图片输入、文件输入、思考（reasoning）参数与思考内容回传、Anthropic 显式缓存断点（prompt caching）。
- 图片生成：OpenAI（Images API 或 Responses `image_generation` 工具，可配置）与 Gemini（generateContent 原生出图）；支持文生图、图生图、蒙版、流式部分图片与多张生成。
- Embeddings：OpenAI（`embeddings.create`）与 Gemini（`embedContent`）的文本向量化，支持批量输入、输出维度与 Gemini 任务类型。
- Coding Agent：Claude Code（`@anthropic-ai/claude-agent-sdk`）与 Codex（`@openai/codex-sdk`）；支持 run、流式事件、会话恢复、中断、审批回调（Claude Code）。
- 配置：YAML / JSON 文件、`${ENV}` 引用、注入 `ConfigProvider`、运行时覆盖，按字段合并；`reload()` 失败时保留旧配置。
- 错误分类：19 个统一分类，携带 `retriable`、`statusCode`、`vendorCode`、`requestId`。
- 可观测性：可注入 logger 与 traceId / runId 生成器，所有事件带同一 traceId；默认不输出日志，日志不含 prompt 与密钥。
- 安全默认值：审批默认拒绝，Codex 默认 `workspace-write` 沙箱且关闭网络，子进程只继承白名单环境变量，配置与错误序列化时密钥输出 `***`。

## 环境要求
- Node.js 22 及以上，仅支持服务端运行。
- 构建需要 pnpm（开发验证环境为 Node 24.16.0、pnpm 11.10.0）。
- Coding Agent 需要本机安装对应 CLI：Claude Code 2.1.325 及以上、Codex 0.169.0 及以上，默认在 `PATH` 中查找 `claude` / `codex`。
- 未安装 CLI 时模型 API 照常可用，只有调用对应 Agent 时才会报 `CLI_NOT_FOUND`。

## 安装
发布版本 v1.0.2

包暂未发布到 npm，构建产物 `dist/` 也不进仓库，因此通过复制源码目录安装：

```bash
# 1. 复制本目录到你的项目
cp -R common-llm/typescript your-project/vendor/common-llm

# 2. 安装依赖并构建
cd your-project/vendor/common-llm
pnpm install
pnpm run build

# 3. 在你的项目中以本地路径引用
cd your-project
pnpm add file:./vendor/common-llm
```

`pnpm-workspace.yaml` 中的 `allowBuilds` 允许 esbuild 执行安装脚本，构建时需要保留。包同时提供 ESM 与 CJS 入口：

```ts
import { CommonLlm } from "@charleshyf/common-llm";
```

```js
const { CommonLlm } = require("@charleshyf/common-llm");
```

## 快速开始
在工作目录创建 `common-llm.yaml`：

```yaml
providers:
  openai:
    enabled: true
    api_key: ${OPENAI_API_KEY}
    default_model: ${OPENAI_MODEL}
```

调用一次文本生成：

```ts
import { CommonLlm } from "@charleshyf/common-llm";

const llm = await CommonLlm.create();

const response = await llm.generate({
	provider: "openai",
	messages: [
		{
			role: "user",
			content: [
				{
					type: "text",
					text: "用一句话介绍上海",
				},
			],
		},
	],
});

console.log(response.text);
console.log(response.usage);
await llm.close();
```

```bash
export OPENAI_API_KEY=sk-...
export OPENAI_MODEL=<模型名>
node quickstart.ts
```

## 使用说明
### 文本生成
`generate()` 返回 `ModelResponse`。`system` 消息会分别映射为 OpenAI `instructions`、Anthropic `system`、Gemini `systemInstruction`，多个 system text 片段在 Anthropic `system` 中按顺序各为一个 text 块（`system` 一律为数组），在 Gemini `systemInstruction` 中各为一个 part，在 OpenAI Responses 中以 `\n\n` 连接为 `instructions` 字符串；Chat Completions 中每条 system 消息保留为一条 system 角色消息，content 为该消息全部 text 片段直接拼接的字符串；空字符串的 system text 片段一律跳过，跳过后没有非空文本时不发送对应字段，空字符串片段带 `cacheControl` 报 `CONFIG_INVALID`；`model` 缺省时取配置的 `default_model`。

```ts
import { CommonLlm } from "@charleshyf/common-llm";

const llm = await CommonLlm.create();

const response = await llm.generate({
	provider: "anthropic",
	model: "claude-model-name",
	maxOutputTokens: 1024,
	timeoutSeconds: 60,
	traceId: "order-42",
	messages: [
		{
			role: "system",
			content: [
				{
					type: "text",
					text: "你是简洁的助手",
				},
			],
		},

		{
			role: "user",
			content: [
				{
					type: "text",
					text: "总结这段话",
				},
			],
		},
	],
});

console.log(response.text, response.finishReason, response.requestId);
await llm.close();
```

Anthropic 的 `max_tokens` 是必填参数：请求未传 `maxOutputTokens` 时取配置 `native_options.max_tokens`，两者都没有报 `CONFIG_INVALID`。

### 流式输出
`stream()` 返回 `AsyncIterable<ModelEvent>`，事件依次为 `started`、`text_delta` / `reasoning_delta` / `tool_call_delta`、`usage`（厂商返回过用量时才有），最后以 `completed` 或 `error` 中的一个结束。提前 `break` 会关闭底层流；传入 `AbortSignal` 可取消，取消后以 `CANCELLED` 错误事件结束。

```ts
import { CommonLlm } from "@charleshyf/common-llm";

const llm = await CommonLlm.create();
const controller = new AbortController();

for await (const event of llm.stream({
	provider: "gemini",
	messages: [
		{
			role: "user",
			content: [
				{
					type: "text",
					text: "写一首四行短诗",
				},
			],
		},
	],
}, {
	signal: controller.signal,
})) {
	if (event.type === "text_delta") {
		process.stdout.write(event.text);
	} else if (event.type === "completed") {
		console.log("\n", event.response.usage);
	} else if (event.type === "error") {
		console.error(event.error.category, event.error.message);
	}
}

await llm.close();
```

### 工具调用
工具参数用 JSON Schema 描述；`toolChoice` 取 `auto` / `none` / `required` 或指定工具。模型返回的工具调用在 `response.toolCalls` 中，`arguments` 是 JSON 字符串。执行工具后把结果作为 `tool` 消息传回：

```ts
import { CommonLlm } from "@charleshyf/common-llm";

import type { Message, ToolDefinition } from "@charleshyf/common-llm";

const llm = await CommonLlm.create();
const tools: ToolDefinition[] = [
	{
		name: "get_weather",
		description: "查询城市天气",
		parameters: {
			type: "object",
			properties: {
				city: {
					type: "string",
				},
			},
			required: [
				"city",
			],
		},
	},
];
const messages: Message[] = [
	{
		role: "user",
		content: [
			{
				type: "text",
				text: "上海今天天气如何",
			},
		],
	},
];

const first = await llm.generate({
	provider: "openai",
	messages,
	tools,
	toolChoice: {
		type: "auto",
	},
});

for (const toolCall of first.toolCalls) {
	const toolArguments = JSON.parse(toolCall.arguments) as {
		city: string;
	};

	messages.push({
		role: "assistant",
		content: [
			{
				type: "tool_call",
				id: toolCall.id,
				name: toolCall.name,
				arguments: toolCall.arguments,
			},
		],
	});
	messages.push({
		role: "tool",
		content: [
			{
				type: "tool_result",
				toolCallId: toolCall.id,
				content: `${toolArguments.city}：晴，18 到 25 度`,
			},
		],
	});
}

const final = await llm.generate({
	provider: "openai",
	messages,
	tools,
});

console.log(final.text);
await llm.close();
```

### 结构化输出
`responseFormat` 设为 `json_schema` 后，模型按 schema 输出 JSON 文本，映射为 OpenAI `text.format` / `response_format`、Anthropic `output_config.format`、Gemini `responseJsonSchema`：

```ts
import { CommonLlm } from "@charleshyf/common-llm";

const llm = await CommonLlm.create();

const response = await llm.generate({
	provider: "openai",
	messages: [
		{
			role: "user",
			content: [
				{
					type: "text",
					text: "提取：张三，32 岁",
				},
			],
		},
	],
	responseFormat: {
		type: "json_schema",
		name: "person",
		strict: true,
		schema: {
			type: "object",
			properties: {
				name: {
					type: "string",
				},
				age: {
					type: "integer",
				},
			},
			required: [
				"name",
				"age",
			],
			additionalProperties: false,
		},
	},
});

const person = JSON.parse(response.text) as {
	name: string;
	age: number;
};

console.log(person.name, person.age);
await llm.close();
```

### 思考（reasoning）
`reasoning` 控制模型的思考强度与是否返回思考内容，基础字段包括 `effort`（`none` / `minimal` / `low` / `medium` / `high` / `xhigh` / `max`）、`budgetTokens`（思考 token 预算）、`includeContent`（要求厂商返回思考摘要或思考文本）。`effort` 与 `budgetTokens` 只能二选一；`effort: "none"` 不能与 `includeContent: true` 同时使用；`budgetTokens` 必须为正整数；以上情况报 `CONFIG_INVALID`。未设置任何字段时不发送思考参数，由厂商默认决定。

| 字段 | OpenAI Responses | OpenAI Chat Completions | Anthropic | Gemini |
|---|---|---|---|---|
| `effort` | `reasoning.effort` | `reasoning_effort` | `none` 为 `thinking.type=disabled`；`low` / `medium` / `high` / `xhigh` / `max` 写入 `output_config.effort`；`minimal` 不支持 | `none` 为 `thinkingBudget=0`；`xhigh`、`max` 不支持，其余为大写的 `thinkingLevel` |
| `budgetTokens` | 不支持 | 不支持 | `thinking.type=enabled` + `budget_tokens` | `thinkingConfig.thinkingBudget` |
| `includeContent: true` | `reasoning.summary=auto` | 不支持 | `thinking.display=summarized`，没有 `thinking` 时使用 `adaptive` | `thinkingConfig.includeThoughts=true` |

"不支持" 的组合报 `SDK_UNSUPPORTED_FEATURE`，不会就近替换为其他取值。OpenAI、Anthropic 还可通过 `effort` 传入 `xhigh`、`max`，可用性取决于实际模型。

厂商返回的思考内容以 `reasoning` 片段出现在 `response.contentParts` 中，按厂商原始顺序排列，字段为 `id`（只有 OpenAI Responses 非空）、`text`（思考摘要或思考文本，厂商不返回时为 `null`）、`signature`（厂商签名或加密内容）、`redacted`（Anthropic 已脱敏的思考块为 `true`）。`response.text` 与 `response.toolCalls` 不包含思考内容；流式时思考文本以 `reasoning_delta` 事件发出，签名与 `id` 只在 `completed.response` 中。

开启思考后做多轮工具调用时，把上一轮的 `contentParts` 原样作为 assistant 消息传回，本库按原顺序把 `reasoning` 片段还原为厂商需要的格式；缺少回传所需数据（如 OpenAI Responses 缺 `id`、Anthropic 缺 `signature`）的片段会被跳过：

```ts
import { CommonLlm } from "@charleshyf/common-llm";

import type { Message, ToolDefinition } from "@charleshyf/common-llm";

const llm = await CommonLlm.create();
const tools: ToolDefinition[] = [
	{
		name: "get_weather",
		description: "查询城市天气",
		parameters: {
			type: "object",
			properties: {
				city: {
					type: "string",
				},
			},
			required: [
				"city",
			],
		},
	},
];
const messages: Message[] = [
	{
		role: "user",
		content: [
			{
				type: "text",
				text: "上海今天天气如何",
			},
		],
	},
];

const first = await llm.generate({
	provider: "anthropic",
	maxOutputTokens: 4096,
	messages,
	tools,
	reasoning: {
		effort: "medium",
		includeContent: true,
	},
});

for (const part of first.contentParts) {
	if (part.type === "reasoning" && part.text !== null) {
		console.log("思考摘要：", part.text);
	}
}

messages.push({
	role: "assistant",
	content: first.contentParts,
});

for (const toolCall of first.toolCalls) {
	messages.push({
		role: "tool",
		content: [
			{
				type: "tool_result",
				toolCallId: toolCall.id,
				content: "晴，18 到 25 度",
			},
		],
	});
}

const final = await llm.generate({
	provider: "anthropic",
	maxOutputTokens: 4096,
	messages,
	tools,
	reasoning: {
		effort: "medium",
		includeContent: true,
	},
});

console.log(final.text, final.usage.reasoningTokens);
await llm.close();
```

`usage.reasoningTokens` 取厂商的思考 token 数：OpenAI 为 `reasoning_tokens`，Anthropic 为 `output_tokens_details.thinking_tokens`，Gemini 为 `thoughtsTokenCount`，厂商未返回时为 `null`。四个 Provider 的 `supports("reasoning")` 均为 `true`。

### 图片输入
`image` 片段二选一：`url`，或 `base64` 加 `mimeType`。

```ts
import { readFile } from "node:fs/promises";

import { CommonLlm } from "@charleshyf/common-llm";

const llm = await CommonLlm.create();
const imageBase64 = (await readFile("chart.png")).toString("base64");

const response = await llm.generate({
	provider: "anthropic",
	maxOutputTokens: 1024,
	messages: [
		{
			role: "user",
			content: [
				{
					type: "text",
					text: "描述这两张图",
				},

				{
					type: "image",
					base64: imageBase64,
					mimeType: "image/png",
				},

				{
					type: "image",
					url: "https://example.com/photo.jpg",
				},
			],
		},
	],
});

console.log(response.text);
await llm.close();
```

### 文件输入
`file` 片段只能放在 user 消息中，`mimeType` 必填，`base64`（不带 `data:` 前缀的标准 base64）、`url`、`fileId` 三选一，`filename` 可选，违反时报 `CONFIG_INVALID`。本库不上传文件、不下载 URL、不转换格式；`fileId` 由调用方经 `nativeClient()` 上传后传入，Gemini 传 Files API 返回的 `File.uri`（不是 `name`）。四个 Provider 的 `supports("file_input")` 均为 `true`：

```ts
import { readFile } from "node:fs/promises";

import { CommonLlm } from "@charleshyf/common-llm";

const llm = await CommonLlm.create();
const fileBase64 = (await readFile("weather-report.pdf")).toString("base64");

const response = await llm.generate({
	provider: "openai",
	messages: [
		{
			role: "user",
			content: [
				{
					type: "file",
					mimeType: "application/pdf",
					base64: fileBase64,
					filename: "weather-report.pdf",
				},

				{
					type: "text",
					text: "总结这份文件",
				},
			],
		},
	],
});

console.log(response.text);
await llm.close();
```

| Provider | `base64` | `url` | `fileId` | `filename` |
|---|---|---|---|---|
| OpenAI Responses | `input_file.file_data`（data URL） | `input_file.file_url` | `input_file.file_id` | 只在 `base64` 时发送且必须非空 |
| OpenAI Chat Completions | `file.file_data`（data URL），只接受 `application/pdf` | 不支持 | `file.file_id`，只接受 `application/pdf` | 只在 `base64` 时发送且必须非空 |
| Anthropic | `document` 块 base64 来源，只接受 `application/pdf` | `document` 块 url 来源，只接受 `application/pdf` | `document` 块 file 来源，接受 `application/pdf` 与 `text/plain`，不发送 beta 头 | 不发送 |
| Gemini | `inlineData`，`mimeType` 不拦截 | `fileData.fileUri`，`mimeType` 不拦截 | `fileData.fileUri`，`mimeType` 不拦截 | 不发送 |

"不支持" 的来源或不在白名单内的 `mimeType` 报 `SDK_UNSUPPORTED_FEATURE`（流式以 `error` 事件结束），不发出请求；OpenAI Responses 与 Gemini 不在本地拦截 `mimeType`，由厂商返回错误。OpenAI（Responses 与 Chat Completions）的 `base64` 来源必须传入非空 `filename`，否则在发出请求前报 `CONFIG_INVALID`（流式以 `error` 事件结束）。响应的 `contentParts` 不含 `file` 片段。

### Prompt caching
`text`、`image`、`file`、`tool_call`、`tool_result` 片段与 `ToolDefinition` 可设置 `cacheControl: { type: "ephemeral", ttl?: "5m" | "1h" }` 作为缓存断点，只有 Anthropic 实例的 `supports("prompt_caching")` 为 `true`：

```ts
import { CommonLlm } from "@charleshyf/common-llm";

const llm = await CommonLlm.create();

const response = await llm.generate({
	provider: "anthropic",
	messages: [
		{
			role: "system",
			content: [
				{
					type: "text",
					text: "你是天气助手",
				},

				{
					type: "text",
					text: "以下是上海近十年的逐日气象记录，供后续问题引用。",
					cacheControl: {
						type: "ephemeral",
						ttl: "1h",
					},
				},
			],
		},

		{
			role: "user",
			content: [
				{
					type: "text",
					text: "今天适合户外跑步吗",
				},
			],
		},
	],
});

console.log(response.usage.cachedInputTokens);
await llm.close();
```

- `type` 只允许 `ephemeral`，`ttl` 只允许 `5m` / `1h`，`reasoning` 片段上出现 `cacheControl` 时报 `CONFIG_INVALID`；`cacheControl` 缺省或为 `null` 表示不设断点。
- Anthropic：断点映射为同一位置块（`text`、`image`、`document`、`tool_use`、`tool_result`、`tools[]`）的 `cache_control`，`ttl` 缺省时不发送，不发送 beta 头。`system` 一律为逐片段的 text 块数组（块之间不加分隔符），带断点的片段对应块加 `cache_control`；system 中带断点的 image 片段报 `SDK_UNSUPPORTED_FEATURE`。
- OpenAI（两种协议）与 Gemini 不支持显式断点，任一片段或工具带非 `null` 的 `cacheControl` 时报 `SDK_UNSUPPORTED_FEATURE`（流式以 `error` 事件结束），不发出请求。
- 断点数量上限、`1h` 须位于 `5m` 之前、最小缓存长度等厂商规则不在本地校验；缓存命中经 `usage.cachedInputTokens` 返回。Anthropic 自动缓存（顶层 `cache_control`）可经 `providerOptions` 透传。

### 图片生成
图片生成走独立的 `generateImage()` / `streamImage()`，也可以用 `llm.image(provider)` 取得 `ImageClient`。支持的实例类型与路径：

| 路径 | 配置 | 调用方式 |
|---|---|---|
| OpenAI Images API | `type: openai`，`image_api: images`（默认） | `images.generate`；有输入图片时 `images.edit` |
| OpenAI Responses | `type: openai`，`image_api: responses` | `responses.create` 加 `image_generation` 工具，`default_model` 作为对话模型 |
| Gemini | `type: gemini` | `models.generateContent`，`responseModalities: ["TEXT", "IMAGE"]` |

Anthropic 没有图片生成能力，调用时报 `SDK_UNSUPPORTED_FEATURE`。图片模型名来自请求的 `model` 或配置的 `default_image_model`，两者都没有报 `CONFIG_INVALID`：

```yaml
providers:
  openai:
    enabled: true
    api_key: ${OPENAI_API_KEY}
    default_model: ${OPENAI_MODEL}
    default_image_model: ${OPENAI_IMAGE_MODEL}
    image_api: images
    image_timeout_seconds: 300
  gemini:
    enabled: true
    api_key: ${GEMINI_API_KEY}
    default_image_model: ${GEMINI_IMAGE_MODEL}
    image_concurrency: 2
```

文生图，`images[].data` 是图片字节（`Uint8Array`）：

```ts
import { writeFile } from "node:fs/promises";

import { CommonLlm } from "@charleshyf/common-llm";

const llm = await CommonLlm.create();

const response = await llm.generateImage({
	provider: "openai",
	prompt: "一只橘色的猫坐在窗台上，水彩风格",
	size: "1024x1024",
	quality: "low",
	outputFormat: "png",
});

for (const [index, image] of response.images.entries()) {
	await writeFile(`cat-${index}.png`, image.data);
	console.log(image.mimeType, image.revisedPrompt);
}

console.log(response.usage);
await llm.close();
```

图生图与蒙版：传入 `images` 即为图生图，`mask` 只有 OpenAI 支持且需同时提供 `images`。`createImageInputFromFile` 按扩展名识别 MIME 类型（无法识别报 `CONFIG_INVALID`），`createImageInputFromBytes` 从字节构造：

```ts
import { readFile, writeFile } from "node:fs/promises";

import { CommonLlm, createImageInputFromBytes, createImageInputFromFile } from "@charleshyf/common-llm";

const llm = await CommonLlm.create();
const photo = await createImageInputFromFile("room.png");
const mask = createImageInputFromBytes(await readFile("mask.png"), "image/png");

const response = await llm.generateImage({
	provider: "openai",
	prompt: "把沙发换成蓝色",
	images: [
		photo,
	],
	mask,
	background: "opaque",
});

await writeFile("room-edited.png", response.images[0]?.data ?? new Uint8Array());
await llm.close();
```

流式输出：OpenAI 两条路径在 `partialImages` 大于 0 时先发 `partial_image`，每张图完成时发 `image_completed`；Gemini 不产生部分图片。`streamImage()` 不抛异常，以唯一的 `completed` 或 `error` 事件结束：

```ts
import { writeFile } from "node:fs/promises";

import { CommonLlm } from "@charleshyf/common-llm";

const llm = await CommonLlm.create();

for await (const event of llm.streamImage({
	provider: "openai",
	prompt: "雪山下的小木屋",
	partialImages: 2,
})) {
	if (event.type === "partial_image") {
		await writeFile(`partial-${event.imageIndex}-${event.partialIndex}.png`, event.data);
	} else if (event.type === "image_completed") {
		await writeFile(`final-${event.imageIndex}.png`, event.image.data);
	} else if (event.type === "error") {
		console.error(event.error.category, event.error.message);
	}
}

await llm.close();
```

多张生成：OpenAI Images API 原生支持 `n`（1 到 10），一次请求返回多张；Responses 路径与 Gemini 由本库循环调用 `n` 次。循环按配置 `image_concurrency`（默认 1，即串行）并发，结果按调用顺序排列，`usage` 逐项求和（任一次为 `null` 则该项为 `null`），`text` 为各次文字按换行连接；任一次失败则整体失败，不返回已生成的图片，未开始的请求不再发出，进行中的请求被取消。流式时按图片顺序输出事件，`imageIndex` 区分第几张。

各路径支持的参数，表中"否"的字段非空时报 `SDK_UNSUPPORTED_FEATURE`：

| 参数 | OpenAI Images | OpenAI Responses | Gemini |
|---|---|---|---|
| `images`（base64） | 是，最多 16 张 | 是 | 是 |
| `images`（URL） | 否 | 是 | 否 |
| `mask` | 是 | 是（仅 base64） | 否 |
| `n` | 原生（1 到 10） | 库内循环 | 库内循环 |
| `size` / `quality` / `outputFormat` / `outputCompression` / `background` | 是 | 是（作为工具参数） | 否 |
| `partialImages` | 仅 `streamImage` | 仅 `streamImage` | 否（只能为 0） |
| `aspectRatio` / `imageSize` | 否 | 否 | 是 |
| `providerOptions` | 请求体额外字段 | 请求体额外字段 | `httpOptions.extraBody` |

`providerOptions` 与本库已映射的字段重名时报 `CONFIG_INVALID`：Images API 为 `model`、`prompt`、`n`、`size`、`quality`、`output_format`、`output_compression`、`background`、`partial_images`、`stream`、`image`、`mask`；Responses 路径为 `model`、`input`、`tools`、`tool_choice`、`stream`（多轮修改图片可透传 `previous_response_id`）；Gemini 为 `contents`、`generationConfig`。能力可通过 `supports()` 查询：`image_generation`、`image_edit`、`image_mask`、`image_streaming`（部分图片）、`image_multiple`（原生多张）。

需要契约 JSON（图片字节为 base64）时使用 `serializeImageResponse(response)` 与 `serializeImageEvent(event)`。

### Embeddings
文本向量化走独立的 `embed()`，也可以用 `llm.embedding(provider)` 取得 `EmbeddingClient`。`type: openai`（不区分 `api`）的实例调用 `embeddings.create`，`type: gemini` 的实例调用 `embedContent`（发往 `batchEmbedContents`）；Anthropic 没有 embedding 能力，调用时报 `SDK_UNSUPPORTED_FEATURE`。模型名来自请求的 `model` 或配置的 `default_embedding_model`，两者都没有报 `CONFIG_INVALID`；超时沿用实例的 `timeout_seconds`：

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

```ts
import { CommonLlm } from "@charleshyf/common-llm";

const llm = await CommonLlm.create();

const response = await llm.embed({
	provider: "gemini",
	inputs: [
		"上海今天天气如何",

		"北京明天会下雨吗",
	],
	dimensions: 256,
	taskType: "retrieval_query",
});

for (const embedding of response.embeddings) {
	console.log(embedding.index, embedding.vector.length);
}

console.log(response.usage.inputTokens);
await llm.close();
```

`embeddings` 按 `inputs` 顺序排列，`index` 等于对应输入的下标。`inputs` 为空、含空字符串或 `null`、`dimensions` 小于 1 时报 `CONFIG_INVALID`，不发出请求；只含空白的字符串原样发送。厂商自身的上限（如 OpenAI 单次最多 2048 条）不在本地校验，也不自动分批。厂商返回的向量数量或下标与输入不符时报 `PROVIDER_ERROR`（不可重试）。

| 参数 | OpenAI | Gemini |
|---|---|---|
| `inputs` | `input`，单条也以数组发送 | 每条输入对应一个 `requests[]` 项 |
| `dimensions` | `dimensions` | 每个 `requests[]` 项的 `outputDimensionality` |
| `taskType` | 不支持，报 `SDK_UNSUPPORTED_FEATURE` | 转大写写入每个 `requests[]` 项的 `taskType` |
| `providerOptions` | 请求体额外字段，与 `model`、`input`、`dimensions`、`encoding_format` 重名报 `CONFIG_INVALID` | `httpOptions.extraBody`，与 `requests` 重名报 `CONFIG_INVALID` |
| `usage.inputTokens` | `usage.prompt_tokens` | 固定为 `null` |
| `requestId` | 响应头 `x-request-id` | 固定为 `null` |

OpenAI 请求始终显式发送 `encoding_format: "float"`；`taskType` 可选 `retrieval_query`、`retrieval_document`、`semantic_similarity`、`classification`、`clustering`。`embed()` 失败时与 `generate()` 一样抛出 `CommonLlmError`，没有流式接口；`supports("embeddings")` 在 OpenAI 与 Gemini 的 `EmbeddingClient` 上为 `true`，`listProviders()` 对这两类实例列出 `embeddings`。

### 厂商原生参数
未统一的厂商参数用请求级 `providerOptions` 或配置级 `native_options` 透传，两者合并且请求级优先。OpenAI 与 Anthropic 作为请求体的额外字段发送，Gemini 经 `httpOptions.extraBody` 合并进请求体。与本库已映射的字段（如 `model`、`messages`、`tools`）重名时报 `CONFIG_INVALID`，不会静默覆盖。请求设置了 `reasoning` 时，对应的厂商参数（OpenAI Responses 的 `reasoning`、Chat Completions 的 `reasoning_effort`、Anthropic 的 `thinking`）也算已映射字段；未设置时可经 `providerOptions` 自由传入。Anthropic 的 `output_config` 按子键合并：本库写入的 `effort`（来自 `reasoning.effort`）与 `format`（来自 `responseFormat`）与 `providerOptions.output_config` 中的同名子键冲突时报 `CONFIG_INVALID`，其余子键原样合并。

```ts
import { CommonLlm } from "@charleshyf/common-llm";

const llm = await CommonLlm.create();

const response = await llm.generate({
	provider: "anthropic",
	maxOutputTokens: 512,
	messages: [
		{
			role: "user",
			content: [
				{
					type: "text",
					text: "给我三个产品名",
				},
			],
		},
	],
	providerOptions: {
		temperature: 0.8,
		metadata: {
			user_id: "user-001",
		},
	},
});

console.log(response.text);
await llm.close();
```

Anthropic 的 `ModelRequest.temperature` 会报 `SDK_UNSUPPORTED_FEATURE`（见已知限制），确需传递时按上例通过 `providerOptions` 透传。需要返回厂商原始响应时设置 `includeRawResponse: true`，结果在 `response.rawResponse`。

### 多个 Provider 实例
`providers` 的键是实例名，`type` 指定厂商；实例名本身是 `openai` / `anthropic` / `gemini` 时可省略 `type`。`type: openai` 的实例用 `api` 选择协议：`responses`（默认）或 `chat_completions`，后者用于只支持 Chat Completions 的兼容端点：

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
    default_model: ${DEEPSEEK_MODEL}
  local_vllm:
    type: openai
    api: chat_completions
    enabled: true
    api_key: ${LOCAL_VLLM_API_KEY:-none}
    base_url: http://127.0.0.1:8000/v1
    default_model: ${LOCAL_VLLM_MODEL}
```

请求中的 `provider` 填实例名：

```ts
import { CommonLlm } from "@charleshyf/common-llm";

const llm = await CommonLlm.create();

for (const capability of llm.listProviders()) {
	console.log(capability.provider, capability.features);
}

const response = await llm.generate({
	provider: "deepseek",
	messages: [
		{
			role: "user",
			content: [
				{
					type: "text",
					text: "你好",
				},
			],
		},
	],
});

console.log(response.provider, response.text);
console.log(llm.model("deepseek").supports("structured_output"));
await llm.close();
```

兼容端点对工具、结构化输出与 usage 的支持程度不一，本库不做假设：端点返回错误时按错误分类映射，缺失的 usage 字段为 `null`。

### Coding Agent
先在配置中启用 Agent：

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

`run()` 返回汇总后的 `AgentResult`，`runStream()` 逐个返回 `AgentEvent`，`resume()` 按会话 ID 继续，`interrupt()` 中断运行中的 run：

```ts
import { CommonLlm } from "@charleshyf/common-llm";

const llm = await CommonLlm.create();
const codex = llm.agent("codex");

const result = await codex.run({
	agent: "codex",
	prompt: "阅读 README 并总结",
	workingDirectory: "/path/to/repo",
	timeoutSeconds: 300,
});

console.log(result.status, result.finalText, result.usage);

if (result.sessionId) {
	const followUp = await codex.resume(result.sessionId, {
		agent: "codex",
		prompt: "再列出三个改进建议",
	});
	console.log(followUp.finalText);
}

const claude = llm.agent("claude_code");

for await (const event of claude.runStream({
	agent: "claude_code",
	prompt: "检查测试为什么失败",
	allowedTools: [
		"Read",
		"Grep",
	],
	envAllowlist: [
		"NODE_ENV",
	],
})) {
	if (event.type === "started") {
		setTimeout(() => {
			void claude.interrupt(event.runId);
		}, 60_000);
	} else if (event.type === "message" && !event.isDelta) {
		console.log(event.text);
	} else if (event.type === "tool_started") {
		console.log("tool:", event.toolName, event.input);
	}
}

await llm.close();
```

审批处理器只有 Claude Code 支持，作为 `run` / `runStream` 的第二个参数传入，返回 `approve`、`approve_for_session`、`decline` 或 `cancel`；每次审批都会发出 `approval_requested` 事件。未提供处理器时一律拒绝：

```ts
import { CommonLlm } from "@charleshyf/common-llm";

import type { ApprovalHandler } from "@charleshyf/common-llm";

const llm = await CommonLlm.create();
const approvalHandler: ApprovalHandler = async (request) => {
	if (request.toolName === "Read") {
		return "approve";
	}

	return "decline";
};

const result = await llm.agent("claude_code").run({
	agent: "claude_code",
	prompt: "整理 docs 目录",
}, {
	approvalHandler,
});

console.log(result.status);
await llm.close();
```

权限与沙箱默认值：

| 项 | 默认 | 说明 |
|---|---|---|
| Claude Code `permission_mode` | `default` | 本机 CLI 的 `--permission-mode` 取值不含 `default` 时不传该参数；未列入 `allowed_tools` 的写操作与 shell 被拒绝 |
| 审批回调 | 未提供时一律拒绝 | 拒绝的工具调用发出 `approval_requested`（`decision: decline`） |
| Codex `sandbox_mode` | `workspace-write` | 只允许写工作目录；`approvalPolicy` 固定为 `never` |
| Codex 网络访问 | 关闭 | `nativeOptions.networkAccessEnabled: true` 才开启 |
| 子进程环境变量 | `PATH`、`HOME` 等必需变量 | 其余变量需列入 `env_allowlist` / `envAllowlist` |
| `bypassPermissions` / `danger-full-access` | 不使用 | 只在显式指定时使用，并输出 WARN 日志 |

`capabilities()` 返回探测到的可执行文件路径、版本、支持的能力与事件类型；单个客户端同时运行的 run 超过 `max_concurrent_runs` 时报 `RATE_LIMITED`。

### 自定义配置来源
实现 `ConfigProvider` 的 `load()` 即可从数据库、配置中心等来源提供配置，返回的字段会覆盖配置文件中的同名字段。`reload()` 重新执行全部来源的加载与校验，失败时保留旧配置并抛出 `CONFIG_INVALID`：

```ts
import { CommonLlm, isCommonLlmError } from "@charleshyf/common-llm";

import type { CommonLlmConfigInput, ConfigProvider } from "@charleshyf/common-llm";

const configProvider: ConfigProvider = {
	load: async (): Promise<CommonLlmConfigInput> => ({
		providers: {
			openai: {
				enabled: true,
				api_key: process.env.OPENAI_API_KEY ?? "",
				default_model: "model-from-database",
			},
		},
	}),
};

const llm = await CommonLlm.create({
	configProvider,
	overrides: {
		common: {
			log_level: "WARN",
		},
	},
});

try {
	await llm.reload();
} catch (error) {
	if (isCommonLlmError(error)) {
		console.error("reload 失败，继续使用旧配置：", error.message);
	}
}

console.log(JSON.stringify(llm.config));
await llm.close();
```

`CommonLlm.create()` 还接受 `configPath`、`logger`、`idGenerator`、`environment`（替代 `process.env` 用于 `${ENV}` 替换与 Agent 子进程环境）与 `workingDirectory`。内置的 `FileConfigProvider` 也可以直接注入。

### 访问原生客户端
统一接口未覆盖的能力可以通过 `nativeClient()` 直接使用官方 SDK 客户端，返回值类型由具体的 ModelClient 决定：

```ts
import { CommonLlm, OpenAiModelClient } from "@charleshyf/common-llm";

const llm = await CommonLlm.create();
const client = llm.model("openai");

if (client instanceof OpenAiModelClient) {
	const openai = client.nativeClient();
	const models = await openai.models.list();
	console.log(models.data.length);
}

await llm.close();
```

`AnthropicModelClient` 与 `GeminiModelClient` 的 `nativeClient()` 分别返回 `Anthropic` 与 `GoogleGenAI` 实例。

## 配置
配置文件查找顺序：`CommonLlm.create({ configPath })` > 环境变量 `COMMON_LLM_CONFIG` > 当前目录 `common-llm.yaml`，按扩展名识别 `.yaml` / `.yml` / `.json`。都不存在且没有注入其他来源时报 `CONFIG_INVALID`。

优先级从高到低：运行时覆盖（`overrides`）> `ConfigProvider` > 配置文件 > 默认值。合并按字段进行，高优先级来源中出现的字段覆盖低优先级同名字段，未出现的字段保留。

环境变量只通过引用生效，不会自动覆盖任何字段：

| 写法 | 含义 |
|---|---|
| `${NAME}` | 替换为变量值；变量不存在时替换为空字符串 |
| `${NAME:-default}` | 变量不存在或为空时使用 `default` |
| `$${NAME}` | 字面量 `${NAME}`，不替换 |

启用项的 `api_key` 为空时报 `AUTH_MISSING`，错误信息写出缺失的变量名，不写值。

`common` 与 `providers.<实例名>` 常用字段：

| 字段 | 默认 | 说明 |
|---|---|---|
| `common.timeout_seconds` | `120` | 单次模型请求超时 |
| `common.max_retries` | `2` | SDK 内置重试次数，本库不再叠加重试 |
| `common.log_level` | `INFO` | `DEBUG` / `INFO` / `WARN` / `ERROR` |
| `type` | 实例名 | `openai` / `anthropic` / `gemini`，实例名不是三者之一时必填 |
| `api` | `responses` | 仅 `type: openai`：`responses` / `chat_completions` |
| `enabled` | `false` | 未启用的实例不会创建客户端 |
| `api_key` | 无 | 启用时必填 |
| `base_url` | SDK 默认值 | 兼容端点或代理地址 |
| `default_model` | 无 | 请求未指定 `model` 时使用 |
| `timeout_seconds` / `max_retries` | 继承 `common` | 实例级覆盖 |
| `native_options` | `{}` | 每次模型请求附加的原生参数（不用于图片生成与 embeddings） |
| `default_image_model` | 无 | 图片模型，请求未指定 `model` 时使用 |
| `image_api` | `images` | 仅 `type: openai`：`images` / `responses` |
| `image_concurrency` | `1` | Responses 路径与 Gemini 库内循环生成多张时的并发数 |
| `image_timeout_seconds` | 继承 `timeout_seconds` | 单次图片生成请求超时 |
| `default_embedding_model` | 无 | embedding 模型，请求未指定 `model` 时使用；仅 `type: openai` / `gemini` 生效 |

`agents.claude_code` 与 `agents.codex` 常用字段：

| 字段 | 默认 | 说明 |
|---|---|---|
| `enabled` | `false` | |
| `auth_mode` | `cli_existing_session` | `api_key` / `cli_existing_session` / `vendor_supported` |
| `api_key` | 无 | `auth_mode: api_key` 时必填 |
| `executable_path` | `claude` / `codex` | 在 `PATH` 中查找，或写绝对路径 |
| `home_directory` | 无 | Codex 的 `CODEX_HOME`；Codex 使用 `api_key` 时必填，避免改写用户登录状态 |
| `working_directory` | 无 | 请求未指定时使用，必须存在且是目录 |
| `timeout_seconds` | `600` | 整次 run 的总时长 |
| `permission_mode` / `allowed_tools` | `default` / `[]` | Claude Code |
| `sandbox_mode` | `workspace-write` | Codex |
| `env_allowlist` | `[]` | 允许子进程继承的环境变量 |
| `max_concurrent_runs` | `4` | 单个客户端的并发 run 上限 |
| `max_input_images` | Claude Code 90，Codex 不限张数 | `ephemeral` 单次图片数量上限，配置时须为正整数 |
| `max_input_image_bytes` | Claude Code 20000000，Codex 4194304 | `ephemeral` 单次图片解码后合计字节上限，配置时须为正整数 |
| `max_output_bytes` / `max_line_bytes` | `10485760` / `8388608` | stdout 累计上限与单行上限 |
| `max_tool_output_chars` | `4000` | `tool_completed.output` 截断长度（按 Unicode 码点） |
| `kill_grace_seconds` | `5` | SIGTERM 到 SIGKILL 的等待时间 |
| `collect_events` | `false` | `run()` 结果是否附带全部事件 |
| `native_options` | `{}` | 透传给 Agent SDK 的原生选项 |

完整示例见本目录的 `common-llm.example.yaml`。真实配置文件 `common-llm.yaml` 可能含密钥，已在 `.gitignore` 中忽略；配置对象在 `JSON.stringify`、`String()` 与 `util.inspect` 时密钥输出 `***`。

认证方面，Claude Code 在 `auth_mode: api_key` 时向子进程注入 `ANTHROPIC_API_KEY`，Codex 普通模式使用 SDK 的 `apiKey` 选项。第三方产品不得复用用户的个人订阅登录，Claude Agent SDK 按 Anthropic Commercial Terms 使用 API key。

## 错误处理
`generate()` 失败时抛出 `CommonLlmError`，`error.info` 是 `ErrorInfo`（`category`、`message`、`provider`、`retriable`、`requestId`、`vendorCode`、`statusCode`、`cause`），消息与 `cause` 已做密钥脱敏。`stream()` 与 `runStream()` 不抛异常，以唯一的 `error` / `failed` / `cancelled` 终止事件结束；`run()` 不抛异常，返回 `status: "failed"` 或 `"cancelled"` 的 `AgentResult` 并附 `error`。配置错误（如 Provider 未启用）在调用入口直接抛出。图片生成与模型调用一致：`generateImage()` 抛出 `CommonLlmError`，`streamImage()` 以唯一的 `error` 事件结束。

```ts
import { CommonLlm, isCommonLlmError } from "@charleshyf/common-llm";

const llm = await CommonLlm.create();

try {
	await llm.generate({
		provider: "openai",
		messages: [
			{
				role: "user",
				content: [
					{
						type: "text",
						text: "你好",
					},
				],
			},
		],
	});
} catch (error) {
	if (isCommonLlmError(error) && error.retriable) {
		console.warn("可重试：", error.category, error.info.requestId);
	} else if (isCommonLlmError(error)) {
		console.error(error.category, error.info.statusCode, error.info.vendorCode);
	} else {
		throw error;
	}
}

const result = await llm.agent("codex").run({
	agent: "codex",
	prompt: "运行测试",
});

if (result.status === "failed") {
	console.error(result.error?.category, result.error?.message, result.exitCode);
}

await llm.close();
```

| category | 触发条件 | 可重试 |
|---|---|---|
| `CONFIG_INVALID` | 配置缺失或非法、`providerOptions` / `nativeOptions` 键冲突、工作目录无效、输入图片无法识别 MIME 类型 | 否 |
| `AUTH_MISSING` | 需要的 key 为空 | 否 |
| `AUTH_FAILED` | HTTP 401；Gemini 400 且详情含 `API_KEY_INVALID` | 否 |
| `PERMISSION_DENIED` | HTTP 403 | 否 |
| `MODEL_UNAVAILABLE` | HTTP 404 | 否 |
| `RATE_LIMITED` | HTTP 429（非额度类）、Agent 并发上限 | 是 |
| `QUOTA_EXCEEDED` | HTTP 402 或 429，且厂商明确返回额度、余额、预算或账单错误 | 否 |
| `TIMEOUT` | 请求或 run 超时、HTTP 408 | 是 |
| `CANCELLED` | 调用方取消 | 否 |
| `NETWORK_ERROR` | 连接失败 | 是 |
| `PROVIDER_ERROR` | 5xx（可重试）、其余 4xx（含 OpenAI 内容审核拒绝 `moderation_blocked`）、Gemini 未返回图片（`vendorCode` 为 finishReason）、Agent 结果失败 | 视状态码 |
| `SDK_UNSUPPORTED_FEATURE` | 请求了 Provider / Agent / CLI 不支持的能力，或图片请求用了所选路径不支持的字段 | 否 |
| `CLI_NOT_FOUND` | 可执行文件不存在 | 否 |
| `CLI_VERSION_UNSUPPORTED` | `--version` 解析出的版本低于最低支持版本 | 否 |
| `CLI_PROCESS_FAILED` | 非零退出且没有结果、输出超过上限；`--version` 非零退出、被信号结束、超时或无法启动（消息含命令、退出码或原因与 stderr 末尾） | 否 |
| `CLI_PROTOCOL_ERROR` | 单行超过上限、Codex 输出非法 JSON、进程结束但没有结果；`--version` 退出码为 0 但解析不到版本号 | 否 |
| `AGENT_APPROVAL_REQUIRED` | 预留，本实现当前不产生 | 否 |
| `SANDBOX_DENIED` | 预留，本实现当前不产生 | 否 |
| `INTERNAL_ERROR` | 本库自身缺陷 | 否 |

OpenAI Responses 和 Chat Completions 会在 SDK 重试前检查错误体。`insufficient_quota`、`credit_balance_exhausted` 和组织、项目、密钥预算耗尽只请求一次，保留厂商错误码。普通 429 仍按 `max_retries` 处理。兼容端的 HTTP 402 与 `Insufficient Balance`、Anthropic 的 HTTP 402 与 `billing_error` 也会归入额度错误。仅凭 402 无法确定欠费原因，此时保留 `PROVIDER_ERROR`。

## CLI 发现与受限调用
`v1.0.2` 的 `ephemeral` 模式支持 Claude Code 和 Codex 多图输入。使用 `auth_mode=api_key` 时，Codex 会核对登录回执。发现重复或错配的回复、登录报错或账号类型不符时停止发送。

Claude Code 可能把同一次回复分成多段。后续普通内容块不会清除先前的失败原因。出现 `is_error=true` 时，结合账单、权限、模型可用性及额度信息处理。`seven_day_overage_included` 与其他周额度窗口一样保留可得的重置时间。

Codex 发送正文或附件前会核对握手期间的限制通知、工具配置和指定型号。使用别名时请同时传入目录返回的模型信息，以便核实实际型号。临时执行会保留本轮确认的额度窗口和恢复时间。遇到冲突的工具快照或重复结束原因时，请停止执行整组工具，并从错误的执行信息读取可用的计量数据。

原有 `AgentClient` 实现无需增加登录方法。库返回的 `LoginAgentClient` 在原接口基础上提供登录状态查询。

1. 调用 `discoverCli("codex")` 只读查找安装位置，Claude Code 使用 `claude_code`。按 PATH、版本管理器、用户目录、系统目录与桌面应用查找。未找到时返回空值。安装版本可以未知，实际版本由运行时探测核对。
2. 宿主核验可执行文件后，把核准的绝对路径写入对应 Agent 的 `executable_path`。指定路径不可用时直接拒绝。启用 `cli_existing_session` 并取得授权后，用 `await llm.agent("codex").loginStatus("current_account")` 检查登录。仅返回状态和可得的到期时间。`isolated` 不读取本机身份。
3. `AgentRequest` 的 `executionMode` 默认 `standard`。设置 `ephemeral` 后直接通过 CLI 协议运行单轮任务。`scope` 默认为 `isolated`，使用本机登录须显式选择 `current_account`。受限模式不接受恢复会话、工作目录、工具白名单或原生配置覆盖。Claude Code 禁用持久化和内置工具，Codex 请求临时只读线程并禁止联网。握手不满足限制时拒绝发送提示词。
4. Codex 生图须单独选择 `ephemeral_image`，将 `outputDirectory` 指向宿主授权且存在的绝对目录。成功时从 `result.artifacts` 读取本轮 PNG 文件的路径、线程和任务标识。只接收单个不超过 10 MiB 的普通文件。宿主复核归属和访问权限后使用，并负责清理交付文件。

### 单轮请求与模型目录
- API 目录单页默认最多 4194304 字节。通过 `CatalogOptions` 的 `maxResponseBytes` 指定 1 至 4194304，例如 2097152。仅丢弃无有效 ID 的记录时，`discardedRows` 计数增加。分页未完成或能力声明含糊时检查 `partial` 和告警。重复型号明确否定优先，档位取交集，已知容量取小值。
- API 请求绑定 `modelInfo` 时，所选模型的 `vision`、`file_input` 或 `tools` 明确为 false，会在发送对应的图片、文件或工具定义前返回 `SDK_UNSUPPORTED_FEATURE`。能力缺失时仍按协议校验，宿主自行决定是否放行。
- 在 `ephemeral` 模式下，用 `AgentRequest` 的 `images` 传入多张 `ImagePart`。提示词在前，图片按原顺序追加。只接受标准 Base64，禁止引用外部 URL、文件或本地路径。传入 `modelInfo` 时须与所选模型匹配。
- Claude Code 接受 PNG、JPEG、WebP。目录未声明 `vision` 时允许读图，明确为 `false` 时拒绝。默认最多 90 张，解码后合计最多 20 MB（20000000 字节）。Codex 只接受 PNG、JPEG，需明确声明 `vision=true`，默认合计最多 4 MiB。
- 在 `agents.claude_code` 或 `agents.codex` 下分别设置 `max_input_images` 和 `max_input_image_bytes`。超限时在启动 CLI 前拒绝，服务端仍可能有更严格的限制。仅 Codex `ephemeral` 支持 `tools`，`ephemeral_image` 专用于生图。
- Claude Code 返回 `subtype=success` 且 `is_error=true` 时，任务失败。读取错误类别、用量和可得的额度窗口，区分未登录、余额不足、额度耗尽和临时限流。
- Codex 受限任务在 `auth_mode=api_key` 时使用临时 `CODEX_HOME`。建线程前通过 `account/login/start` 登录并核对 `apiKey` 回执。登录失败时不发送正文或图片，结束后清理临时目录。
- `ToolDefinition` 的名称必须唯一，参数定义须为对象类型。通过 [Codex App Server](https://developers.openai.com/codex/app-server/) 单轮 `outputSchema` 限制提案，成功时从 `result.toolCalls` 读取本地 ID、名称和 JSON 对象字符串。库检查名称和 JSON 完整性，宿主按工具定义校验参数值、确认权限并执行。提案不会注册为 CLI 内置工具。
- 取消单次 API 流使用 单次请求的 `AbortController.abort()`，CLI 用 `await agent.interrupt(runId)`。保留发起请求时的客户端引用。断流先核对派发证据和用量，OpenAI 与 Anthropic 的 `requestId` 在响应头可得时保留。Token 缺失记未知。关闭重试须将 `common.max_retries` 设为 0。

### 调用结果与兼容性
- 同一目录中重复型号的能力取更严格的声明，`contextWindowTokens` 保存可得的上下文窗口。将选中的模型信息传入请求，`supportsFastMode` 明确为 false 时拒绝等效的快速等级和原生选项。
- Fast 独立于思考档位。Anthropic Messages 在支持的模型上使用 `speed=fast/standard`，Gemini Developer API 使用 `serviceTier=priority/standard`。按回执判断实际等级，缺少回执时保留未知，禁止据此重发。
- 工具增量仅用于展示。只在正常终态使用校验通过的整组调用。截断、过滤时调用集合为空，非法标识、参数或流式快照冲突可触发 `PROVIDER_ERROR`。`idSource` 为 `local` 的标识仅用于本地关联。
- 从 `result.execution` 或错误信息的对应字段读取派发状态、失败确认、终止原因、计量和实际等级。默认序列化保留原格式，持久化这些证据时须单独提取。断流、存在输出或用量时，先核对实际执行情况再决定是否重试。

## 查询模型与可选档位
启用 `agents.claude_code` 后可调用 `await llm.listModels("cli", "claude_code", "current_account")`。省略最后一个参数时使用隔离配置。只有显式指定 `current_account` 才读取本机 CLI 用户配置。探测在临时工作目录执行，仅发送模型列表、当前设置和初始化控制请求，不发送聊天消息。查询超时上限为 15 秒。

结果按具体版本去重，包含 displayName、aliases、isDefault、declaredEfforts。档位未声明时返回空值，明确不支持时返回空列表。档位表示 CLI 声明，调用时仍需核验权限与适配器支持。旧版明确拒绝控制请求时优先读取当前设置，其次读取帮助示例。降级目录均标为 `partial`，示例不能证明调用权限。

同一入口支持 CLI `codex` 和已启用的 API 实例。例如 `await llm.listModels("api", "openai")`。API 按配置地址和协议分页读取，拒绝重定向。Codex 通过 `model/list` 读取版本、默认档位、档位描述和服务等级。`listModelsAll` 分来源报告失败，遇到重复游标或后页异常时保留已读结果和原因。重载会使旧查询结果失效，刷新不改当前选择。

`refreshModels` 对同一客户端、配置、来源和作用域的并发查询只发起一次探测。查询结束后不缓存结果。用 `getModel` 按具体 ID、别名或 `default` 选择模型。`getModelCapabilities` 额外接受宿主允许的档位列表，仅缩小可选范围。缺少能力声明时保留默认，不自行补全。以下片段只组装请求，`workspace` 为已有工作目录。

```typescript
const catalog = await llm.refreshModels("cli", "claude_code", "current_account");
const model = getModelCapabilities(catalog, "opus", ["low", "medium", "high", "xhigh"]);

if (model?.selectableEfforts?.includes("xhigh")) {
	const request: AgentRequest = {
		agent: "claude_code",
		prompt: "检查当前目录中的测试覆盖范围",
		workingDirectory: workspace,
		model: model.id,
		modelInfo: model,
		reasoning: {
			effort: "xhigh",
			includeContent: true,
		},
	};
}
```

### 分页与配置重载
下面的例子使用已启用的 Anthropic 实例。`limit` 控制上游单页数量，范围为 1 至 1000。`maxPages` 控制本次最多读取的页数，默认及上限均为 64。达到上限且还有下一页时，返回 `partial`、`page_limit` 和可续查的游标。仅在来源、实例和范围一致时复用游标。刷新合并时会区分所有查询选项。

```typescript
const options = { source: "models", limit: 50, maxPages: 1, timeoutSeconds: 8 };
const page = await llm.refreshModels("api", "anthropic", "isolated", options);
if (llm.isCatalogCurrent(page) && page.nextCursor) {
    const second = await llm.listModels("api", "anthropic", "isolated", { ...options, cursor: page.nextCursor });
}
```

可用 `source` 限定来源，API 用 `models`，Codex 用 `model/list`，Claude Code 用 `list_models`。指定来源时不接受其他来源的降级结果。`includeHidden` 默认关闭，开启后仍会过滤已退役型号。Claude Code 不支持游标、每页数量和隐藏项选项。超时单位为秒，CLI 保留 15 秒上限。

目录的 `observedAt` 是本次查询结束时的 Unix 秒。`isCatalogCurrent` 只检查本客户端配置是否仍有效，账号实时权限需另行核验。`ModelRequest` 和 `AgentRequest` 都可以携带 `modelInfo`。即使厂商没有声明档位，查询能力时传入的宿主限制也会生效。传入目录返回的原始对象，重载后重新查询。目录绑定、观测时间和续传消息的本地关联不会随 JSON 传递。

### 思考参数与内容
将 `modelInfo` 和请求一起传入可校验模型、声明档位和宿主限制。更换账号、模型或地址后重新查询。手填 ID 且没有目录信息时只做适配器校验。缺省档位不发送。只有模型与适配器都支持时，才能用 `none` 显式关闭。Claude Code 的 `ultracode` 单独传布尔值，开启要求 `xhigh`，退出传 false。Codex 支持声明中的 `ultra` 和 `persistent`。Codex 与 OpenAI Responses 的 `summaryMode` 可单独请求公开摘要。预算必须为正整数，不能和档位或同名原生参数同时传入。

Agent 默认不返回思考内容。打开 `includeContent` 后按顺序消费 `reasoning_started`、`reasoning_delta` 和 `reasoning_completed`。用运行 ID 和段 ID 关联，正文与 `reasoningParts` 分开。父工具 ID 只标识调用关系。完整结果直接读取 `reasoningParts`，无需开启事件收集。

API 响应仍保留原始协议片段。同一对话的工具续传使用 `continuation` 并传入原提供商实例名。展示只读 `getReasoningParts(response, true)`，其中不含签名和脱敏块。关闭展示时不要渲染思考增量、协议片段或原始事件。不要跨账号、地址或会话复用上下文。

`Reasoning` 的 `fast` 与 `serviceTier` 只能指定一项。Claude Code 的快速模式与 Ultracode 共同写入一次设置。Codex 优先使用目录声明的 `fast` 或 `priority`，关闭时使用 `default`。OpenAI 在未声明快速等级时使用 `priority`。未指定时不主动切换，启用前应核对服务价格和账号能力。Responses 不接受 `summaryMode=none`，关闭摘要时省略该字段并关闭内容选项。

续传辅助方法保留签名和片段顺序。Anthropic 与 Gemini 思考片段缺少签名，或 Responses 思考片段缺少条目标识时，返回 `CONFIG_INVALID`。旧配置创建的续传消息不能交给重载后的客户端。

### 缓存写入与耗时
Anthropic 和 Claude Code 的原生用量对象提供 `cacheWriteTokens`，默认契约 JSON 保留原字段。输入已包含缓存读取与写入。普通输入 10、读取 30、写入 20 时，输入为 60，输出 4 时总计 64。缺失值保持未知。

Agent 汇总结果的 `firstTextMs`、`reasoningMs`、`elapsedMs` 分别表示从开始收集到首段助手正文、可观察的思考段合计和本地收集总耗时，单位均为毫秒。重叠的思考段只计一次。未收到对应事件时，该指标保持未知。耗时包含本地等待，不能用于推算计费用量。

### 额度与恢复
`await llm.getQuota("cli", "codex", "current_account")` 只在 CLI 已有会话模式下读取当前 Codex 账户。`refreshQuota` 重新查询，`listQuotas` 保留各来源的成功结果和错误。无查询协议时返回 `unknown`。余额为字符串，`credits` 不能换算为货币。

每次运行创建一个 `watchQuota` 观察器。将 `rate_limit_event` 或 `account/rateLimits/updated` 原始事件的 payload 与当前模型传给 `observe`。返回值是去重后的变更名列表，`quota_updated`、`quota_warning`、`quota_exhausted`、`availability_changed` 独立于运行终态。Codex exec SDK 未提供账户更新通知时，主动调用 `refreshQuota`。读取观察器的 `snapshot` 后用 `getAvailability` 判断对应型号。5 小时为 300 分钟，周额度为 10080 分钟。时间使用 Unix 秒。多个阻塞取最晚恢复时间，有缺失时保持未知。预警允许继续，超额状态只读。

错误保留原有分类和厂商码。`getRecovery(error.info, true)` 中的布尔参数表示已有输出或工具副作用，此时禁止自动重放。OpenAI 协议的普通 429 按 `max_retries` 有限重试，`Retry-After` 可用秒数或 HTTP 日期，超过 60 秒时直接交给调用方。登录失效、余额和预算问题分别按恢复动作处理。

OpenAI 流内失败和目录失败会核对结构化额度错误码。收到用量耗尽信号后优先读取窗口和实际重置时间，只有错误文本时不推算时间。不同模型和限额标识的窗口分别保留。持续处于预警区间只更新用量，状态变化时才再次通知预警或耗尽。

## 依赖版本
所有依赖版本写死，与 `package.json` 和 `pnpm-lock.yaml` 一致。

| 依赖 | 版本 | 用途 |
|---|---|---|
| Node.js | 22 及以上 | 运行时 |
| `openai` | 7.57.0 | OpenAI Responses、Chat Completions 与 Embeddings |
| `@anthropic-ai/sdk` | 1.8.0 | Anthropic Messages |
| `@google/genai` | 3.3.0 | Gemini generateContent 与 embedContent |
| `@anthropic-ai/claude-agent-sdk` | 0.3.325 | Claude Code |
| `@openai/codex-sdk` | 0.169.0 | Codex（内部执行 `codex exec --experimental-json`） |
| `zod` | 4.6.7 | Claude Agent SDK 的 peer 依赖 |
| `yaml` | 2.9.1 | YAML 配置解析 |
| `typescript`（开发） | 7.0.2 | 类型检查与声明文件生成 |
| `tsup`（开发） | 9.0.0 | 输出 ESM 与 CJS |
| `@types/node`（开发） | 22.20.5 | Node 22 类型 |

`@modelcontextprotocol/sdk` 是 Claude Agent SDK 的必需 peer 依赖，未在 `package.json` 中声明，由 pnpm 自动安装，锁文件中为 1.32.2。

## 已知限制
- Anthropic 已弃用 `temperature`，`@anthropic-ai/sdk` 1.8.0 的 Messages 参数已移除该字段：`ModelRequest.temperature` 非空时报 `SDK_UNSUPPORTED_FEATURE`（流式以 `error` 事件结束），需要时通过 `providerOptions` 透传。
- `reasoning` 的厂商差异：OpenAI 两种协议都不支持 `budgetTokens`，Chat Completions 没有请求思考内容的参数，`includeContent: true` 报 `SDK_UNSUPPORTED_FEATURE`（兼容端点是否返回 `reasoning_content` 由端点自行决定）；Anthropic 不支持 `effort: "minimal"`。某个模型不接受的取值（如 Anthropic 新模型拒绝 `thinking.type=enabled`）由厂商返回错误，本地不拦截。
- OpenAI Responses 的多段思考摘要合并为一段文本（以空行连接），回传时作为一段 summary 发送；`reasoning_text` 类型的思考内容本版不映射。Chat Completions 的 `reasoning_content` 是 DeepSeek 等兼容端点的扩展字段，响应中的 `reasoning` 片段 `signature` 恒为 `null`。
- 文件输入不做本地转换：Anthropic 的 `text/plain` 只能经 `fileId` 使用，`base64` 或 `url` 来源报 `SDK_UNSUPPORTED_FEATURE`（纯文本请改用 `text` 片段）；Chat Completions 不支持 `url` 来源。OpenAI `base64` 未传 `filename` 时本库不补默认文件名，直接报 `CONFIG_INVALID`，因为厂商对不带 `filename` 的 `file_data` 返回 400。
- `@anthropic-ai/sdk` 1.8.0 以 `Authorization: Bearer` 发送 API key，而不是 `x-api-key` 请求头，经代理转发时需注意。
- `common.connect_timeout_seconds` 在本实现中不生效，三个模型 SDK 都不支持单独设置连接超时。
- Codex TypeScript SDK 没有审批回调：`approvalPolicy` 固定为 `never`，`capabilities().features` 不含 `approvals`，传入 `approvalHandler` 报 `SDK_UNSUPPORTED_FEATURE`。
- Codex SDK 自行创建并管理 `codex exec` 子进程：没有 turn 级中断，`interrupt()` 与超时通过 `AbortSignal` 结束进程（SIGTERM）；不支持按进程组清理和 `kill_grace_seconds`；输出上限按事件序列化后的字节数近似统计；输出非法 JSON 行时 SDK 直接报错，映射为 `CLI_PROTOCOL_ERROR`。
- Claude Code 的子进程由本库通过 SDK 的 `spawnClaudeCodeProcess` 创建并放入独立进程组；SDK 会跳过非 JSON 的 stdout 行，本库把这类行转为 `raw_vendor_event`（`vendorType: invalid_json`），run 不中断。
- Claude Code 不发出 `file_changed` 事件（从 Edit / Write 工具推断属于猜测）；本机 CLI 2.1.325 的帮助中没有 `--max-turns`，`nativeOptions.maxTurns` 报 `SDK_UNSUPPORTED_FEATURE`。
- `executable_path` 默认在 `PATH` 中查找 `claude`，不使用 Agent SDK 自带的 CLI 二进制。
- 两个 Agent SDK 只提供 ESM，CJS 入口通过动态 `import()` 加载它们。
- Gemini 图片生成不支持蒙版、部分图片、URL 输入与 `size` / `quality` / `outputFormat` / `outputCompression` / `background`，只支持 `aspectRatio` 与 `imageSize`；也不支持 Imagen（`generateImages` 只在 Vertex AI 可用）。OpenAI `createVariation` 不支持。
- 图片生成与 embeddings 只透传请求级 `providerOptions`，不附加配置中的 `native_options`（后者面向模型调用，例如 Anthropic 的 `max_tokens`）。
- Embeddings 只支持 OpenAI 与 Gemini 官方接口，不针对 OpenAI 兼容端点做适配；Gemini 响应中的 `usageMetadata` 不映射，`usage.inputTokens` 固定为 `null`（与 Go SDK 保持一致）。
- 库内循环（Responses 路径与 Gemini 的 `n > 1`）的流式输出按图片顺序发事件，后面的调用即使先完成，也要等前面的图片输出完才发出；循环时 `rawResponse` 为每次响应组成的数组，流式时不提供 `rawResponse`。

## 示例
示例需先执行 `pnpm run build`。Node 24 可以直接运行 `.ts` 文件，Node 22.18 之前的版本需加 `--experimental-strip-types`。

| 文件 | 用途 | 运行命令 |
|---|---|---|
| `examples/text-generation.ts` | 从 `common-llm.yaml` 加载配置并生成文本 | `node examples/text-generation.ts openai` |
| `examples/stream-generation.ts` | 流式生成并处理增量、用量与错误事件 | `node examples/stream-generation.ts anthropic` |
| `examples/coding-agent.ts` | 运行 Coding Agent 并打印事件 | `node examples/coding-agent.ts codex /path/to/repo` |
| `examples/multi-provider-config.ts` | 同时配置 OpenAI 与兼容端点并按实例名调用 | `node examples/multi-provider-config.ts` |
| `examples/database-config-provider.ts` | 用内存表实现 `ConfigProvider` 并 reload | `node examples/database-config-provider.ts` |
| `examples/image-generation.ts` | 文生图并把图片保存到文件 | `node examples/image-generation.ts openai ./output` |
| `examples/embedding.ts` | 对两条文本生成向量并打印维度与用量 | `node examples/embedding.ts openai` |
| `examples/reasoning.ts` | 开启思考并按顺序打印思考内容、正文与思考 token | `node examples/reasoning.ts anthropic` |
| `examples/file-input.ts` | 以 base64 发送本地 PDF 并要求一句话概括 | `node examples/file-input.ts ./report.pdf openai` |
| `examples/prompt-caching.ts` | 在 system 片段设置缓存断点并对比两次请求的缓存命中 | `node examples/prompt-caching.ts anthropic` |

## 许可证
[MIT](../LICENSE)
