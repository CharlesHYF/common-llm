# -*- coding: utf-8 -*-
"""
基于官方 anthropic SDK 的 Messages API 适配器
创建日期：2026-11-16
修改日期：2026-12-31
"""
import json
from collections.abc import AsyncGenerator
from typing import Any

import anthropic
from anthropic import AsyncAnthropic
from anthropic.types import CacheControlEphemeralParam, TextBlockParam

from common_llm.core.errors import CommonLlmError, ErrorCategory, build_error, classify_http_status
from common_llm.core.ids import IdFactory
from common_llm.core.model_client import BaseModelClient
from common_llm.core.model_support import (
    ModelCallContext,
    ModelEventSequencer,
    build_model_response,
    build_unsupported_file_error,
    build_unsupported_reasoning_error,
    compact_json,
    dump_sdk_object,
    merge_provider_options,
    read_error_body,
    read_mapping,
    sum_counts,
)
from common_llm.core.settings import ProviderSettings
from common_llm.core.types import (
    FEATURE_FILE_INPUT,
    FEATURE_PROMPT_CACHING,
    FEATURE_REASONING,
    FEATURE_STREAMING,
    FEATURE_STRUCTURED_OUTPUT,
    FEATURE_TOOL_CALLS,
    FEATURE_VISION,
    CacheControl,
    FilePart,
    FinishReason,
    ImagePart,
    Message,
    ModelEvent,
    ModelRequest,
    ModelResponse,
    Reasoning,
    ReasoningPart,
    ResponseContentPart,
    TextPart,
    ToolCallPart,
    ToolResultPart,
    Usage,
)

MAX_TOKENS_OPTION = "max_tokens"
# output_config 按子键合并，不整体作为已映射字段，见 merge_output_config
OUTPUT_CONFIG_OPTION = "output_config"
MAPPED_KEYS = (
    "model",
    "messages",
    "system",
    "tools",
    "tool_choice",
    "max_tokens",
    "stream",
)
REASONING_KEYS = ("thinking",)


def map_anthropic_finish(stop_reason: str | None) -> FinishReason:
    """
    映射 stop_reason
    """
    if stop_reason in ("end_turn", "stop_sequence"):
        return "stop"

    if stop_reason == "max_tokens":
        return "length"

    if stop_reason == "tool_use":
        return "tool_calls"

    if stop_reason == "refusal":
        return "content_filter"

    return "other"


def map_anthropic_usage(usage: dict[str, Any] | None) -> Usage:
    """
    inputTokens 为 input_tokens 加两类缓存 token 的总输入量
    """
    raw_usage = usage or {}
    input_tokens = raw_usage.get("input_tokens")
    total_input: int | None = None
    if input_tokens is not None:
        total_input = input_tokens + (raw_usage.get("cache_creation_input_tokens") or 0) + (raw_usage.get("cache_read_input_tokens") or 0)

    output_tokens = raw_usage.get("output_tokens")
    return Usage(
        input_tokens=total_input,
        output_tokens=output_tokens,
        cached_input_tokens=raw_usage.get("cache_read_input_tokens"),
        cache_write_tokens=raw_usage.get("cache_creation_input_tokens"),
        reasoning_tokens=read_mapping(raw_usage, "output_tokens_details").get("thinking_tokens"),
        total_tokens=sum_counts(total_input, output_tokens),
    )


def build_cache_control_param(cache_control: CacheControl) -> CacheControlEphemeralParam:
    """
    把缓存断点转为 cache_control 参数，ttl 未设置时不发送，由厂商按 5m 处理
    """
    param: CacheControlEphemeralParam = {"type": "ephemeral"}
    if cache_control.ttl == "5m":
        param["ttl"] = "5m"
    elif cache_control.ttl == "1h":
        param["ttl"] = "1h"

    return param


def add_cache_control(block: dict[str, Any], cache_control: CacheControl | None) -> dict[str, Any]:
    """
    片段设置了缓存断点时给同位置的块加 cache_control
    """
    if cache_control is not None:
        block["cache_control"] = build_cache_control_param(cache_control)

    return block


