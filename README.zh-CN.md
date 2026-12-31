<h1 align="center">common-llm</h1>
<p align="center">面向 Java、Go、Python、TypeScript 的模型 API 与 Coding Agent 统一调用库</p>
<p align="center"><a href="README.md">English</a> | 简体中文</p>

<div align="center">

![Java](https://img.shields.io/badge/Java-17%2B-orange) ![Go](https://img.shields.io/badge/Go-1.26%2B-00ADD8) ![Python](https://img.shields.io/badge/Python-3.11%2B-3776AB) ![Node.js](https://img.shields.io/badge/Node.js-22%2B-339933) ![Version](https://img.shields.io/badge/version-1.0.2-blue) ![License](https://img.shields.io/badge/license-MIT-green)

</div>

## 介绍
common-llm 把 OpenAI、Anthropic、Google Gemini 三家模型 API，以及 Claude Code、Codex 两个 Coding Agent，封装成同一套请求、响应、事件与错误结构。四种语言的实现相互独立、功能契约一致，任意一个语言目录都可以单独复制进已有项目使用。

它是一个库，不是 HTTP 网关，也不是 Agent 编排框架：调用方显式指定 Provider 与模型，本库不做自动路由、计费或重试编排。

## v1.0.2 标签之后的 CLI 修复

- 在 `ephemeral` 模式下，Claude Code 支持内嵌 PNG、JPEG、WebP，默认最多 90 张，解码后合计最多 20000000 字节。模型未声明 `vision` 时允许读图，明确为 `false` 时拒绝。Codex 需要明确声明读图能力，支持 PNG、JPEG，默认合计最多 4 MiB。可为各 Agent 分别配置 `max_input_images` 和 `max_input_image_bytes`。
- Claude Code 返回 `subtype=success` 且 `is_error=true` 时按失败处理，保留可得的用量、额度窗口和错误类别。
- Codex 受限任务使用 API 密钥时，在临时目录内通过 `account/login/start` 登录。核对登录回执后才创建线程。

## 升级至 v1.0.2

- Python 的 `discover_cli`、TypeScript 的 `discoverCli`、Java 的 `CommonLlm.discoverCli` 和 Go 的 `DiscoverCLI` 只读查找 Claude Code 或 Codex。宿主核准程序后再配置绝对路径，按需检查登录、查询模型。
- 下表的 Agent 实现对应 `standard` 模式。四语言的 `ephemeral` 模式直接使用 CLI 协议，以临时目录执行单轮任务并禁用内置工具。仅 Codex 支持 `ephemeral_image`，需要单独指定产物目录。
- 重复型号的能力与上下文上限取更严格的声明。Fast 和思考档位独立。模型明确禁止加速时，等效的优先等级也会在请求发出前被拒绝。
- 只执行终态校验通过的整组工具调用。截断和过滤结果不提供可执行调用，非法调用可能返回 `PROVIDER_ERROR`。从运行时的执行信息读取派发状态、失败确认、用量及实际服务等级，缺失回执时保留未知。
- API 目录单页字节上限默认 4 MiB，可按需降低。无有效 ID 的行单独计数。分页不完整或能力声明含糊时仍须检查目录状态。
- 单轮工具提案仅限 Codex 的 `ephemeral` 模式，提案 ID 用于本轮关联，由宿主校验、审批和执行。
- 断流时可从错误中提取厂商返回的请求标识、用量和派发证据。取消单个请求可关闭对应流或中断指定运行。接入示例见 [Python 单轮请求与模型目录](python/README.md#单轮请求与模型目录)。

- Codex 在交付正文前核对工具限制和实际型号。使用别名时传入目录记录。临时任务保留可确认的限流、额度窗口与余额错误。
- 工具调用的增量、快照和终态必须一致。校验失败时仍保留可用的厂商用量与服务等级。Go 和 TypeScript 的 `LoginAgentClient` 扩展了原有 `AgentClient` 接口，旧实现无需增加登录方法。

## 模型选择与错误恢复

- 用模型目录填充选择器。每个版本只展示一次，保留别名供用户跟随默认型号。读取本机 CLI 配置时显式选择 `current_account`。
- 切换模型时重新读取可选思考档位。未声明表示能力未知，空列表表示没有可选档位。按需请求公开思考内容，并与回答正文分开展示。
- 重试前检查额度窗口与恢复时间。余额不足或账单受限时先处理账户问题。请求产生输出或执行工具后，避免自动重放。

## 特性
- **统一的模型调用**：`generate` 与 `stream` 覆盖文本生成、流式输出、工具调用、结构化输出（JSON Schema）与图片输入。
- **思考（reasoning）**：`reasoning` 设置思考强度、思考预算以及是否返回思考内容；思考片段（含厂商签名）按原顺序返回，可原样回传用于多轮工具调用，流式输出 `reasoning_delta` 事件。
- **文件输入**：`file` 内容片段以 base64、URL 或厂商文件 ID 发送 PDF 等文件；厂商不支持的来源或类型明确报错，不在本地转换。
- **Embeddings**：`embed` 调用 OpenAI 与 Gemini 生成向量，可选 `dimensions` 与 `taskType`，结果按输入顺序返回。
- **Prompt caching**：`cacheControl` 在 Anthropic 的文本、图片、文件、工具调用、工具结果片段与工具定义上设置缓存断点，其他 Provider 明确报不支持。
- **图片生成**：`generateImage` 与 `streamImage` 覆盖 OpenAI（Images API 或 Responses `image_generation` 工具，由 `image_api` 切换）与 Gemini（原生出图）的文生图、图生图，厂商支持时提供蒙版、部分图片与多张输出。
- **官方 SDK 优先**：三家模型 API 全部经官方 SDK 调用；OpenAI 同时支持 Responses API 与 Chat Completions，可接入 OpenAI 兼容端点。
- **模型目录** 通过 `listModels` 查询 Claude Code、Codex 和已配置的 API 实例，区分版本、别名、默认值、厂商声明与实际可选档位。CLI 默认隔离，只有显式选择 `current_account` 才读取本机用户配置。
- **目录刷新** 支持分页和限定查询范围。将目录中的型号信息传给 API 或 Agent 请求，可校验档位和服务等级。重载配置后需重新获取。
- **Agent 思考内容** 支持按模型校验档位，按需提供公开思考片段与摘要，正文独立返回。协议签名保留在原会话中。
- **额度与恢复** 区分 5 小时、周额度、模型族限制、账单错误和普通限流。余额或恢复时间缺失时返回未知，不自动开启超额付费。
- **Coding Agent**：Claude Code 与 Codex 统一提供 `run`、`runStream`、`resume`、`interrupt` 与能力查询，事件统一为 `started`、`message`、`tool_started`、`tool_completed`、`file_changed`、`approval_requested`、`usage`、`completed` 等类型。
- **安全默认值**：审批请求未提供处理器时一律拒绝；Codex 默认 `workspace-write` 沙箱且关闭网络（TypeScript 显式关闭；Java、Go、Python 沿用 Codex 默认值，用户的 `config.toml` 可以改变它）；参数以数组传给子进程，不拼接 shell；超时与取消会结束 Agent 子进程及其子孙进程（各语言差异见各自 README 的已知限制）。
- **统一错误分类**：19 个固定分类（如 `AUTH_FAILED`、`RATE_LIMITED`、`CLI_NOT_FOUND`），携带是否可重试、厂商错误码与请求 ID，错误信息自动脱敏。
- **灵活配置**：YAML / JSON 配置文件，`${ENV}` 引用环境变量，可注入数据库等自定义 `ConfigProvider` 并在运行时 `reload`。
- **不丢厂商能力**：`providerOptions` 透传厂商原生参数，`nativeClient()` 直接访问底层 SDK 客户端。

## 架构
```mermaid
flowchart LR
	App[业务代码] --> Facade[CommonLlm]
	Facade --> Models[ModelClient]
	Facade --> Agents[AgentClient]
	Facade --> Config[配置加载]
	Models --> OpenAI[OpenAI SDK]
	Models --> Anthropic[Anthropic SDK]
	Models --> Gemini[Gemini SDK]
	Agents --> Claude[Claude Code]
	Agents --> Codex[Codex]
	Config --> File[YAML / JSON + 环境变量]
	Config --> Custom[自定义 ConfigProvider]
```

## 支持矩阵
| 能力 | Java | Go | Python | TypeScript |
|---|---|---|---|---|
| OpenAI（Responses / Chat Completions） | `openai-java` | `openai-go/v3` | `openai` | `openai` |
| Anthropic（Messages） | `anthropic-java` | `anthropic-sdk-go/v2` | `anthropic` | `@anthropic-ai/sdk` |
| Gemini | `google-genai` | `google.golang.org/genai` | `google-genai` | `@google/genai` |
| 图片生成（OpenAI / Gemini） | 官方 SDK | 官方 SDK | 官方 SDK | 官方 SDK |
| 思考与文件输入（OpenAI / Anthropic / Gemini） | 官方 SDK | 官方 SDK | 官方 SDK | 官方 SDK |
| Embeddings（OpenAI / Gemini） | 官方 SDK | 官方 SDK | 官方 SDK | 官方 SDK |
| Prompt caching（Anthropic） | 官方 SDK | 官方 SDK | 官方 SDK | 官方 SDK |
| Claude Code | `claude -p` 子进程 | `claude -p` 子进程 | `claude-agent-sdk` | `@anthropic-ai/claude-agent-sdk` |
| Codex | `codex app-server` JSON-RPC | `codex app-server` JSON-RPC | `openai-codex` | `@openai/codex-sdk` |

各语言的依赖锁定版本见对应目录的 README。

## 语言目录
| 目录 | 包 / 坐标 | 版本 | 运行时 |
|---|---|---|---|
| [java](java/README.md) | `io.github.charleshyf:common-llm`（Maven） | 1.0.2 | Java 17+ |
| [golang](golang/README.md) | `github.com/CharlesHYF/common-llm/golang` | v1.0.2 | Go 1.26+ |
| [python](python/README.md) | `common-llm`（导入名 `common_llm`） | 1.0.2 | Python 3.11+ |
| [typescript](typescript/README.md) | `@charleshyf/common-llm` | 1.0.2 | Node.js 22+ |

## 快速开始
在工作目录创建 `common-llm.yaml`，密钥通过环境变量注入：
```yaml
providers:
  openai:
    enabled: true
    api_key: ${OPENAI_API_KEY}
    default_model: ${OPENAI_MODEL}
```

```bash
export OPENAI_API_KEY="sk-..."
export OPENAI_MODEL="<模型 ID>"
```

安装方式见各语言 README，然后发起一次调用：

### Java
```java
try (CommonLlm commonLlm = CommonLlm.create()) {
	ModelResponse response = commonLlm.generate(ModelRequest.builder()
		.provider("openai")
		.addMessage(Message.user("用一句话介绍上海"))
		.build());
	System.out.println(response.getText());
}
```

### Go
```go
client, err := commonllm.Create(ctx, commonllm.Options{})
if err != nil {
	return err
}
defer client.Close()

response, err := client.Generate(ctx, &core.ModelRequest{
	Provider: "openai",
	Messages: []core.Message{core.TextMessage(core.RoleUser, "用一句话介绍上海")},
})
if err != nil {
	return err
}
fmt.Println(response.Text)
```

### Python
```python
llm = CommonLlm.create()
response = await llm.generate(
    ModelRequest(provider="openai", messages=[Message.from_text("user", "用一句话介绍上海")])
)
print(response.text)
await llm.close()
```

### TypeScript
```ts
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
await llm.close();
```

流式输出、工具调用、图片生成、Coding Agent、多 Provider 实例等用法见各语言 README。

## 配置
- 查找顺序：代码中显式传入的路径，其次环境变量 `COMMON_LLM_CONFIG`，最后是工作目录下的 `common-llm.yaml`。
- 优先级：运行时覆盖 > 注入的 `ConfigProvider` > 配置文件 > 默认值。环境变量只通过 `${NAME}`、`${NAME:-default}` 引用生效，不会自动覆盖字段。
- `providers` 的键是实例名，`type` 指定厂商，可以同时配置官方 OpenAI 与多个兼容端点；`api: chat_completions` 切换到 Chat Completions。
- 完整字段与默认值见各语言目录的 `common-llm.example.yaml`。

## 错误处理
`generate` 失败时抛出（Go 返回）统一的错误对象；`stream`、`run`、`runStream` 不抛异常，失败以唯一的终止事件或 `status: failed` 的结果返回。常用分类：

| 分类 | 触发条件 | 可重试 |
|---|---|---|
| `CONFIG_INVALID` | 配置缺失或取值非法 | 否 |
| `AUTH_MISSING` / `AUTH_FAILED` | 缺少密钥 / 密钥无效 | 否 |
| `RATE_LIMITED` | 限流或本地并发上限 | 是 |
| `QUOTA_EXCEEDED` | 已确认的额度、余额、预算或账单限制 | 否 |
| `TIMEOUT` | 请求或 Agent 运行超时 | 是 |
| `PROVIDER_ERROR` | 厂商返回错误，5xx 可重试 | 视状态码 |
| `SDK_UNSUPPORTED_FEATURE` | 请求了当前 Provider / Agent 不支持的能力 | 否 |
| `CLI_NOT_FOUND` / `CLI_VERSION_UNSUPPORTED` | 未安装 CLI / 版本过低 | 否 |

完整的 19 个分类见各语言 README。

## Coding Agent 前置条件
- Claude Code 2.1.325 及以上、Codex 0.169.0 及以上，可执行文件需在 `PATH` 中或通过 `executable_path` 指定。
- 未安装 CLI 时模型 API 照常可用，Agent 调用返回 `CLI_NOT_FOUND`。
- 面向第三方用户的产品不得复用个人订阅的 CLI 登录，应使用 API key 并遵守厂商条款。

## 许可证
[MIT](LICENSE)
