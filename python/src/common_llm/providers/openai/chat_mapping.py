# -*- coding: utf-8 -*-
"""
统一请求与 OpenAI Chat Completions 参数、响应之间的映射
创建日期：2026-11-16
修改日期：2026-12-31
"""
from typing import Any

from common_llm.core.errors import ErrorCategory, build_error
from common_llm.core.model_support import (
    ModelCallContext,
    build_model_response,
    build_unsupported_file_error,
    build_unsupported_reasoning_error,
    collect_text,
    read_mapping,
)
from common_llm.core.types import (
    FilePart,
    FinishReason,
    ImagePart,
    Message,
    ModelResponse,
    Reasoning,
    ReasoningPart,
    ResponseContentPart,
    TextPart,
    ToolCallPart,
    ToolResultPart,
    Usage,
    is_blank_tool_field,
)
from common_llm.providers.openai.responses_mapping import build_file_data, build_image_url, validate_base64_filename

# Chat Completions 中由统一请求字段负责的参数名
CHAT_MAPPED_KEYS = (
    "model",
    "messages",
    "tools",
    "tool_choice",
    "response_format",
    "temperature",
    "max_completion_tokens",
    "stream",
    "stream_options",
)
CHAT_REASONING_KEYS = ("reasoning_effort",)


def build_chat_file(part: FilePart, provider: str) -> dict[str, Any]:
    """
    把文件片段转为 file 内容片段，只接受 application/pdf 的 base64 与 fileId 来源，base64 必须带非空 filename
    """
    if part.url is not None:
        raise build_unsupported_file_error(provider, "文件的 url 来源")

    if part.mime_type != "application/pdf":
        raise build_unsupported_file_error(provider, f"mimeType 为 {part.mime_type} 的文件")

    if part.file_id is not None:
        return {"type": "file", "file": {"file_id": part.file_id}}

    validate_base64_filename(part, provider)
    file_param: dict[str, Any] = {
        "file_data": build_file_data(part),
        "filename": part.filename,
    }
    return {"type": "file", "file": file_param}


def build_chat_messages(messages: list[Message], provider: str) -> list[dict[str, Any]]:
    """
    转为 Chat Completions messages，system 保留为 system 角色
    """
    chat_messages: list[dict[str, Any]] = []
    for message in messages:
        if message.role == "system":
            system_text = collect_text(message.content)
            # 没有非空文本的 system 消息不发送
            if system_text != "":
                chat_messages.append({"role": "system", "content": system_text})

            continue

        if message.role == "user":
            content: list[dict[str, Any]] = []
            for part in message.content:
                if isinstance(part, TextPart):
                    content.append({"type": "text", "text": part.text})
                elif isinstance(part, ImagePart):
                    content.append({"type": "image_url", "image_url": {"url": build_image_url(part)}})
                elif isinstance(part, FilePart):
                    content.append(build_chat_file(part, provider))

            chat_messages.append({"role": "user", "content": content})
            continue

        if message.role == "assistant":
            chat_messages.append(build_assistant_message(message))
            continue

        for part in message.content:
            if isinstance(part, ToolResultPart):
                chat_messages.append({"role": "tool", "tool_call_id": part.tool_call_id, "content": part.content})

    return chat_messages


def build_assistant_message(message: Message) -> dict[str, Any]:
    """
    assistant 消息的文本、思考内容与工具调用合并为一条，text 为 None 的 reasoning 片段跳过
    """
    tool_calls: list[dict[str, Any]] = []
    reasoning_texts: list[str] = []
    for part in message.content:
        if isinstance(part, ToolCallPart):
            tool_calls.append({"id": part.id, "type": "function", "function": {"name": part.name, "arguments": part.arguments}})
        elif isinstance(part, ReasoningPart) and part.text is not None:
            reasoning_texts.append(part.text)

    text = collect_text(message.content)
    assistant_message: dict[str, Any] = {
        "role": "assistant",
        "content": text or None,
    }
    if reasoning_texts:
        assistant_message["reasoning_content"] = "".join(reasoning_texts)

    if tool_calls:
        assistant_message["tool_calls"] = tool_calls

    return assistant_message


def build_chat_reasoning_effort(reasoning: Reasoning | None, provider: str) -> str | None:
    """
    获取 reasoning_effort 参数，budgetTokens 与 includeContent 为 true 时不支持
    """
    if reasoning is None:
        return None

    if reasoning.budget_tokens is not None:
        raise build_unsupported_reasoning_error(provider, "reasoning.budgetTokens")

    if reasoning.include_content is True:
        raise build_unsupported_reasoning_error(provider, "reasoning.includeContent")

    return reasoning.effort