def build_image_block(part: ImagePart) -> dict[str, Any]:
    """
    转为 image 内容块
    """
    if part.url:
        return add_cache_control({"type": "image", "source": {"type": "url", "url": part.url}}, part.cache_control)

    return add_cache_control({"type": "image", "source": {"type": "base64", "media_type": part.mime_type, "data": part.base64}}, part.cache_control)


def build_document_block(part: FilePart, provider: str) -> dict[str, Any]:
    """
    把文件片段转为 document 块，base64 与 url 只接受 application/pdf，fileId 另接受 text/plain，filename 不发送
    """
    if part.file_id is not None:
        if part.mime_type != "application/pdf" and part.mime_type != "text/plain":
            raise build_unsupported_file_error(provider, f"mimeType 为 {part.mime_type} 的 fileId 文件")

        return add_cache_control({"type": "document", "source": {"type": "file", "file_id": part.file_id}}, part.cache_control)

    if part.mime_type != "application/pdf":
        raise build_unsupported_file_error(provider, f"mimeType 为 {part.mime_type} 的 base64 或 url 文件")

    if part.url is not None:
        return add_cache_control({"type": "document", "source": {"type": "url", "url": part.url}}, part.cache_control)

    return add_cache_control({"type": "document", "source": {"type": "base64", "media_type": "application/pdf", "data": part.base64}}, part.cache_control)


def parse_tool_arguments(arguments: str) -> Any:
    """
    把 JSON 字符串参数解析为对象，空字符串按空对象处理
    """
    if not arguments:
        return {}

    return json.loads(arguments)


def build_thinking_block(part: ReasoningPart) -> dict[str, Any] | None:
    """
    把 reasoning 片段转为 thinking 或 redacted_thinking 块，没有签名时无法回传，返回 None
    """
    if not part.signature:
        return None

    if part.redacted:
        return {"type": "redacted_thinking", "data": part.signature}

    return {"type": "thinking", "thinking": part.text or "", "signature": part.signature}


def build_system_blocks(system_parts: list[TextPart]) -> list[TextBlockParam]:
    """
    每个 system text 片段组装为一个 text 块，块之间不插入分隔符
    """
    blocks: list[TextBlockParam] = []
    for part in system_parts:
        block: TextBlockParam = {"type": "text", "text": part.text}
        if part.cache_control is not None:
            block["cache_control"] = build_cache_control_param(part.cache_control)

        blocks.append(block)

    return blocks


def build_anthropic_messages(messages: list[Message], provider: str) -> tuple[list[TextBlockParam] | None, list[dict[str, Any]]]:
    """
    system 消息映射为 text 块数组形式的 system 参数，tool 消息转为 user 角色的 tool_result 块
    """
    system_parts: list[TextPart] = []
    converted: list[dict[str, Any]] = []
    for message in messages:
        if message.role == "system":
            for part in message.content:
                if isinstance(part, TextPart):
                    # 空文本不发送为 text 块
                    if part.text != "":
                        system_parts.append(part)
                elif isinstance(part, ImagePart) and part.cache_control is not None:
                    raise build_error(ErrorCategory.SDK_UNSUPPORTED_FEATURE, f"provider {provider} 的 system 只接受 text 块，不支持带 cacheControl 的图片", provider=provider)

            continue

        blocks: list[dict[str, Any]] = []
        for part in message.content:
            if isinstance(part, TextPart):
                blocks.append(add_cache_control({"type": "text", "text": part.text}, part.cache_control))
            elif isinstance(part, ImagePart):
                blocks.append(build_image_block(part))
            elif isinstance(part, FilePart):
                blocks.append(build_document_block(part, provider))
            elif isinstance(part, ToolCallPart):
                blocks.append(add_cache_control({"type": "tool_use", "id": part.id, "name": part.name, "input": parse_tool_arguments(part.arguments)}, part.cache_control))
            elif isinstance(part, ReasoningPart):
                thinking_block = build_thinking_block(part)
                if thinking_block is not None:
                    blocks.append(thinking_block)
            elif isinstance(part, ToolResultPart):
                result_block: dict[str, Any] = {
                    "type": "tool_result",
                    "tool_use_id": part.tool_call_id,
                    "content": part.content,
                }
                if part.is_error is not None:
                    result_block["is_error"] = part.is_error

                blocks.append(add_cache_control(result_block, part.cache_control))

        role = "assistant" if message.role == "assistant" else "user"
        converted.append({"role": role, "content": blocks})

    if not system_parts:
        return None, converted

    return build_system_blocks(system_parts), converted


