# -*- coding: utf-8 -*-
"""
统一请求与 OpenAI Responses API 参数、响应之间的映射
创建日期：2026-11-16
修改日期：2026-12-31
"""
from typing import Any

from common_llm.core.errors import ErrorCategory, build_error
from common_llm.core.model_support import (
    ModelCallContext,
    build_model_response,
    build_unsupported_reasoning_error,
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
)

# Responses API 中由统一请求字段负责的参数名
RESPONSES_MAPPED_KEYS = (
    "model",
    "input",
    "instructions",
    "tools",
    "tool_choice",
    "text",
    "temperature",
    "max_output_tokens",
    "stream",
)
RESPONSES_REASONING_KEYS = ("reasoning",)
# 多段思考摘要合并为一段文本时使用的分隔符
SUMMARY_SEPARATOR = "\n\n"


def build_image_url(part: ImagePart) -> str:
    """
    url 原样返回，base64 转为 data URI
    """
    if part.url:
        return part.url

    return f"data:{part.mime_type};base64,{part.base64}"


def build_file_data(part: FilePart) -> str:
    """
    把 base64 文件内容转为带 mimeType 的 data URL
    """
    return f"data:{part.mime_type};base64,{part.base64}"


def validate_base64_filename(part: FilePart, provider: str) -> None:
    """
    校验 base64 文件的 filename，OpenAI 缺少 filename 时返回 400，因此在本地报 CONFIG_INVALID
    """
    if not part.filename:
        raise build_error(ErrorCategory.CONFIG_INVALID, f"provider {provider} 的 base64 文件必须提供非空 filename", provider=provider)


def build_input_file(part: FilePart, provider: str) -> dict[str, Any]:
    """
    把文件片段转为 input_file 条目，filename 只在 base64 来源时发送且必须非空
    """
    if part.url is not None:
        return {"type": "input_file", "file_url": part.url}

    if part.file_id is not None:
        return {"type": "input_file", "file_id": part.file_id}

    validate_base64_filename(part, provider)
    return {
        "type": "input_file",
        "file_data": build_file_data(part),
        "filename": part.filename,
    }


def build_user_content(message: Message, provider: str) -> list[dict[str, Any]]:
    """
    把 user 消息内容转为 input_text、input_image 与 input_file 片段
    """
    content: list[dict[str, Any]] = []
    for part in message.content:
        if isinstance(part, TextPart):
            content.append({"type": "input_text", "text": part.text})
        elif isinstance(part, ImagePart):
            content.append({"type": "input_image", "image_url": build_image_url(part), "detail": "auto"})
        elif isinstance(part, FilePart):
            content.append(build_input_file(part, provider))

    return content


def build_reasoning_item(part: ReasoningPart) -> dict[str, Any] | None:
    """
    把 reasoning 片段转为 reasoning 输入条目，缺少 id 时无法回传，返回 None
    """
    if part.id is None:
        return None

    summary: list[dict[str, Any]] = []
    if part.text is not None:
        summary.append({"type": "summary_text", "text": part.text})

    item: dict[str, Any] = {
        "type": "reasoning",
        "id": part.id,
        "summary": summary,
    }
    if part.signature is not None:
        item["encrypted_content"] = part.signature

    return item


def build_responses_reasoning(reasoning: Reasoning | None, provider: str) -> dict[str, Any] | None:
    """
    组装 reasoning 参数，budgetTokens 不支持，未设置任何思考参数时返回 None
    """
    if reasoning is None:
        return None

    if reasoning.budget_tokens is not None:
        raise build_unsupported_reasoning_error(provider, "reasoning.budgetTokens")

    reasoning_param: dict[str, Any] = {}
    if reasoning.effort is not None:
        reasoning_param["effort"] = reasoning.effort

    if reasoning.summary_mode or reasoning.include_content:
        reasoning_param["summary"] = reasoning.summary_mode or "auto"

    if not reasoning_param:
        return None

    return reasoning_param


def build_responses_input(messages: list[Message], provider: str) -> tuple[str | None, list[dict[str, Any]]]:
    """
    system 消息合并为 instructions，其余消息转为 input 条目
    """
    instructions: list[str] = []
    items: list[dict[str, Any]] = []
    for message in messages:
        if message.role == "system":
            for part in message.content:
                if isinstance(part, TextPart) and part.text != "":
                    instructions.append(part.text)

            continue

        if message.role == "user":
            items.append({"role": "user", "content": build_user_content(message, provider)})
            continue

        for part in message.content:
            if isinstance(part, ReasoningPart):
                reasoning_item = build_reasoning_item(part)
                if reasoning_item is not None:
                    items.append(reasoning_item)
            elif isinstance(part, TextPart) and message.role == "assistant":
                items.append({"role": "assistant", "content": part.text})
            elif isinstance(part, ToolCallPart):
                items.append({"type": "function_call", "call_id": part.id, "name": part.name, "arguments": part.arguments})
            elif isinstance(part, ToolResultPart):
                items.append({"type": "function_call_output", "call_id": part.tool_call_id, "output": part.content})

    if not instructions:
        return None, items

    # instructions 只接受字符串，全部 system text 片段按顺序用空行连接
    return "\n\n".join(instructions), items


