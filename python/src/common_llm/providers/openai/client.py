# -*- coding: utf-8 -*-
"""
基于官方 openai SDK 的 OpenAI 适配器，支持 Responses 与 Chat Completions 两种协议
创建日期：2026-11-16
修改日期：2026-12-31
"""
from collections.abc import AsyncGenerator
from typing import Any

import httpx2
import openai
from openai import AsyncOpenAI

from common_llm.core.errors import CommonLlmError, ErrorCategory, build_error, classify_http_status, is_quota_error
from common_llm.core.ids import IdFactory
from common_llm.core.model_client import BaseModelClient
from common_llm.core.model_support import (
    ModelCallContext,
    ModelEventSequencer,
    build_model_response,
    dump_sdk_object,
    parse_tool_arguments,
    read_error_body,
    read_mapping,
)
from common_llm.core.recovery import retry_after
from common_llm.core.settings import ProviderSettings
from common_llm.core.types import (
    FEATURE_FILE_INPUT,
    FEATURE_REASONING,
    FEATURE_STREAMING,
    FEATURE_STRUCTURED_OUTPUT,
    FEATURE_TOOL_CALLS,
    FEATURE_VISION,
    ModelEvent,
    ModelResponse,
    ReasoningPart,
    ResponseContentPart,
    TextPart,
    ToolCallPart,
    is_blank_tool_field,
)
from common_llm.providers.openai.chat_mapping import (
    CHAT_MAPPED_KEYS,
    CHAT_REASONING_KEYS,
    build_chat_params,
    map_chat_completion,
    map_chat_finish,
    map_chat_usage,
)
from common_llm.providers.openai.responses_mapping import (
    RESPONSES_MAPPED_KEYS,
    RESPONSES_REASONING_KEYS,
    SUMMARY_SEPARATOR,
    build_responses_params,
    map_responses_response,
    map_responses_usage,
)


def _matches_json(left: Any, right: Any) -> bool:
    # JSON 布尔值与数字代表不同的工具参数，不能沿用 Python 对两者的相等判断。
    if isinstance(left, bool) or isinstance(right, bool):
        return left is right

    if isinstance(left, dict) and isinstance(right, dict):
        if left.keys() != right.keys():
            return False

        for key, value in left.items():
            if not _matches_json(value, right[key]):
                return False

        return True

    if isinstance(left, list) and isinstance(right, list):
        if len(left) != len(right):
            return False

        for index, value in enumerate(left):
            if not _matches_json(value, right[index]):
                return False

        return True

    return bool(left == right)


def read_request_id(source: Any) -> str | None:
    """
    读取 SDK 响应对象上的 x-request-id
    """
    request_id = getattr(source, "_request_id", None)
    if isinstance(request_id, str):
        return request_id

    return None


def read_stream_request_id(stream: Any) -> str | None:
    """
    读取流式响应头中的 x-request-id
    """
    response = getattr(stream, "response", None)
    if response is None:
        return None

    value = response.headers.get("x-request-id")
    if isinstance(value, str):
        return value

    return None


def validate_chat_counts(fields: Any, *names: str) -> None:
    if fields is None:
        return

    if not isinstance(fields, dict):
        raise openai.OpenAIError("模型用量必须为对象")

    for name in names:
        value = fields.get(name)
        if value is not None and (type(value) not in (int, float) or not 0 <= value <= 9007199254740991 or int(value) != value):
            raise openai.OpenAIError("模型用量必须为非负整数")


def validate_chat_header(payload: Any) -> None:
    if not isinstance(payload, dict):
        raise openai.OpenAIError("模型响应必须为对象")

    for key in ("id", "model"):
        if payload.get(key) is not None and not isinstance(payload[key], str):
            raise openai.OpenAIError("响应标识或模型类型无效")

    choices = payload.get("choices")
    if choices is not None and (not isinstance(choices, list) or None in choices):
        raise openai.OpenAIError("模型候选列表无效")

    usage = payload.get("usage")
    validate_chat_counts(usage, "prompt_tokens", "completion_tokens", "total_tokens")
    if usage is not None:
        validate_chat_counts(usage.get("prompt_tokens_details"), "cached_tokens")
        validate_chat_counts(usage.get("completion_tokens_details"), "reasoning_tokens")


