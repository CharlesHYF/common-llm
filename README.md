<h1 align="center">common-llm</h1>
<p align="center">A unified client library for LLM APIs and coding agents in Java, Go, Python and TypeScript</p>
<p align="center">English | <a href="README.zh-CN.md">简体中文</a></p>

<div align="center">

![Java](https://img.shields.io/badge/Java-17%2B-orange) ![Go](https://img.shields.io/badge/Go-1.26%2B-00ADD8) ![Python](https://img.shields.io/badge/Python-3.11%2B-3776AB) ![Node.js](https://img.shields.io/badge/Node.js-22%2B-339933) ![Version](https://img.shields.io/badge/version-1.0.2-blue) ![License](https://img.shields.io/badge/license-MIT-green)

</div>

## Introduction
common-llm wraps three model APIs (OpenAI, Anthropic and Google Gemini) and two coding agents (Claude Code and Codex) behind one set of request, response, event and error types. The four language implementations are independent of each other but share the same functional contract, so any single language directory can be copied into an existing project and used on its own.

It is a library, not an HTTP gateway or an agent orchestration framework: callers choose the provider and model explicitly, and the library does no automatic routing, billing or retry orchestration.

## Upgrade notes
Release v1.0.2

- In `ephemeral` mode, Claude Code accepts inline PNG, JPEG and WebP images unless the model explicitly disables vision. The defaults are 90 images and 20,000,000 decoded bytes per request. Codex requires explicit vision support and accepts PNG and JPEG up to 4 MiB in total by default. Set `max_input_images` and `max_input_image_bytes` per agent.
- A Claude Code result with `is_error=true` reports failure even when the subtype is `success`. The library preserves available usage, quota windows and the underlying error category across content blocks.
- With `auth_mode=api_key`, Codex uses `account/login/start` in a temporary home. The library checks the login response before creating the thread. Conflicting account updates stop the run.
- Locate Claude Code or Codex without starting a process. Use `discover_cli` in Python, `discoverCli` in TypeScript, `CommonLlm.discoverCli` in Java or `DiscoverCLI` in Go. Verify the executable before configuring its absolute path. Login checks and model queries are separate operations.
- The agent rows below describe `standard` mode. All four libraries use the CLI protocol directly for `ephemeral` runs. These runs use a temporary home and disable built-in tools. Only Codex accepts `ephemeral_image`, which requires a dedicated output directory.
- Duplicate model records use the more restrictive capabilities and context limits. Fast is independent of reasoning effort. A model that explicitly disables Fast also rejects equivalent priority settings before dispatch.
- Execute tools only from a complete, validated terminal result. Truncated or filtered replies expose no executable calls. Invalid calls can now produce `PROVIDER_ERROR`. Use the runtime execution metadata to distinguish submission, failure confirmation, usage and the returned service tier. A missing receipt leaves the actual speed unknown.
- API catalogs accept a per-page byte limit up to the 4 MiB default. A row without a usable ID increments the discarded row count. Incomplete pages or ambiguous capabilities still require checking the catalog status.
- Only Codex can propose tool calls in `ephemeral` mode. Proposal IDs are local to the run. The host validates, approves and executes each proposal.
- When a stream breaks, inspect the error for the provider request ID, any observed usage and the dispatch state. Closing one stream or interrupting one run does not require closing the shared client. See [Python integration](python/README.md#单轮请求与模型目录) for a complete example.

- Codex checks tool restrictions and the selected model before sending content. Provide the catalog entry when using an alias. Ephemeral runs report available rate-limit, quota window and billing details.
- Tool call deltas, snapshots and final results must agree. Validation failures retain available usage and service tier information. In Go and TypeScript, `LoginAgentClient` extends `AgentClient` so existing implementations can keep their original methods.

## Model selection and recovery
- Populate model pickers from the catalog. Display each version once and keep aliases for users who want to follow a moving default. Choose `current_account` explicitly to query the local CLI profile.
- Show the effort levels selectable for the chosen model. A missing declaration means unknown support. An empty list means no levels are available. Request public reasoning separately from the final answer.
- Check the quota window and reset time before retrying. A billing restriction requires account action. Avoid replaying requests that produced output or ran tools.

## Features
- **Unified model calls**: `generate` and `stream` cover text generation, streaming, tool calling, structured output (JSON Schema) and image input.
- **Reasoning**: `reasoning` sets effort, thinking budget and whether thinking content is returned; reasoning parts (with vendor signatures) are returned in order and can be sent back verbatim for multi-turn tool use, with `reasoning_delta` stream events.
- **File input**: `file` content parts send PDFs and other files as base64, URL or vendor file ID; unsupported sources or types fail with an explicit error instead of being converted locally.
- **Embeddings**: `embed` returns vectors from OpenAI and Gemini with optional `dimensions` and `taskType`, in input order.
- **Prompt caching**: `cacheControl` marks Anthropic cache breakpoints on text, image, file, tool call and tool result parts and on tool definitions; other providers reject it explicitly.
- **Image generation**: `generateImage` and `streamImage` cover text-to-image and image-to-image for OpenAI (Images API or the Responses `image_generation` tool, selected by `image_api`) and Gemini (native image output), with masks, partial images and multiple images where the vendor supports them.
- **Official SDKs first**: all three model APIs are called through their official SDKs. OpenAI supports both the Responses API and Chat Completions, so OpenAI-compatible endpoints work too.
- **Model discovery** with `listModels` covers Claude Code, Codex and configured API providers. The catalogs distinguish versions, aliases, default settings, declared effort levels and selectable options. CLI discovery uses an isolated profile unless the caller selects `current_account`.
- **Catalog updates** support pagination and explicit refresh limits. Pass the returned model information to API and agent requests to check effort and service tier settings. Refresh it after a configuration reload.
- **Agent reasoning** supports per-model effort validation and optional public summaries. Streamed segments stay separate from the final answer. Keep protocol signatures in the original conversation.
- **Limits and recovery** distinguish five-hour, weekly and model-specific windows from billing errors and ordinary throttling. Unknown balances and reset times remain unknown. The library never enables paid overage.
- **Coding agents**: Claude Code and Codex share `run`, `runStream`, `resume`, `interrupt` and capability queries, with normalized events such as `started`, `message`, `tool_started`, `tool_completed`, `file_changed`, `approval_requested`, `usage` and `completed`.
- **Safe defaults**: approval requests are declined when no handler is provided; Codex runs in a `workspace-write` sandbox with network access off (TypeScript disables it explicitly; Java, Go and Python rely on the Codex default, which a user `config.toml` can override); arguments are passed to subprocesses as arrays, never through a shell; timeouts and cancellation terminate the agent subprocess and its descendants (per-language differences are listed under each README's known limitations).
- **Unified error categories**: 19 fixed categories (such as `AUTH_FAILED`, `RATE_LIMITED`, `CLI_NOT_FOUND`) carrying retriability, vendor error codes and request IDs, with secrets redacted from messages.
- **Flexible configuration**: YAML / JSON config files, `${ENV}` references to environment variables, and pluggable `ConfigProvider` sources (for example a database) with runtime `reload`.
- **No lost vendor features**: `providerOptions` passes native vendor parameters through, and `nativeClient()` exposes the underlying SDK client.

## Architecture
```mermaid
flowchart LR
	App[Application] --> Facade[CommonLlm]
	Facade --> Models[ModelClient]
	Facade --> Agents[AgentClient]
	Facade --> Config[Config loading]
	Models --> OpenAI[OpenAI SDK]
	Models --> Anthropic[Anthropic SDK]
	Models --> Gemini[Gemini SDK]
	Agents --> Claude[Claude Code]
	Agents --> Codex[Codex]
	Config --> File[YAML / JSON + env vars]
	Config --> Custom[Custom ConfigProvider]
```

## Support Matrix
| Capability | Java | Go | Python | TypeScript |
|---|---|---|---|---|
| OpenAI (Responses / Chat Completions) | `openai-java` | `openai-go/v3` | `openai` | `openai` |
| Anthropic (Messages) | `anthropic-java` | `anthropic-sdk-go/v2` | `anthropic` | `@anthropic-ai/sdk` |
| Gemini | `google-genai` | `google.golang.org/genai` | `google-genai` | `@google/genai` |
| Image generation (OpenAI / Gemini) | official SDK | official SDK | official SDK | official SDK |
| Reasoning / file input (OpenAI / Anthropic / Gemini) | official SDK | official SDK | official SDK | official SDK |
| Embeddings (OpenAI / Gemini) | official SDK | official SDK | official SDK | official SDK |
| Prompt caching (Anthropic) | official SDK | official SDK | official SDK | official SDK |
| Claude Code | `claude -p` subprocess | `claude -p` subprocess | `claude-agent-sdk` | `@anthropic-ai/claude-agent-sdk` |
| Codex | `codex app-server` JSON-RPC | `codex app-server` JSON-RPC | `openai-codex` | `@openai/codex-sdk` |

Locked dependency versions for each language are listed in its README.

## Language Directories
| Directory | Package / Coordinates | Version | Runtime |
|---|---|---|---|
| [java](java/README.md) | `io.github.charleshyf:common-llm` (Maven) | 1.0.2 | Java 17+ |
| [golang](golang/README.md) | `github.com/CharlesHYF/common-llm/golang` | v1.0.2 | Go 1.26+ |
| [python](python/README.md) | `common-llm` (import name `common_llm`) | 1.0.2 | Python 3.11+ |
| [typescript](typescript/README.md) | `@charleshyf/common-llm` | 1.0.2 | Node.js 22+ |

The language READMEs are written in Simplified Chinese.

## Quick Start
Create `common-llm.yaml` in your working directory and inject secrets through environment variables:
```yaml
providers:
  openai:
    enabled: true
    api_key: ${OPENAI_API_KEY}
    default_model: ${OPENAI_MODEL}
```

```bash
export OPENAI_API_KEY="sk-..."
export OPENAI_MODEL="<model id>"
```

Install the library as described in the language README, then make a call:

### Java
```java
try (CommonLlm commonLlm = CommonLlm.create()) {
	ModelResponse response = commonLlm.generate(ModelRequest.builder()
		.provider("openai")
		.addMessage(Message.user("Introduce Shanghai in one sentence"))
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
	Messages: []core.Message{core.TextMessage(core.RoleUser, "Introduce Shanghai in one sentence")},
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
    ModelRequest(provider="openai", messages=[Message.from_text("user", "Introduce Shanghai in one sentence")])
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
					text: "Introduce Shanghai in one sentence",
				},
			],
		},
	],
});
console.log(response.text);
await llm.close();
```

See the language READMEs for streaming, tool calling, image generation, coding agents, multiple provider instances and more.

## Configuration
- Lookup order: a path passed explicitly in code, then the `COMMON_LLM_CONFIG` environment variable, then `common-llm.yaml` in the working directory.
- Precedence: runtime overrides > injected `ConfigProvider` > config file > defaults. Environment variables only take effect through `${NAME}` and `${NAME:-default}` references; they never override fields implicitly.
- Keys under `providers` are instance names and `type` selects the vendor, so the official OpenAI API and several compatible endpoints can be configured side by side; `api: chat_completions` switches to Chat Completions.
- See `common-llm.example.yaml` in each language directory for every field and its default.

## Error Handling
`generate` throws (or, in Go, returns) a unified error object on failure. `stream`, `run` and `runStream` never throw; failures end with a single terminal event or a result with `status: failed`. Common categories:

| Category | Trigger | Retriable |
|---|---|---|
| `CONFIG_INVALID` | Missing or invalid configuration | No |
| `AUTH_MISSING` / `AUTH_FAILED` | Missing key / invalid key | No |
| `RATE_LIMITED` | Rate limit or local concurrency limit | Yes |
| `QUOTA_EXCEEDED` | Confirmed quota, balance, budget or billing restriction | No |
| `TIMEOUT` | Request or agent run timed out | Yes |
| `PROVIDER_ERROR` | Vendor returned an error; 5xx is retriable | Depends on status |
| `SDK_UNSUPPORTED_FEATURE` | Requested a capability the provider or agent does not support | No |
| `CLI_NOT_FOUND` / `CLI_VERSION_UNSUPPORTED` | CLI not installed / version too old | No |

All 19 categories are listed in the language READMEs.

## Coding Agent Prerequisites
- Claude Code 2.1.325 or later and Codex 0.169.0 or later, available on `PATH` or configured through `executable_path`.
- Without the CLIs the model APIs keep working, and agent calls return `CLI_NOT_FOUND`.
- Products serving third-party users must not reuse a personal subscription login of the CLI; use an API key and follow the vendor terms.

## License
[MIT](LICENSE)
