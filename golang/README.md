<h1 align="center">common-llm for Go</h1>
<p align="center">用同一套请求、事件与错误结构调用 OpenAI、Anthropic、Gemini 模型 API 与 Claude Code、Codex 两个 Coding Agent 的 Go 库</p>

<div align="center">

![Go](https://img.shields.io/badge/Go-1.26%2B-00ADD8) ![version](https://img.shields.io/badge/version-1.0.2-blue) ![License](https://img.shields.io/badge/License-MIT-green) ![module](https://img.shields.io/badge/module-github.com%2FCharlesHYF%2Fcommon--llm%2Fgolang-informational) ![OpenAI](https://img.shields.io/badge/openai--go-v3.99.0-lightgrey) ![Anthropic](https://img.shields.io/badge/anthropic--sdk--go-v2.9.0-lightgrey)

</div>

## 介绍
common-llm for Go 把三家模型 API 与两个 Coding Agent 封装成统一的 `ModelRequest` / `ModelResponse` / `ModelEvent` 与 `AgentRequest` / `AgentResult` / `AgentEvent`，业务代码切换厂商时只改配置中的 Provider 实例名。
模型调用全部经各厂商官方 Go SDK 完成，Coding Agent 通过本机官方 CLI 子进程完成。
它不是 HTTP 网关，不做自动模型路由、成本优化、Agent 编排或 RAG，也不绕过厂商的登录、沙箱与审批。

## 特性
- [查询模型与可选档位](#查询模型与可选档位) 使用 `ListModels` 获取 CLI 和 API 的模型版本、别名和默认项。
- [思考参数与内容](#思考参数与内容) 按型号选择思考档位，单独读取公开思考片段。
- [额度与恢复](#额度与恢复) 区分 5 小时限额、周额度、余额不足与普通限流。
- 模型 API：OpenAI（Responses API 与 Chat Completions）、Anthropic（Messages API）、Gemini（generateContent），支持非流式、流式、工具调用、结构化输出、图片输入、文件输入、思考参数（reasoning）、Anthropic 缓存断点（prompt caching）与厂商原生参数透传。
- 图片生成：OpenAI（Images API 与 Responses API `image_generation` 工具两条路径，可配置）与 Gemini（`generateContent` 原生出图），支持文生图、图生图、蒙版、流式部分图片与多张生成。
- 文本向量化：OpenAI（`embeddings`）与 Gemini（`batchEmbedContents`），支持多条输入、指定维度与 Gemini 的任务类型。
- Coding Agent：Claude Code（`claude -p` stream-json）与 Codex（`codex app-server` JSON-RPC），支持 run、流式事件、resume、interrupt，Codex 支持审批处理器。
- 配置：YAML / JSON 文件、`${ENV}` 引用、运行时覆盖、可注入的 `ConfigProvider`（例如数据库），按字段合并，`Reload` 失败时保留旧配置。
- 错误分类：19 个统一分类，携带是否可重试、HTTP 状态码、厂商错误码与请求 ID，可用 `errors.As` 提取。
- 可观测性：基于 `log/slog` 记录 provider、model、耗时、错误分类、traceId 与用量，默认不记录 prompt、响应正文与密钥。
- 安全默认值：密钥在字符串、日志与 JSON 输出中为 `***`；Agent 子进程只继承运行必需与显式允许的环境变量；Codex 默认 `workspace-write` 沙箱且网络关闭；未提供审批处理器时一律拒绝。

## 环境要求
- Go 1.26 及以上。
- 使用 Coding Agent 时需要本机安装对应 CLI 并完成登录或准备 API key：
  - Claude Code 2.1.325 及以上（`claude --version`）。
  - Codex 0.169.0 及以上（`codex --version`）。
- 未安装 CLI 时模型 API 照常可用，只有调用对应 Agent 时报 `CLI_NOT_FOUND`。

## 安装
发布版本 v1.0.2

本模块位于仓库的 `golang/` 子目录。可通过 `@main` 获取主分支的当前提交。若需固定版本，发布 `golang/v1.0.2` 标签后可将 `@main` 替换为 `@v1.0.2`。私有仓库需要先设置 `GOPRIVATE` 并配置 Git 访问权限。
```bash
go env -w GOPRIVATE=github.com/CharlesHYF/*
git config --global url."git@github.com:".insteadOf "https://github.com/"
go get github.com/CharlesHYF/common-llm/golang@main
```

复制源码。把本目录整体复制到项目中，例如 `third_party/common-llm-go/`，再用 `replace` 指向它：
```bash
cp -R common-llm/golang third_party/common-llm-go
go mod edit -require=github.com/CharlesHYF/common-llm/golang@v1.0.2
go mod edit -replace=github.com/CharlesHYF/common-llm/golang=./third_party/common-llm-go
go mod tidy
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

`main.go`：
```go
package main

import (
	"context"
	"fmt"
	"log"

	commonllm "github.com/CharlesHYF/common-llm/golang"
	"github.com/CharlesHYF/common-llm/golang/core"
)

func main() {
	ctx := context.Background()

	client, err := commonllm.Create(ctx, commonllm.Options{})
	if err != nil {
		log.Fatal(err)
	}
	defer client.Close()

	response, err := client.Generate(ctx, &core.ModelRequest{
		Provider: "openai",
		Messages: []core.Message{core.TextMessage(core.RoleUser, "用一句话介绍上海")},
	})
	if err != nil {
		log.Fatal(err)
	}

	fmt.Println(response.Text)
}
```

运行：
```bash
export OPENAI_API_KEY=sk-...
export OPENAI_MODEL=<模型名>
go run .
```

## 使用说明
以下片段假设已按快速开始创建了 `ctx` 与 `client`，并位于返回 `error` 的函数中。
### 文本生成
`system` 消息分别映射为 OpenAI `instructions`、Anthropic `system`、Gemini `systemInstruction`，多个 system text 片段在 Anthropic `system` 中按顺序各为一个 text 块（`system` 一律为数组），在 Gemini `systemInstruction` 中各为一个 part，在 OpenAI Responses 中以 `\n\n` 连接为 `instructions` 字符串；Chat Completions 中每条 system 消息保留为一条 system 角色消息，content 为该消息全部 text 片段直接拼接的字符串；空字符串的 system text 片段一律跳过，跳过后没有非空文本时不发送对应字段，空字符串片段带 `cacheControl` 报 `CONFIG_INVALID`：
```go
temperature := 0.2
maxOutputTokens := int64(512)

response, err := client.Generate(ctx, &core.ModelRequest{
	Provider: "gemini",
	Messages: []core.Message{
		core.TextMessage(core.RoleSystem, "你是天气助手"),
		core.TextMessage(core.RoleUser, "上海今天天气如何"),
	},
	Temperature:     &temperature,
	MaxOutputTokens: &maxOutputTokens,
	TraceID:         "trace-001",
})
if err != nil {
	return err
}

fmt.Println(response.Text, response.FinishReason)
if response.Usage.TotalTokens != nil {
	fmt.Println("totalTokens:", *response.Usage.TotalTokens)
}
```

### 流式输出
`Stream` 返回 `iter.Seq[core.ModelEvent]`，每个流有且只有一个终止事件（`completed` 或 `error`）；提前跳出 `range` 即取消请求并关闭底层流：
```go
request := &core.ModelRequest{
	Provider: "anthropic",
	Messages: []core.Message{core.TextMessage(core.RoleUser, "用三句话介绍上海")},
}

for event := range client.Stream(ctx, request) {
	switch event.Type {
	case core.ModelEventStarted:
		if event.Model != nil {
			fmt.Println("model:", *event.Model)
		}
	case core.ModelEventTextDelta:
		fmt.Print(event.Text)
	case core.ModelEventReasoningDelta:
		fmt.Print("[思考] ", event.Text)
	case core.ModelEventError:
		return fmt.Errorf("流式调用失败：%s %s", event.Error.Category, event.Error.Message)
	case core.ModelEventCompleted:
		fmt.Println("\nfinishReason:", event.Response.FinishReason)
	}
}
```

### 工具调用
工具参数是 JSON Schema 对象；模型返回的 `ToolCalls[i].Arguments` 是 JSON 字符串。执行工具后，把调用与结果分别作为 assistant 与 tool 消息追加，再请求一次：
```go
request := &core.ModelRequest{
	Provider: "openai",
	Messages: []core.Message{core.TextMessage(core.RoleUser, "上海今天天气如何")},
	Tools: []core.ToolDefinition{{
		Name:        "get_weather",
		Description: "查询城市天气",
		Parameters: map[string]any{
			"type":       "object",
			"properties": map[string]any{"city": map[string]any{"type": "string"}},
			"required":   []any{"city"},
		},
	}},
	ToolChoice: &core.ToolChoice{Type: core.ToolChoiceAuto},
}

response, err := client.Generate(ctx, request)
if err != nil {
	return err
}

if response.FinishReason == core.FinishToolCalls {
	assistant := core.Message{Role: core.RoleAssistant}
	results := core.Message{Role: core.RoleTool}

	for _, call := range response.ToolCalls {
		assistant.Content = append(assistant.Content, core.ToolCallPart(call.ID, call.Name, call.Arguments))
		results.Content = append(results.Content, core.ToolResultPart(call.ID, `{"weather":"晴","temperature":22}`, false))
	}

	request.Messages = append(request.Messages, assistant, results)
	response, err = client.Generate(ctx, request)
	if err != nil {
		return err
	}
}

fmt.Println(response.Text)
```

`ToolChoice` 取值：`auto`、`none`、`required`，或 `{Type: core.ToolChoiceTool, Name: "get_weather"}` 指定工具。流式时工具参数以 `tool_call_delta` 事件分段返回，`completed` 事件中的 `Response.ToolCalls` 为拼接后的完整结果。

### 结构化输出
`json_schema` 分别映射为 OpenAI `text.format` / `response_format`、Anthropic `output_config.format`、Gemini `responseJsonSchema`：
```go
isStrict := true

response, err := client.Generate(ctx, &core.ModelRequest{
	Provider: "openai",
	Messages: []core.Message{core.TextMessage(core.RoleUser, "给出上海今天的天气")},
	ResponseFormat: &core.ResponseFormat{
		Type: core.ResponseFormatJSONSchema,
		Name: "weather",
		Schema: map[string]any{
			"type": "object",
			"properties": map[string]any{
				"city":    map[string]any{"type": "string"},
				"weather": map[string]any{"type": "string"},
			},
			"required":             []any{"city", "weather"},
			"additionalProperties": false,
		},
		Strict: &isStrict,
	},
})
if err != nil {
	return err
}

var weather map[string]any
if err := json.Unmarshal([]byte(response.Text), &weather); err != nil {
	return err
}
```

### 图片输入
图片片段只能放在 user 消息中，二选一提供 URL 或 base64 + MIME 类型：
```go
response, err := client.Generate(ctx, &core.ModelRequest{
	Provider: "anthropic",
	Messages: []core.Message{{
		Role: core.RoleUser,
		Content: []core.ContentPart{
			core.TextPart("描述这两张图片"),
			core.ImageURLPart("https://example.com/cat.png"),
			core.ImageBase64Part("iVBORw0KGgo...", "image/png"),
		},
	}},
})
if err != nil {
	return err
}

fmt.Println(response.Text)
```

### 文件输入
文件片段只能放在 user 消息中，`MimeType` 必填，`Base64`（不带 `data:` 前缀的标准 base64）、`URL`、`FileID` 三选一，违反时报 `CONFIG_INVALID`。本库不上传文件、不下载 URL、不转换格式；`FileID` 由调用方经 `NativeClient()` 上传后传入，Gemini 传 Files API 返回的 `File.URI`。四个 Provider 均声明 `core.FeatureFileInput`：
```go
response, err := client.Generate(ctx, &core.ModelRequest{
	Provider: "openai",
	Messages: []core.Message{{
		Role: core.RoleUser,
		Content: []core.ContentPart{
			core.FileBase64Part("JVBERi0xLjQK...", "application/pdf", "weather-report.pdf"),
			core.TextPart("总结这份文件"),
		},
	}},
})
if err != nil {
	return err
}

fmt.Println(response.Text)
```

| Provider | `Base64` | `URL` | `FileID` | `Filename` |
|---|---|---|---|---|
| OpenAI Responses | `input_file.file_data`（data URL） | `input_file.file_url` | `input_file.file_id` | 只在 `Base64` 时发送且必须非空 |
| OpenAI Chat Completions | `file.file_data`（data URL），只接受 `application/pdf` | 不支持 | `file.file_id`，只接受 `application/pdf` | 只在 `Base64` 时发送且必须非空 |
| Anthropic | `document` 块 base64 来源，只接受 `application/pdf` | `document` 块 url 来源，只接受 `application/pdf` | `document` 块 file 来源，接受 `application/pdf` 与 `text/plain`，不发送 beta 头 | 不发送 |
| Gemini | `inlineData`，`MimeType` 不拦截 | `fileData.fileUri`，`MimeType` 不拦截 | `fileData.fileUri`，`MimeType` 不拦截 | 不发送 |

"不支持" 或不在白名单内的 `MimeType` 报 `SDK_UNSUPPORTED_FEATURE`；OpenAI Responses 与 Gemini 不在本地拦截 `MimeType`，由厂商返回错误。OpenAI（Responses 与 Chat Completions）的 `Base64` 来源必须传入非空 `Filename`，否则在发出请求前报 `CONFIG_INVALID`（流式以 `error` 事件结束），因为厂商对不带 `filename` 的 `file_data` 返回 400。

### 思考参数（reasoning）
`ModelRequest.Reasoning` 统一设置思考强度、思考预算与是否返回思考内容；`Effort` 与 `BudgetTokens` 互斥，`Effort` 为 `none` 时 `IncludeContent` 不能为 true，`BudgetTokens` 必须为正整数，违反时报 `CONFIG_INVALID`。`Reasoning` 为空或只含 `IncludeContent: false` 时视为未设置，不发送任何思考参数：
```go
response, err := client.Generate(ctx, &core.ModelRequest{
	Provider: "anthropic",
	Messages: []core.Message{core.TextMessage(core.RoleUser, "上海今天天气如何")},
	Tools:    tools,
	Reasoning: &core.Reasoning{
		Effort:         core.ReasoningEffortHigh,
		IncludeContent: true,
	},
})
if err != nil {
	return err
}

// 多轮工具调用时把 assistant 片段（含 reasoning 片段）原样放回历史，适配器按原顺序回传给同一 Provider
history = append(history, core.Message{Role: core.RoleAssistant, Content: response.ContentParts})
```

| 参数 | OpenAI Responses | OpenAI Chat Completions | Anthropic | Gemini |
|---|---|---|---|---|
| `Effort: none` | `reasoning.effort` | `reasoning_effort` | `thinking.type = disabled` | `thinkingBudget = 0` |
| `Effort: minimal` | `reasoning.effort` | `reasoning_effort` | 不支持 | `thinkingLevel = MINIMAL` |
| `Effort: low` / `medium` / `high` | `reasoning.effort` | `reasoning_effort` | `output_config.effort` | `thinkingLevel` 大写同名值 |
| `Effort: xhigh` / `max` | `reasoning.effort` | `reasoning_effort` | `output_config.effort` | 不支持 |
| `BudgetTokens` | 不支持 | 不支持 | `thinking.type = enabled` + `budget_tokens` | `thinkingBudget` |
| `IncludeContent: true` | `reasoning.summary = auto` | 不支持 | `thinking.display = summarized`，没有 thinking 对象时用 `adaptive` | `includeThoughts = true` |

"不支持" 时报 `SDK_UNSUPPORTED_FEATURE`，不就近替换档位；OpenAI、Anthropic 可通过 `Effort` 传入 `xhigh`、`max`，可用性取决于实际模型。

- 响应：`ContentParts` 按厂商原始顺序包含 `core.PartReasoning` 片段，字段为 `ID`（仅 OpenAI Responses 非空）、`ReasoningText`（思考摘要或思考文本，厂商未返回为 `nil`）、`Signature`（Anthropic 签名或 `redacted_thinking.data`、OpenAI `encrypted_content`、Gemini `thoughtSignature` 的标准 base64）与 `Redacted`；`Text` 与 `ToolCalls` 不包含思考内容。
- 流式：思考文本以 `reasoning_delta` 事件发出，签名与 `ID` 只出现在 `completed` 事件的 `Response` 中。
- 用量：`Usage.ReasoningTokens` 取厂商推理 token 数，Anthropic 为 `output_tokens_details.thinking_tokens`。
- 冲突键：`Reasoning` 已设置时，OpenAI Responses 的 `reasoning`、Chat Completions 的 `reasoning_effort`、Anthropic 的 `thinking`、Gemini 的 `generationConfig.thinkingConfig` 不能再出现在 `ProviderOptions` 中。Anthropic `ProviderOptions["output_config"]` 按子键合并：`effort`（请求设置了 `Reasoning.Effort` 时）与 `format`（请求设置了 `ResponseFormat` 时）由本库写入，重名报 `CONFIG_INVALID`，其余子键原样合并。

### 缓存断点（prompt caching）
text、image、file、tool_call、tool_result 片段与 `ToolDefinition` 可设置 `CacheControl`，表示 Anthropic 的缓存断点；`Type` 只允许 `core.CacheControlEphemeral`，`TTL` 可选 `core.CacheTTL5m` / `core.CacheTTL1h`，为空时不发送，由厂商按 `5m` 处理。只有 Anthropic 实例声明 `core.FeaturePromptCaching`，可先用 `Supports` 判断：
```go
cacheControl := &core.CacheControl{
	Type: core.CacheControlEphemeral,
	TTL:  core.CacheTTL1h,
}
documentPart := core.TextPart("以下是上海近十年的逐日气象记录，供后续问题引用。")
documentPart.CacheControl = cacheControl

response, err := client.Generate(ctx, &core.ModelRequest{
	Provider: "anthropic",
	Messages: []core.Message{{
		Role: core.RoleUser,
		Content: []core.ContentPart{
			documentPart,

			core.TextPart("今天适合户外跑步吗"),
		},
	}},
})
if err != nil {
	return err
}

fmt.Println(response.Usage.CachedInputTokens)
```

- Anthropic：同位置的 `text` / `image` / `document` / `tool_use` / `tool_result` 块或 `tools[]` 中的工具定义加 `cache_control`，不发送 beta 头。`system` 一律按消息顺序与片段顺序每个 text 片段一个块，块之间不插入分隔符，带断点的片段对应块加 `cache_control`。system 消息中带断点的 image 片段报 `SDK_UNSUPPORTED_FEATURE`。
- OpenAI（Responses 与 Chat Completions）与 Gemini：任一片段或工具定义带 `CacheControl` 时在发出请求前报 `SDK_UNSUPPORTED_FEATURE`，OpenAI 为自动前缀缓存，Gemini 显式缓存需要先创建 `cachedContent` 资源。
- 校验：`Type` 不是 `ephemeral`、`TTL` 不是 `5m` / `1h`，或 reasoning 片段带 `CacheControl` 时报 `CONFIG_INVALID`。断点数量上限、`1h` 断点须在 `5m` 断点之前等厂商规则不在本地校验，由厂商返回错误。
- 自动缓存的顶层 `cache_control` 可经 `ProviderOptions` 透传；缓存命中经 `Usage.CachedInputTokens` 返回。

### 厂商原生参数
配置中的 `native_options` 与请求的 `ProviderOptions` 合并（请求级优先）后，经 SDK 官方 extra body 机制写入请求体：OpenAI 与 Anthropic 为 `option.WithJSONSet`，Gemini 为 `HTTPOptions.ExtraBody`。键名与适配器已映射的字段（如 `model`、`messages`、`tools`）重名时报 `CONFIG_INVALID`；下例的 `reasoning` 只在请求未设置 `Reasoning` 时允许：
```go
response, err := client.Generate(ctx, &core.ModelRequest{
	Provider: "openai",
	Messages: []core.Message{core.TextMessage(core.RoleUser, "解释量子纠缠")},
	ProviderOptions: map[string]any{
		"reasoning":    map[string]any{"effort": "low"},
		"service_tier": "flex",
	},
})
if err != nil {
	return err
}

fmt.Println(response.Text)
```

### 多个 Provider 实例
`providers` 的键是实例名，`type` 指定厂商；OpenAI 兼容端点用 `type: openai` 加 `api: chat_completions`，同样经官方 OpenAI SDK 调用：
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

请求里的 `Provider` 填实例名：
```go
for _, capability := range client.ListProviders() {
	fmt.Println(capability.Provider, capability.Features)
}

for _, provider := range []string{"openai", "deepseek", "local_vllm"} {
	response, err := client.Generate(ctx, &core.ModelRequest{
		Provider: provider,
		Messages: []core.Message{core.TextMessage(core.RoleUser, "只回复 ok")},
	})
	if err != nil {
		fmt.Println(provider, "失败：", err)
		continue
	}

	fmt.Println(provider, response.Text)
}
```

### 图片生成
在 Provider 实例上配置图片模型 `default_image_model`；OpenAI 用 `image_api` 选择 `images`（默认，Images API）或 `responses`（Responses API 的 `image_generation` 工具，`default_model` 作为对话模型）。Anthropic 没有图片生成能力，调用时报 `SDK_UNSUPPORTED_FEATURE`：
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

文生图。`GenerateImage` 失败返回 `*commonllm.Error`；`GeneratedImage.Data` 为图片字节，`MimeType` 为其类型：
```go
response, err := client.GenerateImage(ctx, &core.ImageRequest{
	Provider:     "openai",
	Prompt:       "一只橘猫坐在窗台上，水彩风格",
	Size:         "1024x1024",
	Quality:      "low",
	OutputFormat: "png",
})
if err != nil {
	return err
}

for index, image := range response.Images {
	fileName := fmt.Sprintf("cat-%d.%s", index, strings.TrimPrefix(image.MimeType, "image/"))
	if err := os.WriteFile(fileName, image.Data, 0o644); err != nil {
		return err
	}

	if image.RevisedPrompt != nil {
		fmt.Println("revisedPrompt:", *image.RevisedPrompt)
	}
}
```

图生图与蒙版。`Images` 有值即图生图（OpenAI Images 路径调用 `images.edit`，超过 16 张报 `CONFIG_INVALID`）；`Mask` 只支持 OpenAI，且需要同时提供 `Images`。输入图片可由字节、文件路径或 URL（仅 OpenAI Responses 路径）构造，无法识别 MIME 类型时报 `CONFIG_INVALID`：
```go
photo, err := core.ImageFromFile("photo.png")
if err != nil {
	return err
}

mask, err := core.ImageFromFile("mask.png")
if err != nil {
	return err
}

logoBytes, err := os.ReadFile("logo.png")
if err != nil {
	return err
}

logo := core.ImageFromBytes(logoBytes, "image/png")

response, err := client.GenerateImage(ctx, &core.ImageRequest{
	Provider: "openai",
	Prompt:   "把窗外换成雪景，并在右下角放上 logo",
	Images:   []core.ImageInput{photo, logo},
	Mask:     &mask,
})
if err != nil {
	return err
}

fmt.Println(len(response.Images))
```

流式输出。`StreamImage` 返回 `iter.Seq[core.ImageEvent]`，不返回 error，失败以唯一的 `error` 终止事件结束；`PartialImages` 只用于流式（非流式 `GenerateImage` 设置该字段，含 0，报 `SDK_UNSUPPORTED_FEATURE`），OpenAI 两条路径支持 0 到 3 张部分图片；`usage` 事件只在厂商返回过用量时发出，流式不提供 `RawResponse`：
```go
partialImages := 2

for event := range client.StreamImage(ctx, &core.ImageRequest{
	Provider:      "openai",
	Prompt:        "城市夜景，赛博朋克风格",
	PartialImages: &partialImages,
}) {
	switch event.Type {
	case core.ImageEventPartialImage:
		fmt.Println("部分图片", event.ImageIndex, event.PartialIndex, len(event.Data))
	case core.ImageEventImageCompleted:
		fmt.Println("图片完成", event.ImageIndex, event.Image.MimeType)
	case core.ImageEventError:
		return fmt.Errorf("图片生成失败：%s %s", event.Error.Category, event.Error.Message)
	case core.ImageEventCompleted:
		fmt.Println("共", len(event.Response.Images), "张")
	}
}
```

多张生成。OpenAI Images 路径原生支持 `N`（1 到 10，一次请求，超过 10 报 `CONFIG_INVALID`）；OpenAI Responses 路径与 Gemini 在库内循环 `N` 次，并发数由 `image_concurrency` 控制（默认 1，串行）。任一次失败则整个调用失败并返回该次错误，已生成的图片不返回，未开始的请求不再发出，进行中的请求取消；结果按调用顺序排列，用量逐项求和，`ID` 与 `RequestID` 取最后一次，`IncludeRawResponse` 时 `RawResponse` 为各次原始响应组成的 JSON 数组。流式时按顺序逐次请求，`ImageIndex` 区分第几张：
```go
count := 3

response, err := client.GenerateImage(ctx, &core.ImageRequest{
	Provider:    "gemini",
	Prompt:      "极简风格的山脉插画",
	N:           &count,
	AspectRatio: "16:9",
	ImageSize:   "2K",
})
if err != nil {
	return err
}

fmt.Println(len(response.Images), response.Text)
```

各路径支持的参数（请求了所选路径不支持的字段一律报 `SDK_UNSUPPORTED_FEATURE`，不静默忽略）：

| 参数 | OpenAI Images | OpenAI Responses | Gemini |
|---|---|---|---|
| `Images`（图生图） | 支持，最多 16 张，不支持 URL | 支持，含 URL | 支持，不支持 URL |
| `Mask` | 支持 | 支持（`input_image_mask`） | 不支持 |
| `N` | 原生 | 库内循环 | 库内循环 |
| `Size`、`Quality`、`OutputFormat`、`OutputCompression`、`Background` | 支持 | 支持（工具参数） | 不支持 |
| `AspectRatio`、`ImageSize` | 不支持 | 不支持 | 支持（`imageConfig`） |
| `PartialImages`（仅流式） | 支持 | 支持 | 不支持 |
| `ProviderOptions` | 经 `SetExtraFields` 透传 | 经 `option.WithJSONSet` 透传 | 经 `HTTPOptions.ExtraBody` 透传 |

图片请求只透传请求级 `ProviderOptions`，不附加配置中的 `native_options`。Responses 路径的多轮修改可通过 `ProviderOptions` 传入 `previous_response_id`。能力可用 `client.Image(provider)` 取得 `ImageClient` 后查询：`Supports(core.FeatureImageMask)` 等，能力名为 `image_generation`、`image_edit`、`image_mask`、`image_streaming`、`image_multiple`。

### 文本向量化（embeddings）
在 Provider 实例上配置向量模型 `default_embedding_model`，请求超时沿用实例的 `timeout_seconds`。OpenAI（不区分 `api`）调用 `embeddings` 接口，Gemini 调用 `batchEmbedContents`；Anthropic 没有向量化能力，`Embed` 与 `Embedding("anthropic")` 报 `SDK_UNSUPPORTED_FEATURE`：
```yaml
providers:
  openai:
    enabled: true
    api_key: ${OPENAI_API_KEY}
    default_embedding_model: text-embedding-3-small
  gemini:
    enabled: true
    api_key: ${GEMINI_API_KEY}
    default_embedding_model: gemini-embedding-001
```

`Embed` 失败返回 `*commonllm.Error`；`Embeddings` 与 `Inputs` 一一对应，`Index` 为输入下标，`Vector` 为 `[]float64`：
```go
dimensions := 256

response, err := client.Embed(ctx, &core.EmbeddingRequest{
	Provider:   "gemini",
	Inputs:     []string{"上海今天天气如何", "北京明天会下雨吗"},
	Dimensions: &dimensions,
	TaskType:   core.EmbeddingTaskRetrievalQuery,
})
if err != nil {
	return err
}

for _, embedding := range response.Embeddings {
	fmt.Println(embedding.Index, len(embedding.Vector))
}
```

| 字段 | OpenAI | Gemini |
|---|---|---|
| `Inputs` | `input`，始终以数组发送 | 每条输入对应一个 `requests[]` 项 |
| `Dimensions` | `dimensions` | 每个 `requests[]` 项的 `outputDimensionality` |
| `TaskType` | 不支持，报 `SDK_UNSUPPORTED_FEATURE` | 转为大写后写入 `taskType`（如 `RETRIEVAL_QUERY`） |
| `ProviderOptions` | 经 `SetExtraFields` 透传；`model`、`input`、`dimensions`、`encoding_format` 重名报 `CONFIG_INVALID` | 经 `HTTPOptions.ExtraBody` 透传；`requests` 重名报 `CONFIG_INVALID` |
| `Usage.InputTokens` | `usage.prompt_tokens` | `nil` |
| `RequestID` | 响应头 `x-request-id` | `nil` |

- 本地校验（不发出请求，报 `CONFIG_INVALID`）：`Inputs` 为空、含空字符串、`Dimensions` 小于 1、请求 `Model` 与 `default_embedding_model` 都为空。只含空白的字符串原样发送。
- OpenAI 请求显式发送 `encoding_format: float`；返回的 `data[]` 按 `index` 排回输入顺序。厂商返回的向量数量或下标与输入不符时报 `PROVIDER_ERROR`（不可重试）。
- 只透传请求级 `ProviderOptions`，不附加配置中的 `native_options`；不做超过厂商上限时的自动分批。能力名为 `embeddings`，`client.Embedding(provider)` 取得 `EmbeddingClient` 后可调用 `Supports`、`NativeClient`。

### Coding Agent
在配置中启用 Agent：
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

`Run` 不返回 error，失败（包括 CLI 不存在、工作目录非法等预检失败）以 `Status = failed` 且 `Error` 非空的结果返回：
```go
agent, err := client.Agent(core.AgentClaudeCode)
if err != nil {
	return err
}

result := agent.Run(ctx, &core.AgentRequest{
	Prompt:           "读取 README.md 并用一句话总结",
	WorkingDirectory: "./workspace",
	AllowedTools:     []string{"Read", "Grep"},
})
if result.Status != core.AgentStatusCompleted {
	return fmt.Errorf("run 失败：%s %s", result.Error.Category, result.Error.Message)
}

fmt.Println(result.FinalText)
if result.Usage != nil && result.Usage.CostUSD != nil {
	fmt.Println("costUsd:", *result.Usage.CostUSD)
}
```

流式执行、中断与续接。`RunStream` 以唯一的 `completed` / `failed` / `cancelled` 终止事件结束；`Interrupt` 对 Claude Code 结束进程组，对 Codex 发送 `turn/interrupt`：
```go
agent, err := client.Agent(core.AgentCodex)
if err != nil {
	return err
}

sessionID := ""
for event := range agent.RunStream(ctx, &core.AgentRequest{Prompt: "列出当前目录的文件并解释用途"}) {
	switch event.Type {
	case core.AgentEventMessage:
		if !event.IsDelta {
			fmt.Println("assistant:", event.Text)
		}
	case core.AgentEventToolStarted:
		fmt.Println("tool:", *event.ToolName)
	case core.AgentEventFileChanged:
		fmt.Println("changes:", event.Changes)
	case core.AgentEventCompleted, core.AgentEventFailed, core.AgentEventCancelled:
		if event.Result.SessionID != nil {
			sessionID = *event.Result.SessionID
		}
	}
}

if sessionID != "" {
	followUp := agent.Resume(ctx, sessionID, &core.AgentRequest{Prompt: "刚才读了哪些文件？"})
	fmt.Println(followUp.Status, followUp.FinalText)
}
```

中断进行中的 run：
```go
for event := range agent.RunStream(ctx, &core.AgentRequest{Prompt: "重构整个项目"}) {
	if event.Type == core.AgentEventStarted {
		if err := agent.Interrupt(ctx, event.RunID); err != nil {
			return err
		}
	}

	if event.Type == core.AgentEventCancelled {
		fmt.Println("已取消：", event.RunID)
	}
}
```

审批处理器只对 Codex 生效。未提供时一律回复 `decline`，同时发出 `approval_requested` 事件；Claude Code CLI 不支持运行中审批，传入时报 `SDK_UNSUPPORTED_FEATURE`：
```go
result := agent.Run(ctx, &core.AgentRequest{
	Prompt:      "运行单元测试并修复失败用例",
	SandboxMode: "workspace-write",
	ApprovalHandler: func(ctx context.Context, approval core.ApprovalRequest) (core.ApprovalDecision, error) {
		if approval.Kind == core.ApprovalKindCommand && strings.HasPrefix(approval.Summary, "go test") {
			return core.DecisionApprove, nil
		}

		return core.DecisionDecline, nil
	},
})
fmt.Println(result.Status)
```

权限与沙箱默认值：

| 项 | 默认 | 说明 |
|---|---|---|
| Claude Code `permission_mode` | `default` | 当前 CLI 的 `--permission-mode` 没有 `default` 取值时不传参；其他不支持的取值报 `SDK_UNSUPPORTED_FEATURE` |
| Claude Code `allowed_tools` | `[]` | 未列入的写操作与 shell 被 CLI 拒绝，体现为 `approval_requested`（`decision: decline`） |
| Codex `sandbox_mode` | `workspace-write` | 只允许写工作目录 |
| Codex `approvalPolicy` | `on-request` | 可经 `nativeOptions` 覆盖 |
| Codex 网络访问 | 关闭 | 需经 `nativeOptions` 透传 `thread/start` 的 `config` 显式开启 |
| 审批处理器 | 未提供时一律 `decline` | |
| `bypassPermissions` / `danger-full-access` | 不作为默认值 | 仅在配置或请求中显式指定时使用，并输出 WARN 日志 |

其他行为：工作目录必须存在且是目录；子进程只继承 `PATH`、`HOME` 等运行必需变量与 `env_allowlist` / `EnvAllowlist` 中的变量；超时或取消时先向进程组发送 SIGTERM，`kill_grace_seconds` 后发送 SIGKILL；单个客户端同时运行数超过 `max_concurrent_runs` 时报 `RATE_LIMITED`。Claude Code 的 `NativeOptions` 键为不带 `--` 的长参数名（如 `max-budget-usd`），必须出现在 `claude -p --help` 中。

### 自定义配置来源
实现 `config.ConfigProvider`（或使用 `config.ConfigProviderFunc`）即可从数据库等来源加载配置。文档键名与配置文件一致，可用 `SetPath` 按点分路径写入：
```go
provider := config.ConfigProviderFunc(func(ctx context.Context) (config.Document, error) {
	document := config.Document{}
	document.SetPath("providers.openai.enabled", true)
	document.SetPath("providers.openai.api_key", os.Getenv("OPENAI_API_KEY"))
	document.SetPath("providers.openai.default_model", "gpt-5")
	document.SetPath("common.max_retries", 1)

	return document, nil
})

client, err := commonllm.Create(ctx, commonllm.Options{ConfigProvider: provider})
if err != nil {
	return err
}
defer client.Close()

// 配置来源更新后重新加载，失败时继续使用旧配置
if err := client.Reload(ctx); err != nil {
	fmt.Println("reload 失败：", err)
}

fmt.Println(client.Config().Providers["openai"])
```

`Reload` 重新执行全部来源加载与校验；失败时保留旧配置并返回 `CONFIG_INVALID`。成功后旧模型客户端在进行中的门面调用结束后关闭，旧 Agent 客户端上进行中的 run 继续运行至结束。

### 访问原生客户端
尚未统一的新能力可以直接使用官方 SDK 客户端。`NativeClient()` 返回值类型：OpenAI 为 `openai.Client`，Anthropic 为 `anthropic.Client`，Gemini 为 `*genai.Client`：
```go
modelClient, err := client.Model("openai")
if err != nil {
	return err
}

native, isOpenAI := modelClient.NativeClient().(openai.Client)
if !isOpenAI {
	return fmt.Errorf("openai 实例的原生客户端类型不符")
}

models, err := native.Models.List(ctx)
if err != nil {
	return err
}

fmt.Println(len(models.Data))
```

## 配置
配置文件查找顺序：`Options.ConfigPath` > 环境变量 `COMMON_LLM_CONFIG` > 当前目录 `common-llm.yaml`；按扩展名识别 YAML（`.yaml` / `.yml`）或 JSON。三者都不存在且没有其他来源时报 `CONFIG_INVALID`。

优先级从高到低：`Options.Overrides`（运行时覆盖）> `Options.ConfigProvider` > 配置文件 > 默认值。按字段合并：高优先级来源中出现的字段覆盖低优先级同名字段，未出现的字段保留。

环境变量只通过引用生效，只替换字符串值，不替换键名：

| 写法 | 结果 |
|---|---|
| `${NAME}` | 替换为变量值；变量不存在时为空字符串，必填字段为空时报错并写出缺失的变量名 |
| `${NAME:-default}` | 变量不存在或为空时使用 `default` |
| `$${NAME}` | 字面量 `${NAME}` |

常用字段（完整示例见本目录 `common-llm.example.yaml`）：

| 字段 | 默认 | 说明 |
|---|---|---|
| `common.timeout_seconds` | `120` | 单次模型请求超时 |
| `common.connect_timeout_seconds` | `10` | 连接超时 |
| `common.max_retries` | `2` | 交给 SDK 的重试次数，Gemini 映射为 `attempts = max_retries + 1` |
| `common.log_level` | `INFO` | `DEBUG` / `INFO` / `WARN` / `ERROR` |
| `providers.<实例名>.type` | 实例名 | `openai` / `anthropic` / `gemini`，实例名不是三者之一时必填 |
| `providers.<实例名>.api` | `responses` | 仅 `type: openai`：`responses` / `chat_completions` |
| `providers.<实例名>.enabled` | `false` | |
| `providers.<实例名>.api_key` | 无 | 启用时必填，建议写成 `${...}` 引用 |
| `providers.<实例名>.base_url` | SDK 默认值 | |
| `providers.<实例名>.default_model` | 无 | 请求未指定 `Model` 时使用 |
| `providers.<实例名>.timeout_seconds` / `max_retries` | 继承 `common` | |
| `providers.<实例名>.native_options` | `{}` | 每次请求附加的原生参数；Anthropic 的 `max_tokens` 作为 `MaxOutputTokens` 的默认值 |
| `providers.<实例名>.default_image_model` | 无 | 图片模型，请求未指定 `Model` 时使用，两者都没有报 `CONFIG_INVALID` |
| `providers.<实例名>.image_api` | `images` | 仅 `type: openai`：`images` / `responses` |
| `providers.<实例名>.image_concurrency` | `1` | 库内循环生成多张时的并发数，不能小于 1 |
| `providers.<实例名>.image_timeout_seconds` | 继承本实例 `timeout_seconds` | 图片生成单次请求超时 |
| `providers.<实例名>.default_embedding_model` | 无 | 向量模型，请求未指定 `Model` 时使用，两者都没有报 `CONFIG_INVALID`；仅 `type: openai` / `gemini` 生效 |
| `agents.<claude_code\|codex>.enabled` | `false` | |
| `agents.*.auth_mode` | `cli_existing_session` | `api_key` / `cli_existing_session` / `vendor_supported` |
| `agents.*.api_key` | 无 | `auth_mode: api_key` 时必填 |
| `agents.*.executable_path` | `claude` / `codex` | 在 `PATH` 中查找，也可写绝对路径 |
| `agents.codex.home_directory` | 无 | Codex 的 `CODEX_HOME`，`auth_mode: api_key` 时必填 |
| `agents.*.working_directory` | 无 | 请求未指定时使用，两者都没有报 `CONFIG_INVALID` |
| `agents.*.timeout_seconds` | `600` | 整次 run 的总时长 |
| `agents.*.permission_mode` | `default` | Claude Code |
| `agents.*.allowed_tools` | `[]` | Claude Code |
| `agents.*.sandbox_mode` | `workspace-write` | Codex |
| `agents.*.env_allowlist` | `[]` | 允许子进程继承的环境变量 |
| `agents.*.max_concurrent_runs` | `4` | |
| `agents.*.max_input_images` | Claude Code 90，Codex 不限张数 | `ephemeral` 单次图片数量上限，配置时须为正整数 |
| `agents.*.max_input_image_bytes` | Claude Code 20000000，Codex 4194304 | `ephemeral` 单次图片解码后合计字节上限，配置时须为正整数 |
| `agents.*.max_output_bytes` | `10485760` | 单次 run 标准输出累计上限 |
| `agents.*.max_line_bytes` | `8388608` | 单行 JSONL 上限 |
| `agents.*.max_tool_output_chars` | `4000` | `tool_completed.output` 截断长度（按码点） |
| `agents.*.kill_grace_seconds` | `5` | SIGTERM 到 SIGKILL 的等待时间 |
| `agents.*.collect_events` | `false` | `Run` 的结果是否附带全部事件 |

认证：

| 场景 | 方式 |
|---|---|
| 模型 API | 各 Provider 的 `api_key`；Anthropic 客户端不读取 `ANTHROPIC_*` 环境变量 |
| Claude Code `api_key` | 子进程环境注入 `ANTHROPIC_API_KEY` |
| Claude Code `cli_existing_session` | 复用本机 Claude Code 登录 |
| Codex 普通模式 `api_key` | 以 `home_directory` 作为 `CODEX_HOME`，在其中调用 `account/login/start` 登录，不改写用户 `~/.codex` |
| Codex `cli_existing_session` | 复用本机 Codex 登录，启动时用 `account/read` 校验，未登录报 `AUTH_MISSING` |

第三方产品不得复用用户的个人订阅登录（Claude.ai、ChatGPT 订阅），对外提供服务时请使用 API key；Claude Agent 按 Anthropic Commercial Terms 使用 API key。真实的 `common-llm.yaml` 与 `common-llm.json` 已在本目录 `.gitignore` 中忽略。

## 错误处理
`Generate`、`GenerateImage`、`Model`、`Image`、`Agent`、`Interrupt`、`Capabilities`、`Reload` 返回 `error`，类型为 `*commonllm.Error`（即 `*core.Error`），`Info` 字段为跨语言统一的 `ErrorInfo`：
```go
_, err := client.Generate(ctx, &core.ModelRequest{
	Provider: "openai",
	Messages: []core.Message{core.TextMessage(core.RoleUser, "hello")},
})

var commonErr *commonllm.Error
if errors.As(err, &commonErr) {
	fmt.Println(commonErr.Info.Category, commonErr.Info.Retriable, commonErr.Info.Message)

	if commonErr.Info.StatusCode != nil {
		fmt.Println("statusCode:", *commonErr.Info.StatusCode)
	}

	if commonErr.Category() == core.CategoryRateLimited {
		fmt.Println("稍后重试")
	}
}
```

`Stream`、`StreamImage`、`Run`、`RunStream` 不返回 error：`Stream` 与 `StreamImage` 以唯一的 `error` 终止事件结束（`event.Error`），`Run` 返回 `Status = failed` 且 `Error` 非空的结果，`RunStream` 以唯一的 `failed` 终止事件结束，取消时为 `cancelled`。预检失败（Provider 不存在、配置非法、CLI 不存在、工作目录非法）同样按此返回。错误消息与 `cause` 已脱敏，不含 key、token 与 prompt 正文。

| category | 触发条件 | 可重试 |
|---|---|---|
| `CONFIG_INVALID` | 配置缺失、取值非法、`ProviderOptions` 键冲突、reload 失败 | 否 |
| `AUTH_MISSING` | 需要的 key 为空、CLI 未登录 | 否 |
| `AUTH_FAILED` | HTTP 401；Gemini 400 且详情含 `API_KEY_INVALID` | 否 |
| `PERMISSION_DENIED` | HTTP 403 | 否 |
| `MODEL_UNAVAILABLE` | HTTP 404 | 否 |
| `RATE_LIMITED` | HTTP 429（非额度类）、本地并发上限 | 是 |
| `QUOTA_EXCEEDED` | HTTP 402 或 429，且厂商明确返回额度、余额、预算或账单错误 | 否 |
| `TIMEOUT` | HTTP 408、请求或 run 超时 | 是 |
| `CANCELLED` | 调用方取消 | 否 |
| `NETWORK_ERROR` | 连接失败、DNS、连接中断 | 是 |
| `PROVIDER_ERROR` | 5xx（可重试）、其余 4xx 与 Agent 报告的失败（不可重试） | 视状态码 |
| `SDK_UNSUPPORTED_FEATURE` | 请求了 Provider、Agent 或 CLI 版本不支持的能力 | 否 |
| `CLI_NOT_FOUND` | 可执行文件不存在 | 否 |
| `CLI_VERSION_UNSUPPORTED` | `--version` 解析出的版本低于最低支持版本 | 否 |
| `CLI_PROCESS_FAILED` | 非零退出且无可解析的结果、输出超限；`--version` 非零退出、被信号结束、超时或无法启动（消息含命令、退出码或原因与 stderr 末尾） | 否 |
| `CLI_PROTOCOL_ERROR` | JSONL / JSON-RPC 不符合协议、握手失败、单行超限；`--version` 退出码为 0 但解析不到版本号 | 否 |
| `AGENT_APPROVAL_REQUIRED` | 操作需要审批但被拒绝导致 run 失败 | 否 |
| `SANDBOX_DENIED` | 沙箱拒绝的操作导致 run 失败 | 否 |
| `INTERNAL_ERROR` | 本库自身缺陷 | 否 |

OpenAI Responses 和 Chat Completions 会在 SDK 重试前检查错误体。`insufficient_quota`、`credit_balance_exhausted` 和组织、项目、密钥预算耗尽只请求一次，保留厂商错误码。普通 429 仍按 `max_retries` 处理。兼容端的 HTTP 402 与 `Insufficient Balance`、Anthropic 的 HTTP 402 与 `billing_error` 也会归入额度错误。仅凭 402 无法确定欠费原因，此时保留 `PROVIDER_ERROR`。

图片生成补充：OpenAI 内容审核拒绝（如 `moderation_blocked`）为 `PROVIDER_ERROR`，不可重试，`vendorCode` 为厂商错误码；Gemini 响应中没有图片（如 `finishReason` 为 `IMAGE_SAFETY`）为 `PROVIDER_ERROR`，`vendorCode` 为 finishReason；对 Anthropic 调用图片生成或请求了路径不支持的字段为 `SDK_UNSUPPORTED_FEATURE`；输入图片无法识别 MIME 类型为 `CONFIG_INVALID`。

## CLI 发现与受限调用
`v1.0.2` 的 `ephemeral` 模式支持 Claude Code 和 Codex 多图输入。使用 `auth_mode=api_key` 时，Codex 会核对登录回执。发现重复或错配的回复、登录报错或账号类型不符时停止发送。

Claude Code 可能把同一次回复分成多段。后续普通内容块不会清除先前的失败原因。出现 `is_error=true` 时，结合账单、权限、模型可用性及额度信息处理。`seven_day_overage_included` 与其他周额度窗口一样保留可得的重置时间。

Codex 发送正文或附件前会核对握手期间的限制通知、工具配置和指定型号。使用别名时请同时传入目录返回的模型信息，以便核实实际型号。临时执行会保留本轮确认的额度窗口和恢复时间。遇到冲突的工具快照或重复结束原因时，请停止执行整组工具，并从错误的执行信息读取可用的计量数据。

`Agent(name)` 保留 `(core.AgentClient, error)` 返回类型，原有实现无需增加登录方法。取得客户端并检查错误后，使用 `loginAgent, ok := agent.(core.LoginAgentClient)` 判断是否支持登录查询。仅在 `ok` 为真时调用登录方法。

1. 调用 `commonllm.DiscoverCLI("codex")` 只读查找安装位置，Claude Code 使用 `claude_code`。按 PATH、版本管理器、用户目录、系统目录与桌面应用查找。未找到时返回空值。安装版本可以未知，实际版本由运行时探测核对。
2. 宿主核验可执行文件后，把核准的绝对路径写入对应 Agent 的 `executable_path`。指定路径不可用时直接拒绝。启用 `cli_existing_session` 并取得授权后，用 `loginAgent.LoginStatus(ctx, "current_account")` 检查登录。仅返回状态和可得的到期时间。`isolated` 不读取本机身份。
3. `AgentRequest` 的 `ExecutionMode` 默认 `standard`。设置 `ephemeral` 后直接通过 CLI 协议运行单轮任务。`Scope` 默认为 `isolated`，使用本机登录须显式选择 `current_account`。受限模式不接受恢复会话、工作目录、工具白名单或原生配置覆盖。Claude Code 禁用持久化和内置工具，Codex 请求临时只读线程并禁止联网。握手不满足限制时拒绝发送提示词。
4. Codex 生图须单独选择 `ephemeral_image`，将 `OutputDirectory` 指向宿主授权且存在的绝对目录。成功时从 `result.Artifacts` 读取本轮 PNG 文件的路径、线程和任务标识。只接收单个不超过 10 MiB 的普通文件。宿主复核归属和访问权限后使用，并负责清理交付文件。

### 单轮请求与模型目录
- API 目录单页默认最多 4194304 字节。通过 `CatalogOptions` 的 `MaxResponseBytes` 指定 1 至 4194304，例如 2097152。Go 中零值表示使用默认上限。仅丢弃无有效 ID 的记录时，`DiscardedRows` 计数增加。分页未完成或能力声明含糊时检查 `partial` 和告警。重复型号明确否定优先，档位取交集，已知容量取小值。
- API 请求绑定 `ModelInfo` 时，所选模型的 `vision`、`file_input` 或 `tools` 明确为 false，会在发送对应的图片、文件或工具定义前返回 `SDK_UNSUPPORTED_FEATURE`。能力缺失时仍按协议校验，宿主自行决定是否放行。
- 在 `ephemeral` 模式下，用 `AgentRequest` 的 `Images` 传入多张 `core.ImageBase64Part`。提示词在前，图片按原顺序追加。只接受标准 Base64，禁止引用外部 URL、文件或本地路径。传入 `ModelInfo` 时须与所选模型匹配。
- Claude Code 接受 PNG、JPEG、WebP。目录未声明 `vision` 时允许读图，明确为 `false` 时拒绝。默认最多 90 张，解码后合计最多 20 MB（20000000 字节）。Codex 只接受 PNG、JPEG，需明确声明 `vision=true`，默认合计最多 4 MiB。
- 在 `agents.claude_code` 或 `agents.codex` 下分别设置 `max_input_images` 和 `max_input_image_bytes`。超限时在启动 CLI 前拒绝，服务端仍可能有更严格的限制。仅 Codex `ephemeral` 支持 `Tools`，`ephemeral_image` 专用于生图。
- Claude Code 返回 `subtype=success` 且 `is_error=true` 时，任务失败。读取错误类别、用量和可得的额度窗口，区分未登录、余额不足、额度耗尽和临时限流。
- Codex 受限任务在 `auth_mode=api_key` 时使用临时 `CODEX_HOME`。建线程前通过 `account/login/start` 登录并核对 `apiKey` 回执。登录失败时不发送正文或图片，结束后清理临时目录。
- `ToolDefinition` 的名称必须唯一，参数定义须为对象类型。通过 [Codex App Server](https://developers.openai.com/codex/app-server/) 单轮 `outputSchema` 限制提案，成功时从 `result.ToolCalls` 读取本地 ID、名称和 JSON 对象字符串。库检查名称和 JSON 完整性，宿主按工具定义校验参数值、确认权限并执行。提案不会注册为 CLI 内置工具。
- 取消单次 API 流使用 `context.WithCancel`，CLI 用 `agent.Interrupt(ctx, runID)`。保留发起请求时的客户端引用。断流先核对派发证据和用量，OpenAI 与 Anthropic 的 `RequestID` 在响应头可得时保留。Token 缺失记未知。关闭重试须将 `common.max_retries` 设为 0。

### 调用结果与兼容性
- 同一目录中重复型号的能力取更严格的声明，`ContextWindowTokens` 保存可得的上下文窗口。将选中的模型信息传入请求，`SupportsFastMode` 明确为 false 时拒绝等效的快速等级和原生选项。
- Fast 独立于思考档位。Anthropic Messages 在支持的模型上使用 `speed=fast/standard`，Gemini Developer API 使用 `serviceTier=priority/standard`。按回执判断实际等级，缺少回执时保留未知，禁止据此重发。
- 工具增量仅用于展示。只在正常终态使用校验通过的整组调用。截断、过滤时调用集合为空，非法标识、参数或流式快照冲突可触发 `PROVIDER_ERROR`。`IDSource` 为 `local` 的标识仅用于本地关联。
- 从 `result.Execution` 或错误信息的对应字段读取派发状态、失败确认、终止原因、计量和实际等级。默认序列化保留原格式，持久化这些证据时须单独提取。断流、存在输出或用量时，先核对实际执行情况再决定是否重试。

## 查询模型与可选档位
启用 `agents.claude_code` 后可调用 `llm.ListModels(ctx, "cli", "claude_code", "current_account")`。把最后一个参数传为空字符串时使用隔离配置。只有显式指定 `current_account` 才读取本机 CLI 用户配置。探测在临时工作目录执行，仅发送模型列表、当前设置和初始化控制请求，不发送聊天消息。查询超时上限为 15 秒。

结果按具体版本去重，包含 DisplayName、Aliases、IsDefault、DeclaredEfforts。档位未声明时返回空值，明确不支持时返回空列表。档位表示 CLI 声明，调用时仍需核验权限与适配器支持。旧版明确拒绝控制请求时优先读取当前设置，其次读取帮助示例。降级目录均标为 `partial`，示例不能证明调用权限。

同一入口支持 CLI `codex` 和已启用的 API 实例。例如 `llm.ListModels(ctx, "api", "openai", "")`。API 按配置地址和协议分页读取，拒绝重定向。Codex 通过 `model/list` 读取版本、默认档位、档位描述和服务等级。`ListModelsAll` 分来源报告失败，遇到重复游标或后页异常时保留已读结果和原因。重载会使旧查询结果失效，刷新不改当前选择。

`RefreshModels` 对同一客户端、配置、来源和作用域的并发查询只发起一次探测。查询结束后不缓存结果。用 `GetModel` 按具体 ID、别名或 `default` 选择模型。`GetModelCapabilities` 额外接受宿主允许的档位列表，仅缩小可选范围。缺少能力声明时保留默认，不自行补全。以下片段只组装请求，`workspace` 为已有工作目录。示例使用标准库 `slices`。

```go
catalog, err := llm.RefreshModels(ctx, "cli", "claude_code", "current_account")
if err != nil {
	return err
}

model := catalog.GetModelCapabilities("opus", []string{"low", "medium", "high", "xhigh"})
if model != nil && slices.Contains(model.SelectableEfforts, "xhigh") {
	request := &core.AgentRequest{
		Agent:            core.AgentClaudeCode,
		Prompt:           "检查当前目录中的测试覆盖范围",
		WorkingDirectory: workspace,
		Model:            model.ID,
		ModelInfo:        model,
		Reasoning: &core.Reasoning{
			Effort:         core.ReasoningEffortXHigh,
			IncludeContent: true,
		},
	}
	_ = request
}
```

### 分页与配置重载
下面的例子使用已启用的 Anthropic 实例。`Limit` 控制上游单页数量，范围为 1 至 1000。`MaxPages` 控制本次最多读取的页数，默认及上限均为 64。达到上限且还有下一页时，返回 `partial`、`page_limit` 和可续查的游标。仅在来源、实例和范围一致时复用游标。刷新合并时会区分所有查询选项。

```go
options := core.CatalogOptions{Source: "models", Limit: 50, MaxPages: 1, TimeoutSeconds: 8}
page, err := llm.RefreshModels(ctx, "api", "anthropic", "isolated", options)
if err != nil {
    return err
}
if llm.IsCatalogCurrent(page) && page.NextCursor != nil {
    options.Cursor = *page.NextCursor
    second, err := llm.ListModels(ctx, "api", "anthropic", "isolated", options)
    if err != nil {
        return err
    }
    fmt.Println(len(second.Models))
}
```

可用 `Source` 限定来源，API 用 `models`，Codex 用 `model/list`，Claude Code 用 `list_models`。指定来源时不接受其他来源的降级结果。`IncludeHidden` 默认关闭，开启后仍会过滤已退役型号。Claude Code 不支持游标、每页数量和隐藏项选项。超时单位为秒，CLI 保留 15 秒上限。

目录的 `ObservedAt` 是本次查询结束时的 Unix 秒。`IsCatalogCurrent` 只检查本客户端配置是否仍有效，账号实时权限需另行核验。`ModelRequest` 和 `AgentRequest` 都可以携带 `ModelInfo`。即使厂商没有声明档位，查询能力时传入的宿主限制也会生效。传入目录返回的原始对象，重载后重新查询。目录绑定、观测时间和续传消息的本地关联不会随 JSON 传递。

### 思考参数与内容
将 `ModelInfo` 和请求一起传入可校验模型、声明档位和宿主限制。更换账号、模型或地址后重新查询。手填 ID 且没有目录信息时只做适配器校验。缺省档位不发送。只有模型与适配器都支持时，才能用 `none` 显式关闭。Claude Code 的 `ultracode` 单独传布尔值，开启要求 `xhigh`，退出传 false。Codex 支持声明中的 `ultra` 和 `persistent`。Codex 与 OpenAI Responses 的 `SummaryMode` 可单独请求公开摘要。预算必须为正整数，不能和档位或同名原生参数同时传入。

Agent 默认不返回思考内容。打开 `IncludeContent` 后按顺序消费 `reasoning_started`、`reasoning_delta` 和 `reasoning_completed`。用运行 ID 和段 ID 关联，正文与 `ReasoningParts` 分开。父工具 ID 只标识调用关系。完整结果直接读取 `ReasoningParts`，无需开启事件收集。

API 响应仍保留原始协议片段。同一对话的工具续传使用 `Continuation` 并传入原提供商实例名。展示只读 `response.GetReasoningParts(true)`，其中不含签名和脱敏块。关闭展示时不要渲染思考增量、协议片段或原始事件。不要跨账号、地址或会话复用上下文。

`Reasoning` 的 `Fast` 与 `ServiceTier` 只能指定一项。Claude Code 的快速模式与 Ultracode 共同写入一次设置。Codex 优先使用目录声明的 `fast` 或 `priority`，关闭时使用 `default`。OpenAI 在未声明快速等级时使用 `priority`。未指定时不主动切换，启用前应核对服务价格和账号能力。Responses 不接受 `SummaryMode=none`，关闭摘要时省略该字段并关闭内容选项。

续传辅助方法保留签名和片段顺序。Anthropic 与 Gemini 思考片段缺少签名，或 Responses 思考片段缺少条目标识时，返回 `CONFIG_INVALID`。旧配置创建的续传消息不能交给重载后的客户端。

### 缓存写入与耗时
Anthropic 和 Claude Code 的原生用量对象提供 `CacheWriteTokens`，默认契约 JSON 保留原字段。输入已包含缓存读取与写入。普通输入 10、读取 30、写入 20 时，输入为 60，输出 4 时总计 64。缺失值保持未知。

Agent 汇总结果的 `FirstTextMs`、`ReasoningMs`、`ElapsedMs` 分别表示从开始收集到首段助手正文、可观察的思考段合计和本地收集总耗时，单位均为毫秒。重叠的思考段只计一次。未收到对应事件时，该指标保持未知。耗时包含本地等待，不能用于推算计费用量。

### 额度与恢复
`llm.GetQuota(ctx, "cli", "codex", "current_account")` 只在 CLI 已有会话模式下读取当前 Codex 账户。`RefreshQuota` 重新查询，`ListQuotas` 保留各来源的成功结果和错误。无查询协议时返回 `unknown`。余额为字符串，`credits` 不能换算为货币。

每次运行创建一个 `WatchQuota` 观察器。将 `rate_limit_event` 或 `account/rateLimits/updated` 原始事件的 payload 与当前模型传给 `Observe`。返回值是去重后的变更名列表，`quota_updated`、`quota_warning`、`quota_exhausted`、`availability_changed` 独立于运行终态。仅处理实际收到的事件。读取观察器的 `Snapshot` 后用 `GetAvailability` 判断对应型号。5 小时为 300 分钟，周额度为 10080 分钟。时间使用 Unix 秒。多个阻塞取最晚恢复时间，有缺失时保持未知。预警允许继续，超额状态只读。

错误保留原有分类和厂商码。`failure.Info.GetRecovery(true)` 中的布尔参数表示已有输出或工具副作用，此时禁止自动重放。OpenAI 协议的普通 429 按 `max_retries` 有限重试，`Retry-After` 可用秒数或 HTTP 日期，超过 60 秒时直接交给调用方。登录失效、余额和预算问题分别按恢复动作处理。

OpenAI 流内失败和目录失败会核对结构化额度错误码。收到用量耗尽信号后优先读取窗口和实际重置时间，只有错误文本时不推算时间。不同模型和限额标识的窗口分别保留。持续处于预警区间只更新用量，状态变化时才再次通知预警或耗尽。

## 依赖版本
与本目录 `go.mod` 一致，间接依赖以 `go.sum` 为准：

| 用途 | 依赖 | 版本 |
|---|---|---|
| 运行时 | Go | 1.26 及以上（`go.mod`：`go 1.26.0`） |
| OpenAI | `github.com/openai/openai-go/v3` | v3.99.0 |
| Anthropic | `github.com/anthropics/anthropic-sdk-go/v2` | v2.9.0 |
| Gemini | `google.golang.org/genai` | v1.77.0 |
| YAML | `go.yaml.in/yaml/v3` | v3.0.6 |
| JSON | 标准库 `encoding/json` | 随 Go |
| 日志 | 标准库 `log/slog` | 随 Go |
| HTTP | 标准库 `net/http` | 随 Go |
| Claude Code CLI | `claude` | 2.1.325 及以上（本机实测 2.1.325） |
| Codex CLI | `codex` | 0.169.0 及以上（本机实测 0.169.0） |

## 已知限制
- Claude Code 通过 CLI 子进程调用：不支持运行中审批回调（`ApprovalHandler` 报 `SDK_UNSUPPORTED_FEATURE`），只能预设 `permission_mode` 与 `allowed_tools`；CLI 不提供文件变更事件，不发出 `file_changed`；中断方式为结束进程组。
- Codex 只走 `codex app-server`，不实现 `codex exec` 路径；App Server 不返回成本，`costUsd` 为 `nil`。
- Anthropic 已弃用 temperature（anthropic-sdk-go v2.9.0 的 `MessageNewParams` 已移除该字段）：请求 `Temperature` 非空时报 `SDK_UNSUPPORTED_FEATURE`，确需传递时写入 `ProviderOptions`（例如 `{"temperature": 0.2}`）。
- Gemini Go SDK 的用量字段是带 `omitempty` 的整数，无法区分 0 与缺失：`cachedInputTokens`、`reasoningTokens` 为 0 时返回 `nil`。
- openai-go 的 Chat Completions 类型没有 `reasoning_content` 字段：响应与流式增量从 SDK 的 `ExtraFields` 读取，回传时经 `SetExtraFields` 写入 assistant 消息；官方 OpenAI 端点不返回该字段，只有 DeepSeek 等兼容端点返回。
- 文件片段的来源用空字符串表示缺省：`Base64`、`URL`、`FileID` 中为空字符串的字段视为未提供，因此 "选中的来源为空字符串" 与 "未提供来源" 都报 `CONFIG_INVALID`。Gemini Go SDK 的 `inlineData.data` 为 bytes，`Base64` 先解码再由 SDK 编码，不是合法 base64 时报 `CONFIG_INVALID`。
- `CacheControl.TTL` 用空字符串表示缺省，因此显式传入空字符串与不传 `ttl` 等价，都不发送 `ttl`。
- genai 的 `Part.Text` 带 `omitempty`：回传只携带签名的 Gemini 片段时，经 `HTTPOptions.ExtrasRequestProvider` 在请求体中补上 `"text": ""`。
- Gemini 没有请求 ID，`RequestID` 为 `nil`；`IncludeRawResponse` 返回的是 SDK 响应结构重新序列化的 JSON，不是原始响应体。
- Gemini 图片生成不支持蒙版、部分图片、`Size`、`Quality`、`OutputFormat`、`OutputCompression`、`Background` 与 URL 输入图片，也不支持原生多张（库内循环）；只提供 `AspectRatio` 与 `ImageSize`。OpenAI 两条路径不支持 `AspectRatio` 与 `ImageSize`；Images 路径不支持 URL 输入图片。
- Gemini Go SDK v1.77.0 的 `EmbedContentResponse` 没有 `usageMetadata` 字段：向量化的 `Usage.InputTokens` 固定为 `nil`；向量为单精度，转换为 `float64` 后与响应中的十进制写法存在单精度舍入误差。
- 图片生成的库内循环在流式时按顺序逐次请求，不使用 `image_concurrency` 并发。
- openai-go 创建客户端时会读取 `OPENAI_ORG_ID`、`OPENAI_PROJECT_ID`、`OPENAI_CUSTOM_HEADERS` 等环境变量；`api_key` 与 `base_url` 以配置为准。

## 示例
示例在 `examples/` 下，运行前按需准备 `common-llm.yaml` 或环境变量：

| 示例 | 用途 | 运行 |
|---|---|---|
| `text-generation` | 读取 `common-llm.yaml`，发起一次非流式文本生成并处理错误分类 | `go run ./examples/text-generation` |
| `streaming` | 流式生成，逐段输出文本增量 | `go run ./examples/streaming` |
| `coding-agent` | 调用 Codex 执行任务，审批处理器只批准只读命令 | `go run ./examples/coding-agent` |
| `config-switch` | 运行时覆盖配置，同时启用官方 OpenAI 与 OpenAI 兼容端点并切换调用 | `go run ./examples/config-switch` |
| `image-generation` | 文生图并把生成的图片保存到当前目录 | `go run ./examples/image-generation` |
| `database-config-provider` | 把配置表映射为 `ConfigProvider`（`database/sql` 实现与内存实现），演示 `Reload` | `go run ./examples/database-config-provider` |
| `embedding` | 对两条中文文本发起文本向量化，打印每条的下标与向量维度、模型名与输入 token | `go run ./examples/embedding [Provider 实例名，默认 openai]` |
| `reasoning` | 开启思考参数并要求返回思考内容，按顺序打印思考片段与正文及 `ReasoningTokens` | `go run ./examples/reasoning [Provider 实例名，默认 anthropic]` |
| `file-input` | 以 base64 文件片段发送本地 PDF（带 `Filename`），要求模型一句话概括 | `go run ./examples/file-input <PDF 路径> [Provider 实例名，默认 openai]` |
| `prompt-caching` | 在较长的 system 文本片段上设置 `CacheControl`，连续请求两次对比 `CachedInputTokens` | `go run ./examples/prompt-caching [Provider 实例名，默认 anthropic]` |

## 许可证
MIT，见仓库根目录 [LICENSE](../LICENSE)。