def validate_chat_choice(choice: Any) -> None:
    if not isinstance(choice, dict):
        raise openai.OpenAIError("模型候选必须为对象")

    index = choice.get("index")
    if index is not None and (type(index) not in (int, float) or not 0 <= index <= 2147483647 or int(index) != index):
        raise openai.OpenAIError("候选序号无效")

    if choice.get("finish_reason") is not None and not isinstance(choice["finish_reason"], str):
        raise openai.OpenAIError("结束原因类型无效")

    for key in ("message", "delta"):
        message = choice.get(key)
        if message is None:
            continue

        if not isinstance(message, dict):
            raise openai.OpenAIError("候选内容必须为对象")

        for field in ("content", "reasoning_content"):
            if message.get(field) is not None and not isinstance(message[field], str):
                raise openai.OpenAIError("候选文本类型无效")


def validate_chat_tools(message: Any, is_delta: bool) -> None:
    if not isinstance(message, dict) or message.get("tool_calls") is None:
        return

    tools = message["tool_calls"]
    if not isinstance(tools, list):
        raise openai.OpenAIError("工具调用列表无效")

    for tool in tools:
        if not isinstance(tool, dict):
            raise openai.OpenAIError("工具调用必须为对象")

        index = tool.get("index")
        if is_delta and index is not None and (type(index) not in (int, float) or not 0 <= index <= 2147483647 or int(index) != index):
            raise openai.OpenAIError("工具调用序号无效")

        function = tool.get("function")
        if function is not None and not isinstance(function, dict):
            raise openai.OpenAIError("工具调用函数无效")

        for value in (tool.get("id"), (function or {}).get("name"), (function or {}).get("arguments")):
            if value is not None and not isinstance(value, str):
                raise openai.OpenAIError("工具调用标识、名称或参数类型无效")


async def _prevent_quota_retry(response: httpx2.Response) -> None:
    """
    在 SDK 决定是否重试前读取错误体，保留原始响应供异常映射使用
    """
    if response.status_code not in (402, 429):
        return

    delay = retry_after(response.headers.get("retry-after"))
    if delay is not None:
        response.headers["retry-after"] = str(delay)
        if delay > 60:
            response.headers["x-should-retry"] = "false"

    await response.aread()
    try:
        body = read_error_body(response.json())
    except ValueError:
        return

    if is_quota_error(response.status_code, body):
        response.headers["x-should-retry"] = "false"


class OpenAiBaseClient(BaseModelClient):
    """
    OpenAI 两种协议共用的 SDK 客户端创建与错误映射
    """

    def __init__(self, settings: ProviderSettings, trace_id_factory: IdFactory | None = None) -> None:
        super().__init__(settings, trace_id_factory)
        client_options: dict[str, Any] = {
            "api_key": settings.api_key,
            "timeout": openai.Timeout(settings.timeout_seconds, connect=settings.connect_timeout_seconds),
            "max_retries": settings.max_retries,
            "http_client": openai.DefaultAsyncHttpx2Client(event_hooks={"response": [_prevent_quota_retry]}),
        }
        if settings.base_url:
            client_options["base_url"] = settings.base_url

        self._client = AsyncOpenAI(**client_options)

    def native_client(self) -> AsyncOpenAI:
        return self._client

    async def close_native_client(self) -> None:
        await self._client.close()

    def map_exception(self, error: Exception) -> CommonLlmError:
        if isinstance(error, openai.APIStatusError):
            body = read_error_body(error.body)
            code = body.get("code")
            vendor_code = code or body.get("type")
            category, retriable = classify_http_status(error.status_code, is_quota_error(error.status_code, body), False)
            return build_error(
                category,
                f"OpenAI 返回 HTTP {error.status_code}：{body.get('message') or error.message}",
                provider=self.name,
                retriable=retriable,
                request_id=error.request_id,
                vendor_code=str(vendor_code) if vendor_code is not None else None,
                status_code=error.status_code,
                retry_header=error.response.headers.get("retry-after"),
                cause=error,
            )

        if isinstance(error, openai.APITimeoutError):
            return build_error(ErrorCategory.TIMEOUT, "OpenAI 请求超时", provider=self.name, cause=error)

        if isinstance(error, openai.APIConnectionError):
            return build_error(ErrorCategory.NETWORK_ERROR, "无法连接 OpenAI 服务", provider=self.name, cause=error)

        if isinstance(error, openai.OpenAIError):
            return build_error(ErrorCategory.PROVIDER_ERROR, "OpenAI SDK 调用失败", provider=self.name, cause=error)

        return build_error(ErrorCategory.INTERNAL_ERROR, "OpenAI 适配层内部错误", provider=self.name, cause=error)


