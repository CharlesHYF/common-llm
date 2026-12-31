<h1 align="center">common-llm for Python</h1>
<p align="center">用同一套 async 接口调用 OpenAI、Anthropic、Gemini 模型 API、图片生成、Embeddings 与 Claude Code、Codex 两个 Coding Agent</p>

<div align="center">

![Python](https://img.shields.io/badge/Python-3.11%2B-3776AB) ![version](https://img.shields.io/badge/version-1.0.2-blue) ![License](https://img.shields.io/badge/License-MIT-green) ![uv](https://img.shields.io/badge/package%20manager-uv-DE5FE9) ![typed](https://img.shields.io/badge/typing-mypy%20strict-informational)

</div>

## 介绍
common-llm 是一个可直接复制进项目的 Python 库，把三家模型 API、OpenAI 与 Gemini 图片生成、Embeddings 和两个 Coding Agent 的调用、流式事件、错误与配置统一成同一套契约，模型 API 和常规 Agent 调用使用官方 SDK，受限任务直接使用 CLI 协议。它解决的是每个项目重复封装 SDK、CLI、凭证与错误处理的问题。它不是 HTTP 网关，不做自动模型路由、成本优化或 Agent 编排，调用方始终显式指定 Provider 与模型。

## 特性
- [查询模型与可选档位](#查询模型与可选档位) 使用 `list_models` 获取 CLI 和 API 的模型版本、别名和默认项。
- [思考参数与内容](#思考参数与内容) 按型号选择思考档位，单独读取公开思考片段。
- [额度与恢复](#额度与恢复) 区分 5 小时限额、周额度、余额不足与普通限流。
- 模型 API：OpenAI（Responses 与 Chat Completions）、Anthropic Messages、Gemini generateContent；支持非流式与流式生成、工具调用、结构化输出、图片输入、文件输入、思考（reasoning）参数与思考内容回传、Anthropic 显式缓存断点（prompt caching），厂商原生参数经 SDK 的 extra body 机制透传。
- 图片生成：OpenAI（Images API 或 Responses `image_generation` 工具，可配置）与 Gemini（generateContent 原生出图）；支持文生图、图生图、蒙版、流式部分图片与多张生成，路径不支持原生多张时按配置并发库内循环。
- Embeddings：OpenAI（`embeddings.create`）与 Gemini（`embed_content`，即 `batchEmbedContents`）；一次请求多条文本，支持 `dimensions` 与 Gemini 的 `task_type`，向量按输入顺序返回。
- Coding Agent：Claude Code（`claude-agent-sdk`）与 Codex（`openai-codex`，App Server），支持流式事件、会话恢复、中断与运行中审批。
- 配置：YAML / JSON 文件、`${ENV}` 引用、可注入的 `ConfigProvider`（如数据库），按字段合并，`reload()` 失败时保留旧配置。
- 错误分类：19 个统一分类，携带是否可重试、HTTP 状态码、厂商错误码与请求 ID。
- 可观测性：标准库 `logging` 记录 Provider、模型、耗时、错误分类、traceId 与用量，默认不记录 prompt、响应正文与密钥。
- 安全默认值：审批处理器未提供时一律拒绝，Codex 沙箱默认 `workspace-write`，子进程只继承白名单内的环境变量，配置与错误输出对密钥脱敏。

## 环境要求
- Python 3.11 及以上（`google-genai` 3.3.0 要求 `>=3.11`），推荐用 [uv](https://docs.astral.sh/uv/) 管理依赖。
- 使用 Coding Agent 时需要本机安装对应 CLI，并能在 `PATH` 中找到（或用 `executable_path` 指定路径）：
  - Claude Code：`claude` 2.1.325 及以上
  - Codex：`codex` 0.169.0 及以上
- 未安装 CLI 时模型 API 照常可用，只有调用对应 Agent 时才会返回 `CLI_NOT_FOUND`。

## 安装
发布版本 v1.0.2

从 Git 仓库引用（库位于仓库的 `python/` 子目录）：

```bash
uv add "common-llm @ git+https://github.com/CharlesHYF/common-llm.git#subdirectory=python"
# 或使用 pip
pip install "common-llm @ git+https://github.com/CharlesHYF/common-llm.git#subdirectory=python"
```

复制源码：把本目录整体复制进项目（例如 `third_party/common-llm`），再以可编辑路径依赖安装：

```bash
cp -R common-llm/python third_party/common-llm
uv add --editable ./third_party/common-llm
```

本目录不依赖仓库中的其他目录，可以单独构建：

```bash
uv sync
uv run ruff check . && uv run mypy src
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

导出 `OPENAI_API_KEY` 与 `OPENAI_MODEL` 后运行：

```python
import asyncio

from common_llm import CommonLlm, Message, ModelRequest


async def main() -> None:
    llm = CommonLlm.create()
    try:
        response = await llm.generate(ModelRequest(provider="openai", messages=[Message.from_text("user", "用一句话介绍上海")]))
        print(response.text)
    finally:
        await llm.close()


asyncio.run(main())
```

## 使用说明
### 文本生成
`system` 消息会分别映射为 OpenAI `instructions`、Anthropic `system`、Gemini `systemInstruction`，多个 system text 片段在 Anthropic `system` 中按顺序各为一个 text 块（`system` 一律为数组），在 Gemini `systemInstruction` 中各为一个 part，在 OpenAI Responses 中以 `\n\n` 连接为 `instructions` 字符串；Chat Completions 中每条 system 消息保留为一条 system 角色消息，content 为该消息全部 text 片段直接拼接的字符串；空字符串的 system text 片段一律跳过，跳过后没有非空文本时不发送对应字段，空字符串片段带 `cacheControl` 报 `CONFIG_INVALID`；`model` 缺省时取配置的 `default_model`。

```python
from common_llm import CommonLlm, Message, ModelRequest, ModelResponse


async def summarize(llm: CommonLlm) -> ModelResponse:
    request = ModelRequest(
        provider="openai",
        messages=[
            Message.from_text("system", "你是简洁的助手"),
            Message.from_text("user", "用三句话介绍杭州"),
        ],
        temperature=0.3,
        max_output_tokens=256,
        trace_id="trace-001",
    )
    response = await llm.generate(request)
    print(response.text, response.finish_reason, response.usage.total_tokens)
    return response
```

### 流式输出
`stream()` 返回 async 迭代器，事件依次为 `started`、`reasoning_delta` / `text_delta` / `tool_call_delta`、`usage`、`completed`；失败时以唯一的 `error` 事件结束，不抛异常。提前退出循环即取消请求，适配层会关闭底层流。

```python
from common_llm import CommonLlm, Message, ModelCompletedEvent, ModelErrorEvent, ModelRequest, ModelTextDeltaEvent


async def stream_poem(llm: CommonLlm) -> None:
    request = ModelRequest(provider="anthropic", messages=[Message.from_text("user", "写一首四行短诗")])
    async for event in llm.stream(request):
        if isinstance(event, ModelTextDeltaEvent):
            print(event.text, end="", flush=True)
        elif isinstance(event, ModelCompletedEvent):
            print(f"\n完成：{event.response.finish_reason}")
        elif isinstance(event, ModelErrorEvent):
            print(f"\n失败：{event.error.category.value} {event.error.message}")
```

### 工具调用
工具参数是 JSON Schema；响应中的 `tool_calls[].arguments` 是 JSON 字符串。把工具执行结果放进 `tool` 角色消息再请求一次即可完成一轮调用。

```python
import json

from common_llm import (
    CommonLlm,
    Message,
    ModelRequest,
    ToolCallPart,
    ToolChoice,
    ToolDefinition,
    ToolResultPart,
)

WEATHER_TOOL = ToolDefinition(
    name="get_weather",
    description="查询城市天气",
    parameters={
        "type": "object",
        "properties": {"city": {"type": "string"}},
        "required": ["city"],
    },
)


async def ask_weather(llm: CommonLlm) -> str:
    question = Message.from_text("user", "上海今天天气如何")
    first = await llm.generate(ModelRequest(provider="gemini", messages=[question], tools=[WEATHER_TOOL], tool_choice=ToolChoice(type="auto")))
    if not first.tool_calls:
        return first.text

    call = first.tool_calls[0]
    city = json.loads(call.arguments)["city"]
    follow_up = [
        question,
        Message(role="assistant", content=[ToolCallPart(id=call.id, name=call.name, arguments=call.arguments)]),
        Message(role="tool", content=[ToolResultPart(tool_call_id=call.id, content=f"{city} 晴，18 到 25 度")]),
    ]
    second = await llm.generate(ModelRequest(provider="gemini", messages=follow_up, tools=[WEATHER_TOOL]))
    return second.text
```

`ToolChoice` 取值：`auto`、`none`、`required`，或 `ToolChoice(type="tool", name="get_weather")` 指定工具。

### 结构化输出
`ResponseFormat(type="json_schema", ...)` 分别映射为 OpenAI `text.format` / `response_format`、Anthropic `output_config.format`、Gemini `responseJsonSchema`。

```python
import json
from typing import Any

from common_llm import CommonLlm, Message, ModelRequest, ResponseFormat

CITY_SCHEMA: dict[str, Any] = {
    "type": "object",
    "properties": {"city": {"type": "string"}, "population": {"type": "integer"}},
    "required": ["city", "population"],
    "additionalProperties": False,
}


async def extract_city(llm: CommonLlm) -> Any:
    request = ModelRequest(
        provider="openai",
        messages=[Message.from_text("user", "上海有多少人口")],
        response_format=ResponseFormat(type="json_schema", name="city_info", schema=CITY_SCHEMA, strict=True),
    )
    response = await llm.generate(request)
    return json.loads(response.text)
```

### 思考（reasoning）
`ModelRequest.reasoning` 统一设置思考强度、思考预算与是否返回思考内容；字段均未设置，或只设置 `include_content=False` 时，不发送任何思考参数。

| 字段 | OpenAI Responses | OpenAI Chat Completions | Anthropic | Gemini |
|---|---|---|---|---|
| `effort`（`none` / `minimal` / `low` / `medium` / `high` / `xhigh` / `max`） | `reasoning.effort` | `reasoning_effort` | `none` 为 `thinking.type=disabled`，`low` / `medium` / `high` / `xhigh` / `max` 为 `output_config.effort`，`minimal` 不支持 | `none` 为 `thinkingBudget=0`，`xhigh`、`max` 不支持，其余为大写 `thinkingLevel` |
| `budget_tokens` | 不支持 | 不支持 | `thinking.type=enabled` 加 `budget_tokens` | `thinkingBudget` |
| `include_content=True` | `reasoning.summary=auto` | 不支持 | `thinking.display=summarized`，没有 `thinking` 时开启 `adaptive` | `includeThoughts=true` |

- "不支持" 报 `SDK_UNSUPPORTED_FEATURE`，不就近替换；`effort` 与 `budget_tokens` 同时设置、`effort=none` 且 `include_content=True`、`budget_tokens <= 0`、reasoning 片段出现在 assistant 以外的消息时报 `CONFIG_INVALID`。
- 响应的 `content_parts` 按厂商原始顺序包含 `ReasoningPart`（`id`、`text`、`signature`、`redacted`），`text` 与 `tool_calls` 不含思考内容；流式时思考文本以 `reasoning_delta` 事件输出，签名只出现在 `completed.response` 中。
- 开启思考后的多轮工具调用，把上一轮 `content_parts` 原样放进 assistant 消息即可，适配层按原顺序回传给同一 Provider（OpenAI Responses 的 reasoning 条目、Chat Completions 兼容端点的 `reasoning_content`、Anthropic 的 thinking 与 redacted_thinking 块、Gemini 的 thought 片段与 `thoughtSignature`），缺少回传所需数据的片段直接跳过。
- OpenAI、Anthropic 还可通过 `effort` 传入 `xhigh`、`max`，可用性取决于实际模型；只有设置了 `reasoning` 时，`reasoning`、`reasoning_effort`、`thinking`、`generationConfig.thinkingConfig` 才算已映射字段。Anthropic 的 `output_config` 按子键合并，`provider_options.output_config` 与本库写入的 `effort`、`format` 子键重名时报 `CONFIG_INVALID`。

```python
from common_llm import CommonLlm, Message, ModelRequest, ModelResponse, Reasoning, ReasoningPart, ToolResultPart


async def ask_with_reasoning(llm: CommonLlm, request: ModelRequest) -> ModelResponse:
    thinking_request = request.model_copy(update={"reasoning": Reasoning(effort="medium", include_content=True)})
    first = await llm.generate(thinking_request)
    for part in first.content_parts:
        if isinstance(part, ReasoningPart) and part.text:
            print(f"思考摘要：{part.text}")

    if not first.tool_calls:
        return first

    call = first.tool_calls[0]
    follow_up = [
        *thinking_request.messages,
        Message(role="assistant", content=list(first.content_parts)),
        Message(role="tool", content=[ToolResultPart(tool_call_id=call.id, content="晴，18 到 25 度")]),
    ]
    return await llm.generate(thinking_request.model_copy(update={"messages": follow_up}))
```

### 图片输入
`ImagePart` 提供 `url`，或提供 `base64` 加 `mime_type`，二者只能选一种。

```python
import base64
from pathlib import Path

from common_llm import CommonLlm, ImagePart, Message, ModelRequest, TextPart


async def describe_image(llm: CommonLlm, image_path: Path) -> str:
    encoded = base64.b64encode(image_path.read_bytes()).decode("ascii")
    message = Message(
        role="user",
        content=[
            TextPart(text="描述这张图片"),
            ImagePart(base64=encoded, mime_type="image/png"),
        ],
    )
    response = await llm.generate(ModelRequest(provider="anthropic", messages=[message]))
    return response.text
```

### 文件输入
`FilePart` 只能放在 user 消息中，必须提供 `mime_type`，`base64`（标准 base64，不带 `data:` 前缀）、`url`、`file_id` 三者只能提供一个；`filename` 可选。四种 Provider 模式都声明 `file_input` 能力。本库不上传文件、不下载 URL、不转换格式，`file_id` 由调用方经 `native_client()` 调用厂商 Files API 上传后传入（Gemini 传上传结果的 `File.uri`，不是 `name`）。

| Provider | `base64` | `url` | `file_id` | `filename` |
|---|---|---|---|---|
| OpenAI Responses | `input_file.file_data`（data URL） | `input_file.file_url` | `input_file.file_id` | 只在 `base64` 时发送且必须非空 |
| OpenAI Chat Completions | `file.file_data`（data URL），只接受 `application/pdf` | 不支持 | `file.file_id`，只接受 `application/pdf` | 只在 `base64` 时发送且必须非空 |
| Anthropic | `document` 块 base64 来源，只接受 `application/pdf` | `document` 块 url 来源，只接受 `application/pdf` | `document` 块 file 来源，接受 `application/pdf` 与 `text/plain`，不发送 beta 头 | 不发送 |
| Gemini | `inlineData` | `fileData.fileUri` | `fileData.fileUri` | 不发送 |

- 片段出现在 user 以外的消息、`mime_type` 缺失或为空、来源缺失、多于一个或为空字符串时报 `CONFIG_INVALID`，在 Provider 映射之前校验。
- `filename` 为空字符串时视为未提供，不发送；OpenAI（Responses 与 Chat）的 `base64` 来源缺少非空 `filename` 时报 `CONFIG_INVALID`（流式以 `error` 事件结束），不发出请求。
- 表中 "不支持" 与 `mime_type` 不在 "只接受" 范围内时报 `SDK_UNSUPPORTED_FEATURE`，不发出请求；OpenAI Responses 与 Gemini 不在本地拦截 `mime_type`，由厂商返回错误。

```python
import base64
from pathlib import Path

from common_llm import CommonLlm, FilePart, Message, ModelRequest, TextPart


async def summarize_pdf(llm: CommonLlm, pdf_path: Path) -> str:
    encoded = base64.b64encode(pdf_path.read_bytes()).decode("ascii")
    message = Message(
        role="user",
        content=[
            FilePart(mime_type="application/pdf", base64=encoded, filename=pdf_path.name),
            TextPart(text="总结这份文件"),
        ],
    )
    response = await llm.generate(ModelRequest(provider="openai", messages=[message]))
    return response.text
```

### Prompt caching
`TextPart`、`ImagePart`、`FilePart`、`ToolCallPart`、`ToolResultPart` 与 `ToolDefinition` 可设置 `cache_control=CacheControl(type="ephemeral", ttl=...)` 作为缓存断点，`ttl` 可选 `5m` / `1h`，未设置时不发送，由厂商按 `5m` 处理。只有 `type=anthropic` 的实例声明 `prompt_caching` 能力，可先用 `supports("prompt_caching")` 判断。

| Provider | 处理 |
|---|---|
| Anthropic | 同位置的 `text` / `image` / `document` / `tool_use` / `tool_result` 块或 `tools[]` 中的工具定义加 `cache_control`，不发送 beta 头 |
| OpenAI（Responses 与 Chat Completions）、Gemini | 任一片段或工具定义带 `cache_control` 时报 `SDK_UNSUPPORTED_FEATURE`，不发出请求；OpenAI 为自动前缀缓存，Gemini 显式缓存需先创建 `cachedContent` 资源 |

- `type` 不是 `ephemeral`、`ttl` 不是 `5m` / `1h` 时报 `CONFIG_INVALID`，先于 Provider 能力检查；`ReasoningPart` 没有该字段，构造时报 `ValidationError`。
- Anthropic `system` 一律为 text 块数组，每个 system 文本片段一个块，块之间不插入分隔符，带断点的片段对应块加 `cache_control`。system 消息中带断点的图片报 `SDK_UNSUPPORTED_FEATURE`。
- 断点数量上限（4 个）、`1h` 断点须位于 `5m` 断点之前等厂商规则不在本地校验，由厂商返回错误；Anthropic 顶层自动缓存 `cache_control` 可经 `provider_options` 传入。缓存命中经 `usage.cached_input_tokens` 返回。

```python
from common_llm import CacheControl, CommonLlm, Message, ModelRequest, ModelResponse, TextPart


async def ask_with_cached_context(llm: CommonLlm, records: str) -> ModelResponse:
    message = Message(
        role="user",
        content=[
            TextPart(text=records, cache_control=CacheControl(type="ephemeral", ttl="1h")),
            TextPart(text="今天适合户外跑步吗"),
        ],
    )
    return await llm.generate(ModelRequest(provider="anthropic", messages=[message]))
```

### 厂商原生参数
请求级 `provider_options` 与配置级 `native_options` 合并后（请求级优先）经 SDK 的 extra body 机制透传：OpenAI / Anthropic 为 `extra_body`，Gemini 为 `HttpOptions.extra_body`（按字段深度合并）。键与已映射字段重名（如 `model`、`messages`、`tools`）时报 `CONFIG_INVALID`，不会静默覆盖；思考参数相关的键见上文 "思考（reasoning）"。

```python
from common_llm import CommonLlm, Message, ModelRequest, ModelResponse


async def generate_with_options(llm: CommonLlm) -> ModelResponse:
    request = ModelRequest(
        provider="openai",
        messages=[Message.from_text("user", "你好")],
        provider_options={"store": False, "reasoning": {"effort": "low"}},
        include_raw_response=True,
    )
    response = await llm.generate(request)
    print(response.raw_response)
    return response
```

`include_raw_response=True` 时 `response.raw_response` 返回厂商原始响应，默认为 `None`，不会写进日志。

### 多个 Provider 实例
`providers` 的键是实例名，`type` 指定厂商。`type: openai` 的实例用 `api` 选择协议：`responses`（默认）或 `chat_completions`，后者用于只支持 Chat Completions 的兼容端点（vLLM、DeepSeek 等），同样经官方 OpenAI SDK 调用。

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
```

```python
from common_llm import CommonLlm, Message, ModelRequest


async def compare(llm: CommonLlm) -> None:
    for capability in llm.list_providers():
        print(capability.provider, capability.features)

    for provider in ("openai", "deepseek"):
        response = await llm.generate(ModelRequest(provider=provider, messages=[Message.from_text("user", "只回复 OK")]))
        print(provider, response.text)
```

### 图片生成
`generate_image()` 返回 `ImageResponse`，图片在 `response.images` 中，`GeneratedImage.data` 为图片字节（`bytes`），`save(path)` 直接写文件；序列化为契约 JSON 时 `data` 为 base64。OpenAI 的图片路径由配置 `image_api` 选择：`images`（默认，Images API）或 `responses`（Responses API 的 `image_generation` 工具，对话模型取 `default_model`）；Gemini 经 `generateContent` 原生出图；Anthropic 调用时报 `SDK_UNSUPPORTED_FEATURE`。图片模型缺省取配置 `default_image_model`。

文生图：

```python
from pathlib import Path

from common_llm import CommonLlm, ImageRequest


async def draw_cat(llm: CommonLlm, output: Path) -> None:
    request = ImageRequest(provider="openai", prompt="一只橘猫坐在窗台上，水彩风格", size="1024x1024", quality="high", output_format="png", n=2)
    response = await llm.generate_image(request)
    for index, image in enumerate(response.images):
        image.save(output / f"cat-{index}.png")
        print(image.mime_type, image.revised_prompt)

    print(response.usage.total_tokens)
```

图生图与蒙版：`images` 有值即为编辑（Images 路径调用 `images.edit`，最多 16 张），`mask` 只支持 OpenAI 且必须同时提供 `images`。`ImageInput.from_file()` 与 `ImageInput.from_bytes()` 按文件头（其次扩展名）识别 MIME 类型，无法识别时报 `CONFIG_INVALID`。

```python
from pathlib import Path

from common_llm import CommonLlm, ImageInput, ImageRequest, ImageResponse


async def edit_photo(llm: CommonLlm, photo: Path, mask: Path) -> ImageResponse:
    request = ImageRequest(
        provider="openai",
        prompt="把背景换成海边",
        images=[ImageInput.from_file(photo)],
        mask=ImageInput.from_file(mask),
        background="opaque",
    )
    return await llm.generate_image(request)


async def gemini_variant(llm: CommonLlm, photo_bytes: bytes) -> ImageResponse:
    request = ImageRequest(
        provider="gemini",
        prompt="改成像素风",
        images=[ImageInput.from_bytes(photo_bytes, "image/png")],
        aspect_ratio="16:9",
        image_size="2K",
    )
    return await llm.generate_image(request)
```

流式：`stream_image()` 依次产生 `started`、`partial_image`（只在厂商返回部分图片时）、`image_completed`、`usage`（只在厂商返回过用量时）、`completed`，失败时以唯一的 `error` 事件结束，不抛异常。`partial_images` 只在流式请求中可用，非流式请求带该字段报 `SDK_UNSUPPORTED_FEATURE`；流式结果不提供 `raw_response`。

```python
from common_llm import CommonLlm, ImageCompletedEvent, ImageErrorEvent, ImageGeneratedEvent, ImagePartialEvent, ImageRequest


async def stream_cat(llm: CommonLlm) -> None:
    request = ImageRequest(provider="openai", prompt="一只橘猫", partial_images=2)
    async for event in llm.stream_image(request):
        if isinstance(event, ImagePartialEvent):
            print(f"第 {event.image_index} 张的第 {event.partial_index} 张部分图片，{len(event.data)} 字节")
        elif isinstance(event, ImageGeneratedEvent):
            print(f"第 {event.image_index} 张完成")
        elif isinstance(event, ImageCompletedEvent):
            print(f"共 {len(event.response.images)} 张")
        elif isinstance(event, ImageErrorEvent):
            print(f"失败：{event.error.category.value}")
```

多张生成：Images 路径原生支持 `n`（一次请求，最大 10，超出报 `CONFIG_INVALID`）；Responses 与 Gemini 路径在库内循环 `n` 次，并发数由 `image_concurrency` 控制（默认 1，串行）。任一次失败即整体失败，返回该次的错误，未开始的请求不再发出，进行中的请求取消；结果按调用顺序排列，用量逐项求和，`text` 为各次文字按换行连接，`id`、`model`、`request_id` 取最后一次，`include_raw_response=True` 时 `raw_response` 为各次原始响应组成的列表。流式循环同样按 `image_concurrency` 并发，但按图片顺序输出事件（后完成的调用等前面的图片发完再输出），只发一个 `started`，`image_index` 跨调用连续编号。

各路径支持的字段（不支持的字段一律报 `SDK_UNSUPPORTED_FEATURE`）：

| 字段 | OpenAI Images | OpenAI Responses | Gemini |
|---|---|---|---|
| `images` | base64，最多 16 张（超出报 `CONFIG_INVALID`） | base64 或 URL | base64 |
| `mask` | 支持 | 支持（`input_image_mask`） | 不支持 |
| `n` | 原生 | 库内循环 | 库内循环 |
| `size` / `quality` / `output_format` / `output_compression` / `background` | 支持 | 支持（写入工具参数） | 不支持 |
| `partial_images` | 流式支持 | 流式支持 | 不支持 |
| `aspect_ratio` / `image_size` | 不支持 | 不支持 | 支持（`imageConfig`） |

图片请求只透传请求级 `provider_options`，不附加配置中的 `native_options`（该字段面向模型调用）；与已映射字段重名（如 Images 的 `prompt`、`image`，Responses 的 `tools`、`tool_choice`，Gemini 的 `contents`、`generationConfig.imageConfig`）时报 `CONFIG_INVALID`。Responses 路径多轮修改图片时用 `provider_options={"previous_response_id": ...}` 传入上一次的响应 ID。`llm.image(provider)` 返回 `ImageClient`，提供 `generate`、`stream`、`capability`、`supports`、`native_client`（与同名 `ModelClient` 共用 SDK 客户端）。

### Embeddings
`embed()` 返回 `EmbeddingResponse`，`embeddings` 按 `inputs` 顺序排列，每项为 `Embedding(index, vector)`；`usage.input_tokens` 取 OpenAI 的 `usage.prompt_tokens`，Gemini 固定为 `None`；`request_id` 取 OpenAI 的 `x-request-id`，Gemini 为 `None`。模型缺省取配置 `default_embedding_model`，超时缺省取实例的 `timeout_seconds`。OpenAI 实例不区分 `api` 都调用 `embeddings.create`，并显式发送 `encoding_format: float`；Gemini 每条输入对应 `batchEmbedContents` 的一个 `requests[]` 项；Anthropic 调用时报 `SDK_UNSUPPORTED_FEATURE`。没有流式接口。

```python
from common_llm import CommonLlm, EmbeddingRequest


async def embed_documents(llm: CommonLlm) -> list[list[float]]:
    request = EmbeddingRequest(
        provider="gemini",
        inputs=["上海今天天气如何", "北京明天会下雨吗"],
        dimensions=256,
        task_type="retrieval_document",
    )
    response = await llm.embed(request)
    vectors: list[list[float]] = []
    for embedding in response.embeddings:
        vectors.append(embedding.vector)

    return vectors
```

| 字段 | OpenAI | Gemini |
|---|---|---|
| `inputs` | `input`（字符串数组，单条也发数组） | 每条一个 `requests[]` 项，`content` 只含一个 text 片段 |
| `dimensions` | `dimensions` | 每个 `requests[]` 项的 `outputDimensionality` |
| `task_type` | 不支持，报 `SDK_UNSUPPORTED_FEATURE` | 每个 `requests[]` 项的 `taskType`，取值转为大写 |

本地校验（均报 `CONFIG_INVALID`，不发出请求）：`inputs` 缺省或为空、任一条为 `None` 或空字符串（只含空白的字符串原样发送）、`dimensions` 小于 1、`model` 与 `default_embedding_model` 都没有。厂商返回的向量数量或下标与 `inputs` 不符时报 `PROVIDER_ERROR`（不可重试）。embedding 请求只透传请求级 `provider_options`，不附加配置中的 `native_options`；与已映射字段重名（OpenAI 的 `model`、`input`、`dimensions`、`encoding_format`，Gemini 的 `requests`）时报 `CONFIG_INVALID`。`llm.embedding(provider)` 返回 `EmbeddingClient`，提供 `embed`、`supports`、`native_client`（与同名 `ModelClient` 共用 SDK 客户端）。

### Coding Agent
`run()` 返回 `AgentResult`，`run_stream()` 逐个返回 `AgentEvent`，两者都不抛异常，失败以 `status="failed"` 或唯一的 `failed` 事件返回。`resume(session_id, request)` 在已有会话上继续；`interrupt(run_id)` 中断进行中的 run，结果为 `cancelled`。

```python
from common_llm import (
    AgentApprovalRequestedEvent,
    AgentCompletedEvent,
    AgentFailedEvent,
    AgentMessageEvent,
    AgentRequest,
    AgentResult,
    AgentToolStartedEvent,
    ApprovalDecision,
    ApprovalRequest,
    CommonLlm,
)


async def approve_read_only(approval: ApprovalRequest) -> ApprovalDecision:
    if approval.kind == "tool" and approval.summary == "Read":
        return "approve"

    return "decline"


async def review_repository(llm: CommonLlm, workspace: str) -> AgentResult:
    agent = llm.agent("claude_code")
    result = await agent.run(AgentRequest(agent="claude_code", prompt="读取 README.md 并概括", working_directory=workspace))
    if result.status != "completed" or result.session_id is None:
        print(result.error)
        return result

    follow_up = AgentRequest(agent="claude_code", prompt="再列出三个改进建议", working_directory=workspace)
    async for event in agent.run_stream(follow_up.model_copy(update={"session_id": result.session_id}), approval_handler=approve_read_only):
        if isinstance(event, AgentMessageEvent) and not event.is_delta:
            print(event.text)
        elif isinstance(event, AgentToolStartedEvent):
            print(f"[tool] {event.tool_name}")
        elif isinstance(event, AgentApprovalRequestedEvent):
            print(f"[approval] {event.summary} -> {event.decision}")
        elif isinstance(event, AgentCompletedEvent | AgentFailedEvent):
            print(f"[{event.type}]")

    return await agent.resume(result.session_id, AgentRequest(agent="claude_code", prompt="总结一下", working_directory=workspace))


async def run_with_interrupt(llm: CommonLlm, workspace: str) -> None:
    agent = llm.agent("codex")
    request = AgentRequest(agent="codex", prompt="逐个解释当前目录的文件", working_directory=workspace, timeout_seconds=300)
    async for event in agent.run_stream(request):
        if event.type == "started":
            await agent.interrupt(event.run_id)
        elif event.type == "cancelled":
            print("已中断")
```

审批处理器是 `async (ApprovalRequest) -> "approve" | "approve_for_session" | "decline" | "cancel"`，未提供、抛出异常或返回非法值时一律按 `decline` 处理，并发出 `approval_requested` 事件（`decision: decline`）。

权限与沙箱默认值：

| 项 | 默认值 | 说明 |
|---|---|---|
| Claude Code `permission_mode` | `default` | CLI 不支持 `default` 取值时不传参；其他 CLI 不支持的取值报 `SDK_UNSUPPORTED_FEATURE` |
| Claude Code 审批 | 经 `can_use_tool` 回调 | 未列入 `allowed_tools` 的工具调用交给审批处理器，默认拒绝 |
| Codex `sandbox_mode` | `workspace-write` | 只允许写工作目录 |
| Codex `approvalPolicy` | `on-request` | 审批请求交给审批处理器，默认回复 `decline`（Codex Python SDK 自带的处理器会自动同意，本库始终替换） |
| Codex 网络访问 | 关闭 | 保持 Codex 默认值，需要时经 `native_options` 开启 |
| `bypassPermissions` / `danger-full-access` | 不作为默认值 | 只在显式指定时使用，并输出 WARN 日志 |

Agent 认证：Claude Code `auth_mode: api_key` 时向子进程注入 `ANTHROPIC_API_KEY`；Codex `auth_mode: api_key` 时必须配置独立的 `home_directory`，普通模式在该目录登录。受限任务使用单独的临时 `CODEX_HOME`，建线程前通过 `account/login/start` 传入密钥并核对 `apiKey` 回执。登录失败时不发送正文或附件，任务结束后清理临时目录。`cli_existing_session` 复用本机 CLI 登录。第三方产品不得复用用户的个人订阅登录，Claude Agent SDK 按 Anthropic Commercial Terms 使用 API key。

### 自定义配置来源
任何带 `load()` 方法、返回配置部分字段的对象都可以作为 `ConfigProvider` 注入，优先级高于配置文件。`reload()` 重新加载全部来源，校验失败或 `load()` 抛出异常时保留旧配置并抛出 `CONFIG_INVALID`，成功后重建客户端，旧客户端在进行中的请求结束后关闭。

```python
import os
from collections.abc import Mapping
from typing import Any

from common_llm import CommonLlm


class EnvironmentConfigProvider:
    def load(self) -> Mapping[str, Any]:
        return {
            "providers": {
                "anthropic": {
                    "enabled": True,
                    "api_key": os.environ.get("ANTHROPIC_API_KEY", ""),
                    "default_model": os.environ.get("ANTHROPIC_MODEL", ""),
                    "native_options": {"max_tokens": 1024},
                },
            },
        }


async def refresh_config() -> None:
    llm = CommonLlm.create(EnvironmentConfigProvider(), overrides={"common": {"log_level": "WARN"}})
    await llm.reload()
    print(llm.config)
    await llm.close()
```

基于标准库 `sqlite3` 配置表的完整示例见 `examples/database_config_provider.py`。

### 访问原生客户端
统一接口没有覆盖的能力，可以通过 `native_client()` 直接使用官方 SDK 客户端：OpenAI 为 `AsyncOpenAI`，Anthropic 为 `AsyncAnthropic`，Gemini 为 `genai.Client`。

```python
from openai import AsyncOpenAI

from common_llm import CommonLlm


async def list_models(llm: CommonLlm) -> None:
    client = llm.model("openai").native_client()
    if isinstance(client, AsyncOpenAI):
        page = await client.models.list()
        for model in page.data:
            print(model.id)
```

## 配置
配置文件查找顺序：`CommonLlm.create(config_path=...)` 显式传入，其次环境变量 `COMMON_LLM_CONFIG`，再次当前目录的 `common-llm.yaml`；按扩展名识别 YAML 或 JSON。三者都不存在且没有其他来源时报 `CONFIG_INVALID`。

优先级从高到低：`create(overrides=...)` 运行时覆盖、注入的 `ConfigProvider`、配置文件、字段默认值，按字段合并（高优先级中出现的字段覆盖同名字段，未出现的保留）。

环境变量规则：

| 写法 | 含义 |
|---|---|
| `${NAME}` | 取环境变量值，不存在时为空字符串 |
| `${NAME:-default}` | 变量不存在或为空时取 `default` |
| `$${NAME}` | 字面量 `${NAME}`，不替换 |

环境变量只通过引用生效，不会自动覆盖任何字段；只替换字符串值，不替换键名。必填字段为空时报 `CONFIG_INVALID` 或 `AUTH_MISSING`，错误信息写出缺失的变量名，不写值。

常用字段（`common` 段：`timeout_seconds` 120、`connect_timeout_seconds` 10、`max_retries` 2、`log_level` `INFO`）：

| 字段 | 默认值 | 说明 |
|---|---|---|
| `providers.<实例名>.type` | 实例名 | `openai` / `anthropic` / `gemini`，实例名不是三者之一时必填 |
| `providers.<实例名>.api` | `responses` | 仅 `type: openai`：`responses` / `chat_completions` |
| `providers.<实例名>.enabled` | `false` | |
| `providers.<实例名>.api_key` | 无 | 启用时必填 |
| `providers.<实例名>.base_url` | SDK 默认值 | |
| `providers.<实例名>.default_model` | 无 | 请求未指定 `model` 时使用 |
| `providers.<实例名>.timeout_seconds` / `max_retries` | 继承 `common` | |
| `providers.<实例名>.native_options` | `{}` | 每次模型请求附加的原生参数（不用于图片生成）；Anthropic 的 `max_tokens` 作为 `max_output_tokens` 的默认值 |
| `providers.<实例名>.default_image_model` | 无 | 图片模型，`ImageRequest.model` 未指定时使用 |
| `providers.<实例名>.image_api` | `images` | 仅 `type: openai`：`images` / `responses` |
| `providers.<实例名>.image_concurrency` | 1 | 库内循环生成多张时的并发数，最小为 1 |
| `providers.<实例名>.image_timeout_seconds` | 继承 `timeout_seconds` | 图片生成单次请求超时 |
| `providers.<实例名>.default_embedding_model` | 无 | embedding 模型，`EmbeddingRequest.model` 未指定时使用；仅 `type: openai` / `gemini` 生效 |
| `agents.<claude_code\|codex>.enabled` | `false` | |
| `agents.*.auth_mode` | `cli_existing_session` | `api_key` / `cli_existing_session` / `vendor_supported` |
| `agents.*.executable_path` | `claude` / `codex` | 在 `PATH` 中查找 |
| `agents.*.home_directory` | 无 | Codex 的 `CODEX_HOME`，`auth_mode: api_key` 时必填 |
| `agents.*.working_directory` | 无 | 请求未指定时使用，必须存在且为目录 |
| `agents.*.timeout_seconds` | 600 | 整次 run 的时长上限 |
| `agents.*.permission_mode` / `allowed_tools` | `default` / `[]` | Claude Code |
| `agents.*.sandbox_mode` | `workspace-write` | Codex |
| `agents.*.env_allowlist` | `[]` | 子进程额外继承的环境变量名 |
| `agents.*.max_concurrent_runs` | 4 | 超出报 `RATE_LIMITED` |
| `agents.*.max_input_images` | Claude Code 90，Codex 不限张数 | 单次 `ephemeral` 输入图片张数上限，正整数 |
| `agents.*.max_input_image_bytes` | Claude Code 20000000，Codex 4194304 | 单次 `ephemeral` 图片解码后合计字节上限，正整数 |
| `agents.*.max_output_bytes` / `max_line_bytes` | 10485760 / 8388608 | 输出累计上限与单条消息上限 |
| `agents.*.max_tool_output_chars` | 4000 | `tool_completed.output` 截断长度 |
| `agents.*.collect_events` | `false` | `run()` 结果是否附带全部事件 |

完整示例见本目录的 `common-llm.example.yaml`，复制为 `common-llm.yaml` 后修改；`common-llm.yaml` 已在 `.gitignore` 中忽略，不要提交真实密钥。

## 错误处理
只有 `generate()`、`generate_image()` 与 `embed()` 会抛出 `CommonLlmError`，`error.info` 是 `ErrorInfo`（`category`、`message`、`provider`、`retriable`、`request_id`、`vendor_code`、`status_code`、`cause`，均已脱敏）。`stream()`、`stream_image()`、`run()`、`run_stream()` 不抛异常，失败（包括 Provider 不存在、配置非法、CLI 不存在、工作目录非法等预检失败）以唯一的 `error` / `failed` 终止事件或 `status="failed"` 的 `AgentResult` 返回。任务被取消时 `asyncio.CancelledError` 照常向上传播。

```python
from common_llm import CommonLlm, CommonLlmError, ErrorCategory, Message, ModelRequest


async def generate_or_none(llm: CommonLlm) -> str | None:
    try:
        response = await llm.generate(ModelRequest(provider="openai", messages=[Message.from_text("user", "你好")]))
    except CommonLlmError as error:
        if error.info.retriable:
            print(f"可重试：{error.category.value}")
        elif error.category == ErrorCategory.AUTH_FAILED:
            print("检查 api_key")
        return None

    return response.text
```

模型请求的重试交给各 SDK 内置机制（`max_retries`），本库不再额外重试。图片生成补充：OpenAI 内容审核拒绝（错误码如 `moderation_blocked`）为 `PROVIDER_ERROR`，不可重试，`vendor_code` 为厂商错误码；Gemini 响应中没有图片时为 `PROVIDER_ERROR`，`vendor_code` 为 `finishReason`（如 `IMAGE_SAFETY`）；对 Anthropic 调用图片生成报 `SDK_UNSUPPORTED_FEATURE`；输入图片无法识别 MIME 类型报 `CONFIG_INVALID`。

| category | 触发条件 | 可重试 |
|---|---|---|
| `CONFIG_INVALID` | 配置缺失、取值非法、`provider_options` 键冲突、工作目录不存在 | 否 |
| `AUTH_MISSING` | 需要的 key 为空、CLI 未登录 | 否 |
| `AUTH_FAILED` | HTTP 401；Gemini 400 且详情含 `API_KEY_INVALID` | 否 |
| `PERMISSION_DENIED` | HTTP 403 | 否 |
| `MODEL_UNAVAILABLE` | HTTP 404 | 否 |
| `RATE_LIMITED` | HTTP 429（非额度类）、Agent 同时运行数达到上限 | 是 |
| `QUOTA_EXCEEDED` | HTTP 402 或 429，且厂商明确返回额度、余额、预算或账单错误 | 否 |
| `TIMEOUT` | 请求或 run 超时、HTTP 408 | 是 |
| `CANCELLED` | 调用方取消 | 否 |
| `NETWORK_ERROR` | 连接失败、连接中断 | 是 |
| `PROVIDER_ERROR` | HTTP 5xx（可重试）、其余 4xx、Agent 返回失败结果 | 视状态码 |
| `SDK_UNSUPPORTED_FEATURE` | 请求了 SDK 或 CLI 版本不支持的能力 | 否 |
| `CLI_NOT_FOUND` | 可执行文件不存在 | 否 |
| `CLI_VERSION_UNSUPPORTED` | `--version` 解析出的版本低于最低支持版本 | 否 |
| `CLI_PROCESS_FAILED` | 进程非零退出且没有结果、输出超过上限；`--version` 非零退出、被信号结束、超时或无法启动（消息含命令、退出码或原因与 stderr 末尾） | 否 |
| `CLI_PROTOCOL_ERROR` | 输出不符合 stream-json / JSON-RPC、握手失败、单条消息超限；`--version` 退出码为 0 但解析不到版本号 | 否 |
| `AGENT_APPROVAL_REQUIRED` | 操作需要审批但被拒绝导致 run 失败 | 否 |
| `SANDBOX_DENIED` | 沙箱拒绝导致 run 失败 | 否 |
| `INTERNAL_ERROR` | 本库自身缺陷 | 否 |

OpenAI Responses 和 Chat Completions 会在 SDK 重试前检查错误体。`insufficient_quota`、`credit_balance_exhausted` 和组织、项目、密钥预算耗尽只请求一次，保留厂商错误码。普通 429 仍按 `max_retries` 处理。兼容端的 HTTP 402 与 `Insufficient Balance`、Anthropic 的 HTTP 402 与 `billing_error` 也会归入额度错误。仅凭 402 无法确定欠费原因，此时保留 `PROVIDER_ERROR`。

## CLI 发现与受限调用
`v1.0.2` 的 `ephemeral` 模式支持 Claude Code 和 Codex 多图输入。使用 `auth_mode=api_key` 时，Codex 会核对登录回执。发现重复或错配的回复、登录报错或账号类型不符时停止发送。

Claude Code 可能把同一次回复分成多段。后续普通内容块不会清除先前的失败原因。出现 `is_error=true` 时，结合账单、权限、模型可用性及额度信息处理。`seven_day_overage_included` 与其他周额度窗口一样保留可得的重置时间。

Codex 发送正文或附件前会核对握手期间的限制通知、工具配置和指定型号。使用别名时请同时传入目录返回的模型信息，以便核实实际型号。临时执行会保留本轮确认的额度窗口和恢复时间。遇到冲突的工具快照或重复结束原因时，请停止执行整组工具，并从错误的执行信息读取可用的计量数据。

1. 调用 `discover_cli("codex")` 只读查找安装位置，Claude Code 使用 `claude_code`。按 PATH、版本管理器、用户目录、系统目录与桌面应用查找。未找到时返回空值。安装版本可以未知，实际版本由运行时探测核对。
2. 宿主核验可执行文件后，把核准的绝对路径写入对应 Agent 的 `executable_path`。指定路径不可用时直接拒绝。启用 `cli_existing_session` 并取得授权后，用 `await llm.agent("codex").login_status(scope="current_account")` 检查登录。仅返回状态和可得的到期时间。`isolated` 不读取本机身份。
3. `AgentRequest` 的 `execution_mode` 默认 `standard`。设置 `ephemeral` 后直接通过 CLI 协议运行单轮任务。`scope` 默认为 `isolated`，使用本机登录须显式选择 `current_account`。受限模式不接受恢复会话、工作目录、工具白名单或原生配置覆盖。Claude Code 禁用持久化和内置工具，Codex 请求临时只读线程并禁止联网。握手不满足限制时拒绝发送提示词。
4. Codex 生图须单独选择 `ephemeral_image`，将 `output_directory` 指向宿主授权且存在的绝对目录。成功时从 `result.artifacts` 读取本轮 PNG 文件的路径、线程和任务标识。只接收单个不超过 10 MiB 的普通文件。宿主复核归属和访问权限后使用，并负责清理交付文件。

Claude Code 的受限请求以 `result.status` 和 `result.error` 判断是否失败。CLI 返回 `subtype=success` 且 `is_error=true` 时仍是明确失败。`execution.vendor_finish_reason` 保留原值，`execution.failure_confirmed` 为真。根据本轮证据读取 `error.status_code`、`vendor_code`、`limit`、`available_at` 和用量，避免在登录失效、额度或余额不足时重复发送。

### 图文和附件的限制
同一条 user 消息可以按顺序放置多段文本、多张图片与文件。API 的 `ImagePart` 接受 URL 或带 MIME 类型的 Base64，文件来源按上表选择。库只构造请求，不主动下载或检查外部引用的内容。传输方式受协议限制，文件类型和上限还会受实际端点与模型约束。

| 接口 | 图片 | 文件与大小 |
|---|---|---|
| OpenAI Responses 与 Chat Completions | [图片要求](https://developers.openai.com/api/docs/guides/images-vision)列出 PNG、JPEG、WebP、静态 GIF，整次图片请求至多 512 MB | [文件要求](https://developers.openai.com/api/docs/guides/file-inputs)规定单文件小于 50 MB，同一请求文件合计至多 50 MB。Chat 适配器只收 PDF |
| Anthropic Messages | [直连视觉接口](https://platform.claude.com/docs/en/build-with-claude/vision)每张图片按 Base64 编码后至多 10 MB | [直连 PDF 接口](https://platform.claude.com/docs/en/build-with-claude/pdf-support)整次请求至多 128 MB。其他平台可能更低 |
| Gemini | `inlineData` 或 `fileData.fileUri` | [文件输入说明](https://ai.google.dev/gemini-api/docs/file-input-methods)列出内嵌请求 100 MB、PDF 50 MB。具体模型和接入方式须单独核验 |
| Claude Code `ephemeral` | PNG、JPEG、WebP，默认最多 90 张，解码后合计 20 MB | `vision=false` 时拒绝，目录未声明时允许 |
| Codex `ephemeral` | PNG、JPEG，解码后默认合计 4 MiB | 需要所选模型明确声明 `vision=true` |
| Codex `ephemeral_image` 及两家 `standard` 的统一附件字段 | 不接受 `AgentRequest.images` | 不提供通用文件传入。生图产物与输入能力分开 |

API 表中 MB 数值来自厂商文档。本库不按这些数值统一截断或限制自定义端点。宿主应在交付前按实际接入端点核验文件大小、内容和授权。外部引用缺少可核实的大小时保留未知。目录响应的字节上限只约束目录查询。

### 单轮请求与模型目录
- API 目录单页默认最多 4194304 字节。通过 `CatalogOptions` 的 `max_response_bytes` 指定 1 至 4194304，例如 2097152。仅丢弃无有效 ID 的记录时，`discarded_rows` 计数增加。分页未完成或能力声明含糊时检查 `partial` 和告警。重复型号明确否定优先，档位取交集，已知容量取小值。
- API 请求绑定 `model_info` 时，所选模型的 `vision`、`file_input` 或 `tools` 明确为 false，会在发送对应的图片、文件或工具定义前返回 `SDK_UNSUPPORTED_FEATURE`。能力缺失时仍按协议校验，宿主自行决定是否放行。
- 在 `ephemeral` 请求中用 `AgentRequest.images` 传入多张 `ImagePart`，文本在前，图片保持原顺序。使用 `mime_type` 与标准 `base64`，禁止引用外部 URL、文件或本地路径。`model_info` 需与所选模型一致。`tools` 仅 Codex `ephemeral` 支持，`ephemeral_image` 专用于生图。
- 可在 `agents.claude_code` 或 `agents.codex` 下设置 `max_input_images`、`max_input_image_bytes`，例如 `{"max_input_images": 90, "max_input_image_bytes": 20000000}`。这些值仅限制本地输入，不保证模型或服务接受同等大小的请求。
- `ToolDefinition` 的名称必须唯一，参数定义须为对象类型。通过 [Codex App Server](https://developers.openai.com/codex/app-server/) 单轮 `outputSchema` 限制提案，成功时从 `result.tool_calls` 读取本地 ID、名称和 JSON 对象字符串。库检查名称和 JSON 完整性，宿主按工具定义校验参数值、确认权限并执行。提案不会注册为 CLI 内置工具。
- 取消单次 API 流使用 `await stream.aclose()`，CLI 用 `await agent.interrupt(run_id)`。保留发起请求时的客户端引用。断流先核对派发证据和用量，OpenAI 与 Anthropic 的 `request_id` 在响应头可得时保留。Token 缺失记未知。关闭重试须将 `common.max_retries` 设为 0。

以下示例要求调用方先核准 CLI 路径，并授权使用现有账号。模型名和图片由调用方提供。设置 API 目录上限时需另外启用对应的 API 实例。

```python
from common_llm import AgentRequest, CatalogOptions, CommonLlm, ImagePart, ToolDefinition


async def propose(llm: CommonLlm, model_id: str, png_base64: str):
    catalog = await llm.list_models("cli", "codex", scope="current_account")
    model = catalog.get_model(model_id)
    if model is None or model.capabilities.get("vision") is not True:
        raise ValueError("所选模型缺少读图能力")

    request = AgentRequest(
        agent="codex",
        execution_mode="ephemeral",
        scope="current_account",
        model=model.id,
        model_info=model,
        prompt="根据图中编号提议查询对应记录",
        images=[ImagePart(mime_type="image/png", base64=png_base64)],
        tools=[
            ToolDefinition(
                name="lookup",
                parameters={
                    "type": "object",
                    "properties": {"number": {"type": "string"}},
                    "required": ["number"],
                },
            ),
        ],
    )
    result = await llm.agent("codex").run(request)
    if result.status != "completed":
        return result.status, result.execution, []

    return result.status, result.execution, result.tool_calls or []


async def list_api_models(llm: CommonLlm):
    options = CatalogOptions(max_response_bytes=2097152)
    return await llm.list_models("api", "openai", options=options)
```

### 调用结果与兼容性
- 同一目录中重复型号的能力取更严格的声明，`context_window_tokens` 保存可得的上下文窗口。将选中的模型信息传入请求，`supports_fast_mode` 明确为 false 时拒绝等效的快速等级和原生选项。
- Fast 独立于思考档位。Anthropic Messages 在支持的模型上使用 `speed=fast/standard`，Gemini Developer API 使用 `serviceTier=priority/standard`。按回执判断实际等级，缺少回执时保留未知，禁止据此重发。
- 工具增量仅用于展示。只在正常终态使用校验通过的整组调用。截断、过滤时调用集合为空，非法标识、参数或流式快照冲突可触发 `PROVIDER_ERROR`。`id_source` 为 `local` 的标识仅用于本地关联。
- 从 `result.execution` 或错误信息的对应字段读取派发状态、失败确认、终止原因、计量和实际等级。默认序列化保留原格式，持久化这些证据时须单独提取。断流、存在输出或用量时，先核对实际执行情况再决定是否重试。

## 查询模型与可选档位
启用 `agents.claude_code` 后可调用 `await llm.list_models("cli", "claude_code", scope="current_account")`。省略最后一个参数时使用隔离配置。只有显式指定 `current_account` 才读取本机 CLI 用户配置。探测在临时工作目录执行，仅发送模型列表、当前设置和初始化控制请求，不发送聊天消息。查询超时上限为 15 秒。

结果按具体版本去重，包含 display_name、aliases、is_default、declared_efforts。档位未声明时返回空值，明确不支持时返回空列表。档位表示 CLI 声明，调用时仍需核验权限与适配器支持。旧版明确拒绝控制请求时优先读取当前设置，其次读取帮助示例。降级目录均标为 `partial`，示例不能证明调用权限。

同一入口支持 CLI `codex` 和已启用的 API 实例。例如 `await llm.list_models("api", "openai")`。API 按配置地址和协议分页读取，拒绝重定向。Codex 通过 `model/list` 读取版本、默认档位、档位描述和服务等级。`list_models_all` 分来源报告失败，遇到重复游标或后页异常时保留已读结果和原因。重载会使旧查询结果失效，刷新不改当前选择。

`refresh_models` 对同一客户端、配置、来源和作用域的并发查询只发起一次探测。查询结束后不缓存结果。用 `get_model` 按具体 ID、别名或 `default` 选择模型。`get_model_capabilities` 额外接受宿主允许的档位列表，仅缩小可选范围。缺少能力声明时保留默认，不自行补全。以下片段只组装请求，`workspace` 为已有工作目录。

```python
catalog = await llm.refresh_models("cli", "claude_code", scope="current_account")
model = catalog.get_model_capabilities("opus", ["low", "medium", "high", "xhigh"])
if model and model.selectable_efforts and "xhigh" in model.selectable_efforts:
    request = AgentRequest(
        agent="claude_code",
        prompt="检查当前目录中的测试覆盖范围",
        working_directory=workspace,
        model=model.id,
        model_info=model,
        reasoning=Reasoning(effort="xhigh", include_content=True),
    )
```

### 分页与配置重载
下面的例子使用已启用的 Anthropic 实例。`limit` 控制上游单页数量，范围为 1 至 1000。`max_pages` 控制本次最多读取的页数，默认及上限均为 64。达到上限且还有下一页时，返回 `partial`、`page_limit` 和可续查的游标。仅在来源、实例和范围一致时复用游标。刷新合并时会区分所有查询选项。

```python
from dataclasses import replace
from common_llm import CatalogOptions

options = CatalogOptions(source="models", limit=50, max_pages=1, timeout_seconds=8)
page = await llm.refresh_models("api", "anthropic", options=options)
if llm.is_catalog_current(page) and page.next_cursor:
    second = await llm.list_models("api", "anthropic", options=replace(options, cursor=page.next_cursor))
```

可用 `source` 限定来源，API 用 `models`，Codex 用 `model/list`，Claude Code 用 `list_models`。指定来源时不接受其他来源的降级结果。`include_hidden` 默认关闭，开启后仍会过滤已退役型号。Claude Code 不支持游标、每页数量和隐藏项选项。超时单位为秒，CLI 保留 15 秒上限。

目录的 `observed_at` 是本次查询结束时的 Unix 秒。`is_catalog_current` 只检查本客户端配置是否仍有效，账号实时权限需另行核验。`ModelRequest` 和 `AgentRequest` 都可以携带 `model_info`。即使厂商没有声明档位，查询能力时传入的宿主限制也会生效。传入目录返回的原始对象，重载后重新查询。目录绑定、观测时间和续传消息的本地关联不会随 JSON 传递。

### 思考参数与内容
将 `model_info` 和请求一起传入可校验模型、声明档位和宿主限制。更换账号、模型或地址后重新查询。手填 ID 且没有目录信息时只做适配器校验。缺省档位不发送。只有模型与适配器都支持时，才能用 `none` 显式关闭。Claude Code 的 `ultracode` 单独传布尔值，开启要求 `xhigh`，退出传 false。Codex 支持声明中的 `ultra` 和 `persistent`。Codex 与 OpenAI Responses 的 `summary_mode` 可单独请求公开摘要。预算必须为正整数，不能和档位或同名原生参数同时传入。

Agent 默认不返回思考内容。打开 `include_content` 后按顺序消费 `reasoning_started`、`reasoning_delta` 和 `reasoning_completed`。用运行 ID 和段 ID 关联，正文与 `reasoning_parts` 分开。父工具 ID 只标识调用关系。完整结果直接读取 `reasoning_parts`，无需开启事件收集。

API 响应仍保留原始协议片段。同一对话的工具续传使用 `continuation` 并传入原提供商实例名。展示只读 `response.get_reasoning_parts(True)`，其中不含签名和脱敏块。关闭展示时不要渲染思考增量、协议片段或原始事件。不要跨账号、地址或会话复用上下文。

`Reasoning` 的 `fast` 与 `service_tier` 只能指定一项。Claude Code 的快速模式与 Ultracode 共同写入一次设置。Codex 优先使用目录声明的 `fast` 或 `priority`，关闭时使用 `default`。OpenAI 在未声明快速等级时使用 `priority`。未指定时不主动切换，启用前应核对服务价格和账号能力。Responses 不接受 `summary_mode=none`，关闭摘要时省略该字段并关闭内容选项。

续传辅助方法保留签名和片段顺序。Anthropic 与 Gemini 思考片段缺少签名，或 Responses 思考片段缺少条目标识时，返回 `CONFIG_INVALID`。旧配置创建的续传消息不能交给重载后的客户端。

### 缓存写入与耗时
Anthropic 和 Claude Code 的原生用量对象提供 `cache_write_tokens`，默认契约 JSON 保留原字段。输入已包含缓存读取与写入。普通输入 10、读取 30、写入 20 时，输入为 60，输出 4 时总计 64。缺失值保持未知。

Agent 汇总结果的 `first_text_ms`、`reasoning_ms`、`elapsed_ms` 分别表示从开始收集到首段助手正文、可观察的思考段合计和本地收集总耗时，单位均为毫秒。重叠的思考段只计一次。未收到对应事件时，该指标保持未知。耗时包含本地等待，不能用于推算计费用量。

### 额度与恢复
`await llm.get_quota("cli", "codex", scope="current_account")` 只在 CLI 已有会话模式下读取当前 Codex 账户。`refresh_quota` 重新查询，`list_quotas` 保留各来源的成功结果和错误。无查询协议时返回 `unknown`。余额为字符串，`credits` 不能换算为货币。

每次运行创建一个 `watch_quota` 观察器。将 `rate_limit_event` 或 `account/rateLimits/updated` 原始事件的 payload 与当前模型传给 `observe`。返回值是去重后的变更名列表，`quota_updated`、`quota_warning`、`quota_exhausted`、`availability_changed` 独立于运行终态。仅处理实际收到的事件。读取观察器的 `snapshot` 后用 `get_availability` 判断对应型号。5 小时为 300 分钟，周额度为 10080 分钟。时间使用 Unix 秒。多个阻塞取最晚恢复时间，有缺失时保持未知。预警允许继续，超额状态只读。

错误保留原有分类和厂商码。`error.info.get_recovery(has_output=True)` 中的布尔参数表示已有输出或工具副作用，此时禁止自动重放。OpenAI 协议的普通 429 按 `max_retries` 有限重试，`Retry-After` 可用秒数或 HTTP 日期，超过 60 秒时直接交给调用方。登录失效、余额和预算问题分别按恢复动作处理。

OpenAI 流内失败和目录失败会核对结构化额度错误码。收到用量耗尽信号后优先读取窗口和实际重置时间，只有错误文本时不推算时间。不同模型和限额标识的窗口分别保留。持续处于预警区间只更新用量，状态变化时才再次通知预警或耗尽。

## 依赖版本
| 依赖 | 锁定版本 | 用途 |
|---|---|---|
| Python | 3.11+ | 运行时 |
| `openai` | 3.51.0 | OpenAI Responses / Chat Completions / Embeddings |
| `anthropic` | 2.8.0 | Anthropic Messages API |
| `google-genai` | 3.3.0 | Gemini generateContent、embed_content |
| `claude-agent-sdk` | 0.2.182 | Claude Code Agent |
| `openai-codex` | 0.169.0 | Codex Agent（经 App Server） |
| `openai-codex-cli-bin` | 0.169.0 | `openai-codex` 的依赖，本库不使用其内置二进制 |
| `PyYAML` | 6.0.3 | YAML 配置文件 |
| `pydantic` | 2.14.3 | 由上述 SDK 引入，用于契约类型与配置校验 |
| `ruff`（开发） | 0.17.5 | 静态检查 |
| `mypy`（开发） | 2.4.1 | 类型检查 |
| `types-PyYAML`（开发） | 6.0.12.20261113 | PyYAML 类型存根 |

直接依赖在 `pyproject.toml` 中固定版本，完整依赖树见 `uv.lock`。本库不实现 HTTP 兜底，不直接依赖 `httpx2`。

## 已知限制
- 只提供 async 接口，没有同步包装。
- `anthropic` 2.8.0 的 `messages.create` 不提供 `temperature` 参数，请求带 `temperature` 时报 `SDK_UNSUPPORTED_FEATURE`；如需设置请放入 `provider_options`。
- Gemini SDK 不支持单独设置连接超时，`connect_timeout_seconds` 对 Gemini 不生效；Gemini 没有请求 ID，`request_id` 为 `None`。
- 流式响应的 `raw_response` 只在 OpenAI Responses 中提供，其余为 `None`。
- OpenAI Responses 的多段思考摘要合并为一段文本（以空行连接），回传时作为一段摘要发送；`reasoning_text` 内容不映射。Chat Completions 的 `reasoning_content` 不是 OpenAI 官方字段，只有 DeepSeek 等兼容端点返回。
- `google-genai` 3.3.0 把 `generationConfig.thinkingConfig` 的子键按 snake_case 发送（如 `thinking_level`），Gemini 接口同时接受 snake_case 与 camelCase 写法。
- 常规 Agent 子进程由 SDK 启动和结束：`kill_grace_seconds` 不生效（Claude SDK 关闭 stdin 后等待 5 秒再发 SIGTERM，Codex SDK 等待 2 秒后强制结束）；SDK 不暴露退出码，`AgentResult.exit_code` 始终为 `None`；SDK 不暴露原始输出行，`max_output_bytes` 与 Codex 的 `max_line_bytes` 按消息重新序列化后的字节数计算。
- 两个 Agent SDK 都会把父进程环境变量与传入的 `env` 合并，本库把未列入 `env_allowlist` 且不属于运行必需（`PATH`、`HOME` 等）的变量置为空字符串，而不是从子进程环境中移除。
- `openai-codex` 的 `AsyncCodex` 不接受审批处理器，Codex 适配器改用 `CodexClient` 并在线程中调用；为保证审批事件与通知的先后顺序，适配器覆盖了 `CodexClient` 的内部方法 `_coerce_notification`，升级 `openai-codex` 时需要复核。
- Claude Code 不发出 `file_changed` 事件（从 Edit / Write 工具调用推断属于猜测）；Codex 不提供成本，`cost_usd` 为 `None`。
- Gemini 图片生成不支持蒙版、部分图片（`partial_images`）、`size`、`quality`、`output_format`、`output_compression`、`background`，也不支持 URL 输入图片，传入时报 `SDK_UNSUPPORTED_FEATURE`；不支持 Imagen（只在 Vertex AI 可用）。
- OpenAI Images 路径不支持 URL 输入图片，本库不代为下载；Images API 用量没有缓存与推理明细，`cached_input_tokens` 与 `reasoning_tokens` 为 `None`。
- 文件输入：OpenAI（Responses 与 Chat）`base64` 未传 `filename` 时不补默认文件名，直接报 `CONFIG_INVALID`，因为厂商对不带 `filename` 的 `file_data` 返回 400；Anthropic `text/plain` 只能经 `file_id` 使用，纯文本内容请改用 `TextPart`；Gemini `base64` 先解码为 bytes 再由 SDK 编码发送，不是合法标准 base64 时报 `CONFIG_INVALID`。
- Prompt caching：只支持 Anthropic 显式断点，OpenAI 与 Gemini 传入 `cache_control` 报 `SDK_UNSUPPORTED_FEATURE`；不管理 Gemini `cachedContent` 资源。本地不计数断点，超过 4 个由厂商返回 400。
- Embeddings：只支持 OpenAI 与 Gemini 官方接口，不针对 OpenAI 兼容端点做适配与测试；Anthropic 没有 embedding 接口。超过厂商单次上限（OpenAI 最多 2048 条、单条 8192 token、合计 300000 token）时由厂商返回错误，本库不自动分批，也不提供向量存储与相似度计算。Gemini 响应中的 `usageMetadata` 不映射（Go SDK 不提供该字段，为保持四语言一致），`input_tokens` 始终为 `None`。不提供 `include_raw_response`，需要原始响应时经 `native_client()` 调用。

## 示例
| 文件 | 用途 | 运行命令 |
|---|---|---|
| `examples/text_generation.py` | 从 `common-llm.yaml` 加载配置，完成一次非流式生成 | `uv run python examples/text_generation.py openai` |
| `examples/stream_generation.py` | 流式打印文本增量与完成原因 | `uv run python examples/stream_generation.py anthropic` |
| `examples/coding_agent.py` | 执行一次 Agent run，打印事件流并使用自定义审批处理器 | `uv run python examples/coding_agent.py claude_code ./workspace` |
| `examples/config_switch.py` | 同时配置官方 OpenAI 与 OpenAI 兼容端点，按实例名切换 | `uv run python examples/config_switch.py` |
| `examples/image_generation.py` | 文生图并把结果保存到文件 | `uv run python examples/image_generation.py openai ./output` |
| `examples/embedding.py` | 计算多条文本的向量并打印维度 | `uv run python examples/embedding.py openai` |
| `examples/reasoning.py` | 开启思考并返回思考内容，按顺序打印思考片段、正文与推理 token | `uv run python examples/reasoning.py anthropic` |
| `examples/file_input.py` | 以 base64 发送本地 PDF，要求一句话概括内容 | `uv run python examples/file_input.py ./sample.pdf openai` |
| `examples/prompt_caching.py` | 在较长的 system 文本上设置缓存断点，连续请求两次对比 `cached_input_tokens` | `uv run python examples/prompt_caching.py anthropic` |
| `examples/database_config_provider.py` | 用 `sqlite3` 配置表实现 `ConfigProvider` 并演示 `reload()` | `uv run python examples/database_config_provider.py` |

## 许可证
本项目基于 [MIT License](../LICENSE) 发布。