def build_responses_params(context: ModelCallContext, provider: str) -> dict[str, Any]:
    """
    组装 responses.create 的参数，providerOptions 经 extra_body 透传
    """
    request = context.request
    instructions, input_items = build_responses_input(request.messages, provider)
    params: dict[str, Any] = {
        "model": context.model,
        "input": input_items,
        "timeout": context.timeout_seconds,
    }
    if instructions is not None:
        params["instructions"] = instructions

    if request.temperature is not None:
        params["temperature"] = request.temperature

    if request.max_output_tokens is not None:
        params["max_output_tokens"] = request.max_output_tokens

    if request.tools:
        tools: list[dict[str, Any]] = []
        for tool in request.tools:
            tool_param: dict[str, Any] = {
                "type": "function",
                "name": tool.name,
                "parameters": tool.parameters,
            }
            if tool.description is not None:
                tool_param["description"] = tool.description

            tools.append(tool_param)

        params["tools"] = tools

    if request.tool_choice is not None:
        if request.tool_choice.type == "tool":
            params["tool_choice"] = {"type": "function", "name": request.tool_choice.name}
        else:
            params["tool_choice"] = request.tool_choice.type

    reasoning_param = build_responses_reasoning(request.reasoning, provider)
    if reasoning_param is not None:
        params["reasoning"] = reasoning_param

    response_format = request.response_format
    if response_format is not None and response_format.type == "json_schema":
        format_param: dict[str, Any] = {
            "type": "json_schema",
            "name": response_format.name,
            "schema": response_format.json_schema,
        }
        if response_format.strict is not None:
            format_param["strict"] = response_format.strict

        params["text"] = {"format": format_param}
    elif response_format is not None:
        params["text"] = {"format": {"type": "text"}}

    if context.extra_body:
        params["extra_body"] = context.extra_body

    return params


def map_responses_usage(usage: dict[str, Any] | None) -> Usage:
    """
    映射 Responses usage
    """
    raw_usage = usage or {}
    input_details = read_mapping(raw_usage, "input_tokens_details")
    output_details = read_mapping(raw_usage, "output_tokens_details")
    return Usage(
        input_tokens=raw_usage.get("input_tokens"),
        output_tokens=raw_usage.get("output_tokens"),
        cached_input_tokens=input_details.get("cached_tokens"),
        reasoning_tokens=output_details.get("reasoning_tokens"),
        total_tokens=raw_usage.get("total_tokens"),
    )


def map_reasoning_item(output_item: dict[str, Any]) -> ReasoningPart:
    """
    把 reasoning 输出条目映射为 reasoning 片段，多段摘要以空行连接，没有摘要时 text 为 None
    """
    summary_texts: list[str] = []
    for summary in output_item.get("summary") or []:
        summary_texts.append(summary.get("text") or "")

    text: str | None = None
    if summary_texts:
        text = SUMMARY_SEPARATOR.join(summary_texts)

    return ReasoningPart(id=output_item.get("id"), text=text, signature=output_item.get("encrypted_content"))


def map_responses_response(
    provider: str,
    response: dict[str, Any],
    trace_id: str,
    request_id: str | None,
    include_raw: bool,
) -> ModelResponse:
    """
    把 Response 对象映射为 ModelResponse
    """
    content_parts: list[ResponseContentPart] = []
    has_tool_call = False
    for output_item in response.get("output") or []:
        item_type = output_item.get("type")
        if item_type == "message":
            for content in output_item.get("content") or []:
                if content.get("type") == "output_text":
                    content_parts.append(TextPart(text=content.get("text") or ""))
        elif item_type == "reasoning":
            content_parts.append(map_reasoning_item(output_item))
        elif item_type == "function_call":
            if output_item.get("status") not in (None, "completed") and response.get("status") == "completed":
                failure = build_error(ErrorCategory.PROVIDER_ERROR, "工具调用未完成", provider=provider, request_id=request_id)
                execution = failure.info.execution
                execution.dispatch = "sent"
                execution.vendor_finish_reason = response.get("status")
                execution.record_tier(response.get("service_tier"))
                if response.get("usage") is not None:
                    execution.usage = map_responses_usage(response["usage"])

                raise failure

            has_tool_call = True
            content_parts.append(
                ToolCallPart(
                    id=output_item["call_id"] if isinstance(output_item.get("call_id"), str) else "",
                    name=output_item["name"] if isinstance(output_item.get("name"), str) else "",
                    arguments=output_item["arguments"] if isinstance(output_item.get("arguments"), str) else "",
                )
            )

    status = response.get("status")
    incomplete_reason = read_mapping(response, "incomplete_details").get("reason")
    vendor_finish_reason = status
    finish_reason: FinishReason = "other"
    if has_tool_call and status == "completed" and not incomplete_reason and not response.get("error"):
        finish_reason = "tool_calls"
    elif status == "completed":
        finish_reason = "stop"
    elif status == "incomplete":
        vendor_finish_reason = incomplete_reason
        if incomplete_reason == "max_output_tokens":
            finish_reason = "length"
        elif incomplete_reason == "content_filter":
            finish_reason = "content_filter"

    raw_response: dict[str, Any] | None = None
    if include_raw:
        raw_response = response

    return build_model_response(
        provider=provider,
        model=response.get("model"),
        response_id=response.get("id"),
        content_parts=content_parts,
        finish_reason=finish_reason,
        vendor_finish_reason=vendor_finish_reason,
        usage=map_responses_usage(response.get("usage")),
        trace_id=trace_id,
        request_id=request_id,
        effective_tier=response.get("service_tier"),
        raw_response=raw_response,
    )