def build_chat_params(context: ModelCallContext, provider: str, is_stream: bool) -> dict[str, Any]:
    """
    组装 chat.completions.create 的参数，流式请求附带 include_usage
    """
    request = context.request
    params: dict[str, Any] = {
        "model": context.model,
        "messages": build_chat_messages(request.messages, provider),
        "timeout": context.timeout_seconds,
    }
    if is_stream:
        params["stream"] = True
        params["stream_options"] = {"include_usage": True}

    if request.temperature is not None:
        params["temperature"] = request.temperature

    if request.max_output_tokens is not None:
        params["max_completion_tokens"] = request.max_output_tokens

    reasoning_effort = build_chat_reasoning_effort(request.reasoning, provider)
    if reasoning_effort is not None:
        params["reasoning_effort"] = reasoning_effort

    if request.tools:
        tools: list[dict[str, Any]] = []
        for tool in request.tools:
            function: dict[str, Any] = {
                "name": tool.name,
                "parameters": tool.parameters,
            }
            if tool.description is not None:
                function["description"] = tool.description

            tools.append({"type": "function", "function": function})

        params["tools"] = tools

    if request.tool_choice is not None:
        if request.tool_choice.type == "tool":
            params["tool_choice"] = {"type": "function", "function": {"name": request.tool_choice.name}}
        else:
            params["tool_choice"] = request.tool_choice.type

    response_format = request.response_format
    if response_format is not None and response_format.type == "json_schema":
        json_schema: dict[str, Any] = {
            "name": response_format.name,
            "schema": response_format.json_schema,
        }
        if response_format.strict is not None:
            json_schema["strict"] = response_format.strict

        params["response_format"] = {"type": "json_schema", "json_schema": json_schema}
    elif response_format is not None:
        params["response_format"] = {"type": "text"}

    if context.extra_body:
        params["extra_body"] = context.extra_body

    return params


def map_chat_finish(finish_reason: str | None) -> FinishReason:
    """
    映射 Chat Completions finish_reason
    """
    if finish_reason == "stop":
        return "stop"

    if finish_reason == "length":
        return "length"

    if finish_reason in ("tool_calls", "function_call"):
        return "tool_calls"

    if finish_reason == "content_filter":
        return "content_filter"

    return "other"


def map_chat_usage(usage: dict[str, Any] | None) -> Usage:
    """
    映射 Chat Completions usage
    """
    raw_usage = usage or {}
    prompt_details = read_mapping(raw_usage, "prompt_tokens_details")
    completion_details = read_mapping(raw_usage, "completion_tokens_details")
    return Usage(
        input_tokens=raw_usage.get("prompt_tokens"),
        output_tokens=raw_usage.get("completion_tokens"),
        cached_input_tokens=prompt_details.get("cached_tokens"),
        reasoning_tokens=completion_details.get("reasoning_tokens"),
        total_tokens=raw_usage.get("total_tokens"),
    )


def map_chat_completion(
    provider: str,
    completion: dict[str, Any],
    trace_id: str,
    request_id: str | None,
    include_raw: bool,
) -> ModelResponse:
    """
    把 ChatCompletion 映射为 ModelResponse，只取第一个 choice
    """
    choices = completion.get("choices") or []
    if not choices:
        raise build_error(ErrorCategory.PROVIDER_ERROR, "Chat Completions 响应没有 choices", provider=provider, request_id=request_id)

    choice = choices[0]

    message = read_mapping(choice, "message")
    content_parts: list[ResponseContentPart] = []
    # 兼容端点返回的 reasoning_content 放在文本与工具调用之前
    if message.get("reasoning_content"):
        content_parts.append(ReasoningPart(text=str(message["reasoning_content"])))

    if message.get("content"):
        content_parts.append(TextPart(text=str(message["content"])))

    assigned_ids: set[str] = set()
    for tool_call in message.get("tool_calls") or []:
        function = read_mapping(tool_call, "function")
        call_id = tool_call.get("id")
        name = function.get("name")
        if not isinstance(call_id, str) or is_blank_tool_field(call_id) or not isinstance(name, str) or is_blank_tool_field(name) or call_id in assigned_ids:
            raise build_error(ErrorCategory.PROVIDER_ERROR, "工具调用标识重复或标识、名称为空", provider=provider, request_id=request_id)

        assigned_ids.add(call_id)
        content_parts.append(ToolCallPart(id=call_id, name=name, arguments=function.get("arguments") or ""))

    finish_reason = choice.get("finish_reason")
    raw_response: dict[str, Any] | None = None
    if include_raw:
        raw_response = completion

    return build_model_response(
        provider=provider,
        model=completion.get("model"),
        response_id=completion.get("id"),
        content_parts=content_parts,
        finish_reason=map_chat_finish(finish_reason),
        vendor_finish_reason=finish_reason,
        usage=map_chat_usage(completion.get("usage")),
        trace_id=trace_id,
        request_id=request_id,
        effective_tier=completion.get("service_tier"),
        raw_response=raw_response,
    )