def map_thinking_block(block: dict[str, Any]) -> ReasoningPart:
    """
    把 thinking 或 redacted_thinking 块映射为 reasoning 片段，display 为 omitted 时的空思考文本记为 None
    """
    if block.get("type") == "redacted_thinking":
        return ReasoningPart(text=None, signature=block.get("data"), redacted=True)

    return ReasoningPart(text=block.get("thinking") or None, signature=block.get("signature") or None)


def build_reasoning_params(reasoning: Reasoning | None, provider: str) -> tuple[dict[str, Any] | None, str | None]:
    """
    组装 thinking 参数与 output_config.effort，minimal 不支持；includeContent 为 true 且没有 thinking 时开启 adaptive
    """
    if reasoning is None:
        return None, None

    if reasoning.effort == "minimal":
        raise build_unsupported_reasoning_error(provider, "reasoning.effort=minimal")

    thinking: dict[str, Any] | None = None
    effort: str | None = None
    if reasoning.effort == "none":
        thinking = {"type": "disabled"}
    elif reasoning.effort is not None:
        effort = reasoning.effort

    if reasoning.budget_tokens is not None:
        thinking = {"type": "enabled", "budget_tokens": reasoning.budget_tokens}

    if reasoning.include_content is True:
        if thinking is None:
            thinking = {"type": "adaptive"}

        thinking["display"] = "summarized"

    return thinking, effort


def map_anthropic_message(provider: str, message: dict[str, Any], trace_id: str, request_id: str | None, include_raw: bool) -> ModelResponse:
    """
    把 Message 对象映射为 ModelResponse
    """
    content_parts: list[ResponseContentPart] = []
    for block in message.get("content") or []:
        if block.get("type") == "text":
            content_parts.append(TextPart(text=block.get("text") or ""))
        elif block.get("type") == "tool_use":
            content_parts.append(ToolCallPart(
                id=block["id"] if isinstance(block.get("id"), str) else "",
                name=block["name"] if isinstance(block.get("name"), str) else "",
                arguments=compact_json(block.get("input")),
            ))
        elif block.get("type") in ("thinking", "redacted_thinking"):
            content_parts.append(map_thinking_block(block))

    stop_reason = message.get("stop_reason")
    raw_response: dict[str, Any] | None = None
    if include_raw:
        raw_response = message

    return build_model_response(
        provider=provider,
        model=message.get("model"),
        response_id=message.get("id"),
        content_parts=content_parts,
        finish_reason=map_anthropic_finish(stop_reason),
        vendor_finish_reason=stop_reason,
        usage=map_anthropic_usage(message.get("usage")),
        trace_id=trace_id,
        request_id=request_id,
        effective_tier=read_mapping(message, "usage").get("speed"),
        raw_response=raw_response,
    )