class OpenAiResponsesClient(OpenAiBaseClient):
    """
    api=responses 时使用 responses.create
    """

    mapped_option_keys = RESPONSES_MAPPED_KEYS
    reasoning_option_keys = RESPONSES_REASONING_KEYS
    features = (FEATURE_STREAMING, FEATURE_TOOL_CALLS, FEATURE_STRUCTURED_OUTPUT, FEATURE_VISION, FEATURE_REASONING, FEATURE_FILE_INPUT)

    async def invoke_generate(self, context: ModelCallContext) -> ModelResponse:
        create_response: Any = self._client.responses.create
        response = await create_response(**build_responses_params(context, self.name))
        include_raw = context.request.include_raw_response is True
        return map_responses_response(self.name, dump_sdk_object(response), context.trace_id, read_request_id(response), include_raw)

    async def invoke_stream(self, context: ModelCallContext, sequencer: ModelEventSequencer) -> AsyncGenerator[ModelEvent, None]:
        create_response: Any = self._client.responses.create
        params = build_responses_params(context, self.name)
        params["stream"] = True
        stream = await create_response(**params)
        request_id = read_stream_request_id(stream)
        sequencer.request_id = request_id
        include_raw = context.request.include_raw_response is True
        tool_indexes: dict[str, int] = {}
        pending: dict[str, tuple[str, str, str]] = {}
        snapshots: dict[str, str] = {}
        closed: dict[str, dict[str, Any]] = {}
        positions: dict[str, int] = {}
        invalid = build_error(ErrorCategory.PROVIDER_ERROR, "工具参数增量与终态不一致", provider=self.name, request_id=request_id)
        summary_indexes: set[tuple[str, int]] = set()
        terminal: ModelResponse | None = None
        try:
            async for raw_event in stream:
                if terminal is not None:
                    invalid.info.message = "终态之后仍有响应事件"
                    raise invalid

                event = dump_sdk_object(raw_event)
                event_type = event.get("type")
                if event_type in ("response.output_item.added", "response.output_item.done", "response.function_call_arguments.delta", "response.function_call_arguments.done"):
                    item = read_mapping(event, "item")
                    identity = item.get("id") or event.get("item_id")
                    position = event.get("output_index")
                    if position is not None and isinstance(identity, str) and (not item or item.get("type") == "function_call"):
                        if type(position) is not int or position < 0 or positions.setdefault(identity, position) != position:
                            positions[identity] = -1

                if event_type == "response.created":
                    response = read_mapping(event, "response")
                    yield sequencer.started(response.get("model"), response.get("id"))
                elif event_type == "response.output_text.delta":
                    text_event = sequencer.text(event.get("delta"))
                    if text_event is not None:
                        yield text_event
                elif event_type == "response.reasoning_summary_text.delta":
                    reasoning_event = sequencer.reasoning(self.build_summary_delta(event, summary_indexes))
                    if reasoning_event is not None:
                        yield reasoning_event
                elif event_type == "response.output_item.added" and read_mapping(event, "item").get("type") == "function_call":
                    item = read_mapping(event, "item")
                    tool_index = len(tool_indexes)
                    identity = item.get("id")
                    if not isinstance(identity, str) or not identity or identity in pending or len(pending) >= 1024:
                        raise invalid

                    tool_indexes[identity] = tool_index
                    pending[identity] = (item.get("call_id") or "", item.get("name") or "", item.get("arguments") or "")
                    delta_event = sequencer.tool_delta(tool_index, item.get("call_id"), item.get("name"), item.get("arguments") or "")
                    if delta_event is not None:
                        yield delta_event
                elif event_type == "response.function_call_arguments.delta":
                    identity = str(event.get("item_id"))
                    if identity not in pending or identity in snapshots or identity in closed:
                        raise invalid

                    call_id, name, arguments = pending[identity]
                    arguments += event.get("delta") or ""
                    if len(arguments) > 1048576:
                        raise invalid

                    pending[identity] = (call_id, name, arguments)
                    tool_index = tool_indexes[identity]
                    delta_event = sequencer.tool_delta(tool_index, None, None, event.get("delta"))
                    if delta_event is not None:
                        yield delta_event
                elif event_type in ("response.function_call_arguments.done", "response.output_item.done"):
                    item = read_mapping(event, "item")
                    if event_type == "response.output_item.done" and item.get("type") != "function_call":
                        continue

                    identity = item.get("id") or event.get("item_id")
                    snapshot = item.get("arguments") if item else event.get("arguments")
                    if not isinstance(identity, str) or not identity or not isinstance(snapshot, str) or not snapshot or len(snapshot) > 1048576:
                        raise invalid

                    if item:
                        if identity in closed or len(closed) >= 1024:
                            raise invalid

                        closed[identity] = item
                    else:
                        if identity in snapshots or len(snapshots) >= 1024:
                            raise invalid

                        snapshots[identity] = snapshot
                elif event_type in ("response.completed", "response.incomplete"):
                    final = read_mapping(event, "response")
                    execution = invalid.info.execution
                    execution.dispatch = "sent"
                    execution.vendor_finish_reason = final.get("status")
                    execution.record_tier(final.get("service_tier"))
                    if final.get("usage") is not None:
                        execution.usage = map_responses_usage(final["usage"])

                    if event_type != "response." + str(final.get("status")):
                        raise invalid

                    if event_type == "response.completed" and (pending or snapshots or closed):
                        seen: set[str] = set()
                        for position, row in enumerate(final.get("output") or []):
                            if row.get("type") != "function_call":
                                continue

                            identity = str(row.get("id"))
                            if identity in seen or positions.get(identity, position) != position:
                                raise invalid

                            seen.add(identity)
                            done = closed.pop(identity, {})
                            if done and (done.get("call_id") != row.get("call_id") or done.get("name") != row.get("name") or done.get("status") not in (None, "completed")):
                                raise invalid

                            call_id, name, delta = pending.pop(identity, ("", "", ""))
                            if (call_id and call_id != row.get("call_id")) or (name and name != row.get("name")):
                                raise invalid

                            try:
                                actual = parse_tool_arguments(row.get("arguments") or "")
                                for sample in (delta, snapshots.pop(identity, None), done.get("arguments")):
                                    if sample is not None and sample != "" and not _matches_json(parse_tool_arguments(sample), actual):
                                        raise invalid
                            except (ValueError, TypeError, RecursionError) as error:
                                raise invalid from error

                        if pending or snapshots or closed:
                            raise invalid

                    mapped = map_responses_response(self.name, final, context.trace_id, request_id, include_raw)
                    if final.get("usage") is not None:
                        yield sequencer.usage(mapped.usage)

                    terminal = mapped
                elif event_type in ("response.failed", "error"):
                    failed = read_mapping(event, "response")
                    if failed.get("usage") is not None:
                        sequencer.execution.usage = map_responses_usage(failed.get("usage"))

                    failure = self.build_stream_error(event, request_id)
                    failure.info.execution.dispatch = "sent"
                    failure.info.execution.failure_confirmed = True
                    failure.info.execution.vendor_finish_reason = failed.get("status")
                    failure.info.execution.record_tier(failed.get("service_tier"))
                    raise failure

            if terminal is not None:
                yield sequencer.completed(terminal)
        finally:
            await stream.close()

    def build_summary_delta(self, event: dict[str, Any], summary_indexes: set[tuple[str, int]]) -> str:
        """
        获取思考摘要增量，同一条目第二段及以后摘要的首个增量前加空行，与非流式的合并文本一致
        """
        delta = event.get("delta") or ""
        summary_key = (str(event.get("item_id")), int(event.get("summary_index") or 0))
        if summary_key in summary_indexes:
            return delta

        summary_indexes.add(summary_key)
        if summary_key[1] >= 1:
            return SUMMARY_SEPARATOR + delta

        return delta

    def build_stream_error(self, event: dict[str, Any], request_id: str | None) -> CommonLlmError:
        """
        按厂商错误码区分额度耗尽与普通流式失败
        """
        error_body = read_mapping(read_mapping(event, "response"), "error") or read_mapping(event, "error") or event
        code = error_body.get("code") or error_body.get("type")
        return build_error(
            ErrorCategory.QUOTA_EXCEEDED if is_quota_error(200, error_body) else ErrorCategory.PROVIDER_ERROR,
            f"OpenAI 流式响应失败：{error_body.get('message') or code}",
            provider=self.name,
            request_id=request_id,
            vendor_code=str(code) if code is not None else None,
        )