class AnthropicModelClient(BaseModelClient):
    """
    Anthropic Messages API 适配器，max_tokens 缺省取 native_options.max_tokens
    """

    mapped_option_keys = MAPPED_KEYS
    reasoning_option_keys = REASONING_KEYS
    features = (FEATURE_STREAMING, FEATURE_TOOL_CALLS, FEATURE_STRUCTURED_OUTPUT, FEATURE_VISION, FEATURE_REASONING, FEATURE_FILE_INPUT, FEATURE_PROMPT_CACHING)

    def __init__(self, settings: ProviderSettings, trace_id_factory: IdFactory | None = None) -> None:
        super().__init__(settings, trace_id_factory)
        client_options: dict[str, Any] = {
            "api_key": settings.api_key,
            "timeout": anthropic.Timeout(settings.timeout_seconds, connect=settings.connect_timeout_seconds),
            "max_retries": settings.max_retries,
        }
        if settings.base_url:
            client_options["base_url"] = settings.base_url

        self._client = AsyncAnthropic(**client_options)

    def native_client(self) -> AsyncAnthropic:
        return self._client

    async def close_native_client(self) -> None:
        await self._client.close()

    def merge_options(self, request: ModelRequest) -> dict[str, Any]:
        # 配置级 native_options.max_tokens 是 maxOutputTokens 的默认值，不作为额外参数透传
        native_options: dict[str, Any] = {}
        for key, value in self.settings.native_options.items():
            if key != MAX_TOKENS_OPTION:
                native_options[key] = value

        return merge_provider_options(native_options, request.provider_options, self.resolve_mapped_keys(request), self.name)

    def merge_output_config(self, library_config: dict[str, Any], extra_body: dict[str, Any]) -> dict[str, Any] | None:
        """
        合并本库写入的 output_config 子键与 providerOptions.output_config，子键重名时报 CONFIG_INVALID
        """
        # 本库没有写入子键时 providerOptions.output_config 原样经 extra_body 透传
        if not library_config:
            return None

        native_config = extra_body.pop(OUTPUT_CONFIG_OPTION, None)
        if native_config is None:
            return library_config

        if not isinstance(native_config, dict):
            raise build_error(ErrorCategory.CONFIG_INVALID, "providerOptions.output_config 必须是对象", provider=self.name)

        merged: dict[str, Any] = {}
        for key, value in native_config.items():
            if key in library_config:
                raise build_error(
                    ErrorCategory.CONFIG_INVALID,
                    f"providerOptions.output_config.{key} 与已映射字段重名，请改用统一请求字段",
                    provider=self.name,
                )

            merged[key] = value

        for key, value in library_config.items():
            merged[key] = value

        return merged

    def resolve_max_tokens(self, request: ModelRequest) -> int:
        """
        取 maxOutputTokens，缺省取 native_options.max_tokens，都没有时报 CONFIG_INVALID
        """
        if request.max_output_tokens is not None:
            return request.max_output_tokens

        configured = self.settings.native_options.get(MAX_TOKENS_OPTION)
        if isinstance(configured, int) and not isinstance(configured, bool):
            return configured

        raise build_error(ErrorCategory.CONFIG_INVALID, "Anthropic 请求必须提供 maxOutputTokens 或配置 native_options.max_tokens", provider=self.name)

    def build_params(self, context: ModelCallContext) -> dict[str, Any]:
        """
        组装 messages.create 参数，providerOptions 经 extra_body 透传
        """
        request = context.request
        if request.temperature is not None:
            raise build_error(
                ErrorCategory.SDK_UNSUPPORTED_FEATURE,
                "anthropic 2.8.0 的 messages.create 不提供 temperature 参数，如需设置请通过 providerOptions 传入",
                provider=self.name,
            )

        system_param, messages = build_anthropic_messages(request.messages, self.name)
        params: dict[str, Any] = {
            "model": context.model,
            "messages": messages,
            "max_tokens": self.resolve_max_tokens(request),
            "timeout": context.timeout_seconds,
        }
        if system_param is not None:
            params["system"] = system_param

        if request.tools:
            tools: list[dict[str, Any]] = []
            for tool in request.tools:
                tool_param: dict[str, Any] = {
                    "name": tool.name,
                    "input_schema": tool.parameters,
                }
                if tool.description is not None:
                    tool_param["description"] = tool.description

                tools.append(add_cache_control(tool_param, tool.cache_control))

            params["tools"] = tools

        tool_choice = request.tool_choice
        if tool_choice is not None:
            if tool_choice.type == "tool":
                params["tool_choice"] = {"type": "tool", "name": tool_choice.name}
            elif tool_choice.type == "required":
                params["tool_choice"] = {"type": "any"}
            else:
                params["tool_choice"] = {"type": tool_choice.type}

        thinking, effort = build_reasoning_params(request.reasoning, self.name)
        if thinking is not None:
            params["thinking"] = thinking

        library_config: dict[str, Any] = {}
        if effort is not None:
            library_config["effort"] = effort

        response_format = request.response_format
        if response_format is not None and response_format.type == "json_schema":
            library_config["format"] = {"type": "json_schema", "schema": response_format.json_schema}

        extra_body = dict(context.extra_body)
        output_config = self.merge_output_config(library_config, extra_body)
        if output_config is not None:
            params["output_config"] = output_config

        if extra_body:
            params["extra_body"] = extra_body

        return params

    async def invoke_generate(self, context: ModelCallContext) -> ModelResponse:
        create_message: Any = self._client.messages.create
        message = await create_message(**self.build_params(context))
        request_id = getattr(message, "_request_id", None)
        include_raw = context.request.include_raw_response is True
        return map_anthropic_message(self.name, dump_sdk_object(message), context.trace_id, request_id, include_raw)

    async def invoke_stream(self, context: ModelCallContext, sequencer: ModelEventSequencer) -> AsyncGenerator[ModelEvent, None]:
        create_message: Any = self._client.messages.create
        params = self.build_params(context)
        params["stream"] = True
        stream = await create_message(**params)
        request_id = stream.response.headers.get("request-id")
        sequencer.request_id = request_id
        message: dict[str, Any] = {}
        raw_usage: dict[str, Any] = {}
        blocks: dict[int, dict[str, Any]] = {}
        tool_indexes: dict[int, int] = {}
        invalid = build_error(ErrorCategory.PROVIDER_ERROR, "工具调用内容块不完整", provider=self.name, request_id=request_id)
        stop_reason: str | None = None
        terminal: ModelResponse | None = None
        try:
            async for raw_event in stream:
                if terminal is not None:
                    raise build_error(ErrorCategory.PROVIDER_ERROR, "终态之后仍有响应事件", provider=self.name, request_id=request_id)

                event = dump_sdk_object(raw_event)
                event_type = event.get("type")
                if stop_reason and event_type in ("message_start", "content_block_start", "content_block_delta", "content_block_stop"):
                    raise invalid

                if event_type == "message_start":
                    message = read_mapping(event, "message")
                    for key, value in read_mapping(message, "usage").items():
                        raw_usage[key] = value

                    sequencer.execution.usage = map_anthropic_usage(raw_usage)

                    yield sequencer.started(message.get("model"), message.get("id"))
                elif event_type == "content_block_start":
                    block = read_mapping(event, "content_block")
                    block_index = int(event.get("index") or 0)
                    if block_index in blocks:
                        raise invalid

                    if block.get("type") == "text":
                        blocks[block_index] = {"type": "text", "text": block.get("text") or ""}
                        text_event = sequencer.text(block.get("text"))
                        if text_event is not None:
                            yield text_event
                    elif block.get("type") == "thinking":
                        blocks[block_index] = {"type": "thinking", "thinking": block.get("thinking") or "", "signature": block.get("signature") or ""}
                        reasoning_event = sequencer.reasoning(block.get("thinking"))
                        if reasoning_event is not None:
                            yield reasoning_event
                    elif block.get("type") == "redacted_thinking":
                        blocks[block_index] = {"type": "redacted_thinking", "data": block.get("data")}
                    elif block.get("type") == "tool_use":
                        if not isinstance(block.get("input"), dict) or len(tool_indexes) >= 1024:
                            raise invalid

                        tool_index = len(tool_indexes)
                        tool_indexes[block_index] = tool_index
                        blocks[block_index] = {"type": "tool_call", "id": block.get("id") or "", "name": block.get("name") or "", "arguments": "", "input": block["input"]}
                        delta_event = sequencer.tool_delta(tool_index, block.get("id"), block.get("name"), "")
                        if delta_event is not None:
                            yield delta_event
                elif event_type == "content_block_delta":
                    block_index = int(event.get("index") or 0)
                    delta = read_mapping(event, "delta")
                    if delta.get("type") == "text_delta" and block_index in blocks:
                        blocks[block_index]["text"] += delta.get("text") or ""
                        text_event = sequencer.text(delta.get("text"))
                        if text_event is not None:
                            yield text_event
                    elif delta.get("type") == "thinking_delta" and block_index in blocks:
                        blocks[block_index]["thinking"] += delta.get("thinking") or ""
                        reasoning_event = sequencer.reasoning(delta.get("thinking"))
                        if reasoning_event is not None:
                            yield reasoning_event
                    elif delta.get("type") == "signature_delta" and block_index in blocks:
                        blocks[block_index]["signature"] += delta.get("signature") or ""
                    elif delta.get("type") == "input_json_delta":
                        if block_index not in tool_indexes or blocks[block_index].get("closed") or blocks[block_index]["input"]:
                            raise invalid

                        blocks[block_index]["arguments"] += delta.get("partial_json") or ""
                        if len(blocks[block_index]["arguments"]) > 1048576:
                            raise invalid

                        delta_event = sequencer.tool_delta(tool_indexes[block_index], None, None, delta.get("partial_json"))
                        if delta_event is not None:
                            yield delta_event
                elif event_type == "content_block_stop":
                    block_index = int(event.get("index") or 0)
                    if block_index in tool_indexes:
                        if blocks[block_index].get("closed"):
                            raise invalid

                        blocks[block_index]["closed"] = True
                elif event_type == "message_delta":
                    reason = read_mapping(event, "delta").get("stop_reason")
                    if reason and stop_reason:
                        raise invalid

                    stop_reason = reason or stop_reason
                    # message_delta 的非空用量字段覆盖 message_start 中的值
                    for key, value in read_mapping(event, "usage").items():
                        if value is not None:
                            raw_usage[key] = value

                    sequencer.execution.usage = map_anthropic_usage(raw_usage)
                elif event_type == "message_stop":
                    if stop_reason == "tool_use":
                        for index in tool_indexes:
                            if not blocks[index].get("closed"):
                                raise invalid

                    usage = map_anthropic_usage(raw_usage)
                    yield sequencer.usage(usage)
                    response = build_model_response(
                        provider=self.name,
                        model=message.get("model"),
                        response_id=message.get("id"),
                        content_parts=self.build_stream_parts(blocks),
                        finish_reason=map_anthropic_finish(stop_reason),
                        vendor_finish_reason=stop_reason,
                        usage=usage,
                        trace_id=context.trace_id,
                        request_id=request_id,
                        effective_tier=raw_usage.get("speed"),
                        raw_response=None,
                    )
                    terminal = response

            if terminal is not None:
                yield sequencer.completed(terminal)
        finally:
            await stream.close()

    def build_stream_parts(self, blocks: dict[int, dict[str, Any]]) -> list[ResponseContentPart]:
        """
        按内容块序号组装参数增量或起始输入
        """
        content_parts: list[ResponseContentPart] = []
        for block_index in sorted(blocks.keys()):
            block = blocks[block_index]
            if block["type"] == "text":
                content_parts.append(TextPart(text=block["text"]))
                continue

            if block["type"] in ("thinking", "redacted_thinking"):
                content_parts.append(map_thinking_block(block))
                continue

            content_parts.append(ToolCallPart(id=block["id"], name=block["name"], arguments=block["arguments"] or compact_json(block["input"])))

        return content_parts

    def map_exception(self, error: Exception) -> CommonLlmError:
        if isinstance(error, anthropic.APIStatusError):
            body = read_error_body(error.body)
            vendor_code = body.get("type")
            category, retriable = classify_http_status(error.status_code, vendor_code == "billing_error", False)
            return build_error(
                category,
                f"Anthropic 返回 HTTP {error.status_code}：{body.get('message') or error.message}",
                provider=self.name,
                retriable=retriable,
                request_id=error.request_id,
                vendor_code=str(vendor_code) if vendor_code is not None else None,
                status_code=error.status_code,
                retry_header=error.response.headers.get("retry-after"),
                cause=error,
            )

        if isinstance(error, anthropic.APITimeoutError):
            return build_error(ErrorCategory.TIMEOUT, "Anthropic 请求超时", provider=self.name, cause=error)

        if isinstance(error, anthropic.APIConnectionError):
            return build_error(ErrorCategory.NETWORK_ERROR, "无法连接 Anthropic 服务", provider=self.name, cause=error)

        if isinstance(error, anthropic.AnthropicError):
            return build_error(ErrorCategory.PROVIDER_ERROR, "Anthropic SDK 调用失败", provider=self.name, cause=error)

        return build_error(ErrorCategory.INTERNAL_ERROR, "Anthropic 适配层内部错误", provider=self.name, cause=error)