class OpenAiChatClient(OpenAiBaseClient):
    """
    api=chat_completions 时使用 chat.completions.create，适用于只支持该协议的兼容端点
    """

    mapped_option_keys = CHAT_MAPPED_KEYS
    reasoning_option_keys = CHAT_REASONING_KEYS
    features = (FEATURE_STREAMING, FEATURE_TOOL_CALLS, FEATURE_STRUCTURED_OUTPUT, FEATURE_VISION, FEATURE_REASONING, FEATURE_FILE_INPUT)

    async def invoke_generate(self, context: ModelCallContext) -> ModelResponse:
        create_completion: Any = self._client.chat.completions.with_raw_response.create
        raw = await create_completion(**build_chat_params(context, self.name, False))
        payload = raw.http_response.json()
        validate_chat_header(payload)
        choices = payload.get("choices")
        if not isinstance(choices, list) or not choices:
            raise openai.OpenAIError("模型响应缺少候选")

        validate_chat_choice(choices[0])
        validate_chat_tools(choices[0].get("message"), False)

        completion = raw.parse()
        include_raw = context.request.include_raw_response is True
        return map_chat_completion(self.name, dump_sdk_object(completion), context.trace_id, read_request_id(completion), include_raw)

    async def invoke_stream(self, context: ModelCallContext, sequencer: ModelEventSequencer) -> AsyncGenerator[ModelEvent, None]:
        create_completion: Any = self._client.chat.completions.with_raw_response.create
        raw = await create_completion(**build_chat_params(context, self.name, True))
        # 保留原始 JSON 类型，在发出开始事件后校验增量，避免 SDK 把布尔索引转换为整数。
        stream = raw.parse(to=openai.AsyncStream[object])
        request_id = read_stream_request_id(stream)
        sequencer.request_id = request_id
        model: str | None = None
        response_id: str | None = None
        is_started = False
        text_parts: list[str] = []
        reasoning_texts: list[str] = []
        assigned_ids: set[str] = set()
        tool_calls: dict[int, dict[str, str]] = {}
        tool_ordinals: dict[int, int] = {}
        finish_reason: str | None = None
        actual_tier = None
        raw_usage: dict[str, Any] | None = None
        try:
            async for raw_chunk in stream:
                chunk = dump_sdk_object(raw_chunk)
                actual_tier = chunk.get("service_tier") or actual_tier
                validate_chat_header(chunk)
                if not is_started:
                    is_started = True
                    model = chunk.get("model")
                    response_id = chunk.get("id")
                    yield sequencer.started(model, response_id)

                if chunk.get("usage") is not None:
                    raw_usage = chunk["usage"]
                    sequencer.execution.usage = map_chat_usage(raw_usage)

                choices = chunk.get("choices") or []
                indexes: set[int] = set()
                for choice in choices:
                    validate_chat_choice(choice)
                    index = choice.get("index") or 0
                    if index in indexes:
                        raise openai.OpenAIError("模型候选序号重复")

                    indexes.add(index)

                for choice in choices:
                    if choice.get("index") not in (None, 0):
                        continue

                    delta = read_mapping(choice, "delta")
                    if finish_reason:
                        if (choice.get("finish_reason") or "").strip():
                            raise build_error(ErrorCategory.PROVIDER_ERROR, "模型候选重复结束", provider=self.name, request_id=request_id)

                        for value in delta.values():
                            if value is not None and value != "":
                                raise build_error(ErrorCategory.PROVIDER_ERROR, "模型候选结束后仍有响应", provider=self.name, request_id=request_id)

                        continue

                    reasoning_content = delta.get("reasoning_content")
                    if reasoning_content:
                        reasoning_texts.append(reasoning_content)
                        reasoning_event = sequencer.reasoning(reasoning_content)
                        if reasoning_event is not None:
                            yield reasoning_event

                    content = delta.get("content")
                    if content:
                        text_parts.append(content)
                        text_event = sequencer.text(content)
                        if text_event is not None:
                            yield text_event

                    validate_chat_tools(delta, True)
                    for tool_delta in delta.get("tool_calls") or []:
                        tool_index = int(tool_delta.get("index") or 0)
                        function = read_mapping(tool_delta, "function")
                        arguments_delta = function.get("arguments") or ""
                        if tool_index not in tool_calls:
                            tool_ordinals[tool_index] = len(tool_calls)
                            tool_calls[tool_index] = {
                                "id": "",
                                "name": "",
                                "arguments": "",
                            }

                        call = tool_calls[tool_index]
                        was_ready = bool(call["id"] and call["name"])
                        call_id = tool_delta.get("id")
                        name = function.get("name")
                        if (call_id is not None and not isinstance(call_id, str)) or (name is not None and not isinstance(name, str)):
                            raise build_error(ErrorCategory.PROVIDER_ERROR, "工具调用标识或名称类型无效", provider=self.name, request_id=request_id)

                        if (call_id and call["id"] and call["id"] != call_id) or (name and call["name"] and call["name"] != name):
                            raise build_error(ErrorCategory.PROVIDER_ERROR, "同一工具调用的标识或名称冲突", provider=self.name, request_id=request_id)

                        call["id"] = call_id or call["id"]
                        call["name"] = name or call["name"]
                        call["arguments"] += arguments_delta
                        if not call["id"] or not call["name"]:
                            continue

                        if was_ready:
                            delta_event = sequencer.tool_delta(tool_ordinals[tool_index], None, None, arguments_delta)
                        else:
                            if is_blank_tool_field(call["id"]) or is_blank_tool_field(call["name"]) or call["id"] in assigned_ids:
                                raise build_error(ErrorCategory.PROVIDER_ERROR, "工具调用标识重复或标识、名称为空", provider=self.name, request_id=request_id)

                            assigned_ids.add(call["id"])
                            delta_event = sequencer.tool_delta(tool_ordinals[tool_index], call["id"], call["name"], call["arguments"])

                        if delta_event is not None:
                            yield delta_event

                    if (choice.get("finish_reason") or "").strip():
                        finish_reason = choice["finish_reason"]
        finally:
            await stream.close()

        if not finish_reason or not finish_reason.strip():
            raise build_error(ErrorCategory.PROVIDER_ERROR, "Chat Completions 流缺少结束原因", provider=self.name, request_id=request_id, retriable=True)

        content_parts: list[ResponseContentPart] = []
        full_reasoning = "".join(reasoning_texts)
        if full_reasoning:
            content_parts.append(ReasoningPart(text=full_reasoning))

        full_text = "".join(text_parts)
        if full_text:
            content_parts.append(TextPart(text=full_text))

        for tool_call in tool_calls.values():
            if not tool_call["id"] or not tool_call["name"]:
                raise build_error(ErrorCategory.PROVIDER_ERROR, "工具调用缺少标识或名称", provider=self.name, request_id=request_id, retriable=True)

            content_parts.append(ToolCallPart(id=tool_call["id"], name=tool_call["name"], arguments=tool_call["arguments"]))

        usage = map_chat_usage(raw_usage)
        if raw_usage is not None:
            yield sequencer.usage(usage)

        response = build_model_response(
            provider=self.name,
            model=model,
            response_id=response_id,
            content_parts=content_parts,
            finish_reason=map_chat_finish(finish_reason),
            vendor_finish_reason=finish_reason,
            usage=usage,
            trace_id=context.trace_id,
            request_id=request_id,
            effective_tier=actual_tier,
            raw_response=None,
        )
        yield sequencer.completed(response)


def create_openai_client(settings: ProviderSettings, trace_id_factory: IdFactory | None = None) -> OpenAiBaseClient:
    """
    按 api 字段创建对应协议的客户端
    """
    if settings.api == "chat_completions":
        return OpenAiChatClient(settings, trace_id_factory)

    return OpenAiResponsesClient(settings, trace_id_factory)


__all__ = [
    "OpenAiBaseClient",
    "OpenAiChatClient",
    "OpenAiResponsesClient",
    "create_openai_client",
    "map_responses_usage",
]
