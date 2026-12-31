# -*- coding: utf-8 -*-
"""
模型适配层共用的请求校验、原生参数合并、响应组装与流式事件编号工具
创建日期：2026-11-16
修改日期：2026-12-31
"""
import json
import math
from collections.abc import Iterable, Mapping
from dataclasses import dataclass
from typing import Any

from common_llm.core.errors import CommonLlmError, ErrorCategory, ErrorInfo, ExecutionInfo, build_error
from common_llm.core.redaction import redact_text
from common_llm.core.types import (
    CacheControl,
    FilePart,
    FinishReason,
    ImagePart,
    ModelCompletedEvent,
    ModelErrorEvent,
    ModelReasoningDeltaEvent,
    ModelRequest,
    ModelResponse,
    ModelStartedEvent,
    ModelTextDeltaEvent,
    ModelToolCallDeltaEvent,
    ModelUsageEvent,
    Reasoning,
    ReasoningPart,
    ResponseContentPart,
    TextPart,
    ToolCall,
    ToolCallPart,
    ToolResultPart,
    Usage,
    is_blank_tool_field,
)


@dataclass
class ModelCallContext:
    """
    单次模型调用在适配层内部使用的已校验参数
    """

    request: ModelRequest
    model: str
    trace_id: str
    timeout_seconds: float
    extra_body: dict[str, Any]


def compact_json(value: Any) -> str:
    """
    序列化为紧凑 JSON 字符串，保留非 ASCII 字符
    """
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"))


def collect_text(parts: Iterable[TextPart | Any]) -> str:
    """
    按顺序拼接全部文本片段
    """
    texts: list[str] = []
    for part in parts:
        if isinstance(part, TextPart):
            texts.append(part.text)

    return "".join(texts)


def validate_model_request(request: ModelRequest, provider: str) -> None:
    """
    校验请求结构，不合法时抛出 CONFIG_INVALID
    """
    if request.provider != provider:
        raise build_error(ErrorCategory.CONFIG_INVALID, f"请求的 provider {request.provider} 与客户端 {provider} 不一致", provider=provider)

    if not request.messages:
        raise build_error(ErrorCategory.CONFIG_INVALID, "messages 至少包含 1 条消息", provider=provider)

    if request.tool_choice is not None and request.tool_choice.type == "tool" and not request.tool_choice.name:
        raise build_error(ErrorCategory.CONFIG_INVALID, "toolChoice.type 为 tool 时必须提供 name", provider=provider)

    response_format = request.response_format
    if response_format is not None and response_format.type == "json_schema":
        if not response_format.name or response_format.json_schema is None:
            raise build_error(ErrorCategory.CONFIG_INVALID, "responseFormat.type 为 json_schema 时必须提供 name 与 schema", provider=provider)

    validate_reasoning(request.reasoning, provider)
    capabilities = request.model_info.capabilities if request.model_info else {}
    if request.tools and capabilities.get("tools") is False:
        raise build_error(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "所选模型不支持工具调用", provider=provider)

    pending: set[str] = set()
    invalid = build_error(ErrorCategory.CONFIG_INVALID, "工具调用与结果不匹配", provider=provider)
    for message in request.messages:
        if pending and message.role != "tool":
            raise invalid

        if not message.content:
            raise build_error(ErrorCategory.CONFIG_INVALID, "每条消息的 content 至少包含 1 个片段", provider=provider)

        for part in message.content:
            if isinstance(part, ToolCallPart):
                # 未收到结果的工具调用标识重复时无法关联结果
                if is_blank_tool_field(part.id) or is_blank_tool_field(part.name) or part.id in pending:
                    raise build_error(ErrorCategory.CONFIG_INVALID, "工具调用标识或名称为空，或标识重复", provider=provider)

                if message.role != "assistant":
                    raise invalid

                try:
                    parse_tool_arguments(part.arguments)
                except (ValueError, RecursionError) as error:
                    raise invalid from error

                pending.add(part.id)
            elif isinstance(part, ToolResultPart):
                if message.role != "tool" or part.tool_call_id not in pending:
                    raise invalid

                pending.remove(part.tool_call_id)
            elif isinstance(part, ImagePart):
                if capabilities.get("vision") is False:
                    raise build_error(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "所选模型不支持图片输入", provider=provider)

                validate_image_part(part, provider)
            elif isinstance(part, FilePart):
                if capabilities.get("file_input") is False:
                    raise build_error(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "所选模型不支持文件输入", provider=provider)

                validate_file_part(part, message.role, provider)
            elif isinstance(part, ReasoningPart) and message.role != "assistant":
                raise build_error(ErrorCategory.CONFIG_INVALID, "reasoning 片段只能出现在 assistant 消息中", provider=provider)

    if pending:
        raise invalid

    validate_request_cache_control(request, provider)


def has_reasoning_options(reasoning: Reasoning | None) -> bool:
    """
    判断请求是否设置了思考参数，空对象或只有 includeContent 为 false 时视为未设置
    """
    if reasoning is None:
        return False

    return reasoning.summary_mode is not None or reasoning.effort is not None or reasoning.budget_tokens is not None or reasoning.include_content is True


def validate_reasoning(reasoning: Reasoning | None, provider: str) -> None:
    """
    校验思考参数的组合与取值，厂商自身的取值范围交给厂商校验
    """
    if reasoning is None:
        return

    if reasoning.effort is not None and reasoning.budget_tokens is not None:
        raise build_error(ErrorCategory.CONFIG_INVALID, "reasoning.effort 与 reasoning.budgetTokens 不能同时设置", provider=provider)

    if reasoning.effort == "none" and (reasoning.include_content or reasoning.summary_mode):
        raise build_error(ErrorCategory.CONFIG_INVALID, "reasoning.effort 为 none 时不能设置 includeContent 为 true", provider=provider)

    if reasoning.budget_tokens is not None and reasoning.budget_tokens <= 0:
        raise build_error(ErrorCategory.CONFIG_INVALID, "reasoning.budgetTokens 必须大于 0", provider=provider)


def build_unsupported_reasoning_error(provider: str, field_description: str) -> CommonLlmError:
    """
    组装 Provider 不支持某个思考参数时的 SDK_UNSUPPORTED_FEATURE 错误
    """
    return build_error(ErrorCategory.SDK_UNSUPPORTED_FEATURE, f"provider {provider} 不支持 {field_description}", provider=provider)


def validate_image_part(part: ImagePart, provider: str) -> None:
    """
    校验图片片段只提供 url 或 base64 加 mimeType 其中一种
    """
    has_url = bool(part.url)
    has_base64 = bool(part.base64)
    if has_url == has_base64:
        raise build_error(ErrorCategory.CONFIG_INVALID, "图片片段必须且只能提供 url 或 base64 其中之一", provider=provider)

    if has_base64 and not part.mime_type:
        raise build_error(ErrorCategory.CONFIG_INVALID, "base64 图片必须提供 mimeType", provider=provider)


def validate_file_part(part: FilePart, role: str, provider: str) -> None:
    """
    校验文件片段只出现在 user 消息中，mimeType 非空且 base64、url、fileId 恰好提供一个非空值
    """
    if role != "user":
        raise build_error(ErrorCategory.CONFIG_INVALID, "file 片段只能出现在 user 消息中", provider=provider)

    if not part.mime_type:
        raise build_error(ErrorCategory.CONFIG_INVALID, "file 片段必须提供 mimeType", provider=provider)

    source_count = 0
    for source in (part.base64, part.url, part.file_id):
        if source is None:
            continue

        if source == "":
            raise build_error(ErrorCategory.CONFIG_INVALID, "file 片段的 base64、url、fileId 不能为空字符串", provider=provider)

        source_count += 1

    if source_count != 1:
        raise build_error(ErrorCategory.CONFIG_INVALID, "file 片段必须且只能提供 base64、url、fileId 其中之一", provider=provider)


def build_unsupported_file_error(provider: str, description: str) -> CommonLlmError:
    """
    组装 Provider 不接受某种文件来源或 mimeType 时的 SDK_UNSUPPORTED_FEATURE 错误
    """
    return build_error(ErrorCategory.SDK_UNSUPPORTED_FEATURE, f"provider {provider} 不支持{description}", provider=provider)


def validate_cache_control(cache_control: CacheControl | None, provider: str) -> None:
    """
    校验缓存断点的 type 只能为 ephemeral，ttl 为空或取 5m、1h
    """
    if cache_control is None:
        return

    if cache_control.type != "ephemeral":
        raise build_error(ErrorCategory.CONFIG_INVALID, "cacheControl.type 只能为 ephemeral", provider=provider)

    if cache_control.ttl is not None and cache_control.ttl not in ("5m", "1h"):
        raise build_error(ErrorCategory.CONFIG_INVALID, "cacheControl.ttl 只能为 5m 或 1h", provider=provider)


def validate_request_cache_control(request: ModelRequest, provider: str) -> None:
    """
    校验全部内容片段与工具定义上的缓存断点
    """
    for message in request.messages:
        for part in message.content:
            if isinstance(part, TextPart | ImagePart | FilePart | ToolCallPart | ToolResultPart):
                validate_cache_control(part.cache_control, provider)

            # 空文本的 system 片段会被跳过，不能承载缓存断点
            if message.role == "system" and isinstance(part, TextPart) and part.text == "" and part.cache_control is not None:
                raise build_error(ErrorCategory.CONFIG_INVALID, "空文本的 system 片段不能设置 cacheControl", provider=provider)

    for tool in request.tools or []:
        validate_cache_control(tool.cache_control, provider)


def has_cache_control(request: ModelRequest) -> bool:
    """
    判断请求的内容片段或工具定义是否设置了缓存断点
    """
    for message in request.messages:
        for part in message.content:
            if isinstance(part, TextPart | ImagePart | FilePart | ToolCallPart | ToolResultPart) and part.cache_control is not None:
                return True

    for tool in request.tools or []:
        if tool.cache_control is not None:
            return True

    return False


def resolve_model_name(request: ModelRequest, default_model: str | None, provider: str) -> str:
    """
    取请求中的 model，缺省时取配置的 default_model，两者都没有时报 CONFIG_INVALID
    """
    if request.model:
        return request.model

    if default_model:
        return default_model

    raise build_error(ErrorCategory.CONFIG_INVALID, f"请求未指定 model，且 provider {provider} 未配置 default_model", provider=provider)


def merge_provider_options(
    native_options: Mapping[str, Any],
    provider_options: Mapping[str, Any] | None,
    mapped_keys: Iterable[str],
    provider: str,
) -> dict[str, Any]:
    """
    合并配置级 native_options 与请求级 providerOptions，键与已映射字段重名时报 CONFIG_INVALID
    """
    merged: dict[str, Any] = {}
    for key, value in native_options.items():
        merged[key] = value

    if provider_options is not None:
        for key, value in provider_options.items():
            merged[key] = value

    mapped_key_set = set(mapped_keys)
    for key in merged:
        if key in mapped_key_set:
            raise build_error(
                ErrorCategory.CONFIG_INVALID,
                f"providerOptions 的键 {key} 与已映射字段重名，请改用统一请求字段",
                provider=provider,
            )

    return merged


def _unique_keys(entries: list[tuple[str, Any]]) -> dict[str, Any]:
    values: dict[str, Any] = {}
    for key, value in entries:
        if key in values:
            raise ValueError("工具参数键重复")

        values[key] = value

    return values


def _finite_number(text: str) -> float:
    value = float(text)
    if not math.isfinite(value):
        raise ValueError("工具参数数值无效")

    return value


def parse_tool_arguments(arguments: str) -> dict[str, Any]:
    if len(arguments) > 1048576:
        raise ValueError("工具参数超过限制")

    values = json.loads(arguments, object_pairs_hook=_unique_keys, parse_float=_finite_number, parse_constant=_finite_number)
    if not isinstance(values, dict):
        raise ValueError("工具参数必须为对象")

    return values


def build_tool_calls(content_parts: Iterable[ResponseContentPart]) -> list[ToolCall]:
    """
    从内容片段中提取工具调用列表
    """
    tool_calls: list[ToolCall] = []
    for part in content_parts:
        if isinstance(part, ToolCallPart):
            tool_calls.append(ToolCall(id=part.id, name=part.name, arguments=part.arguments, id_source=part.id_source or "vendor"))

    return tool_calls


def build_model_response(
    *,
    provider: str,
    model: str | None,
    response_id: str | None,
    content_parts: list[ResponseContentPart],
    finish_reason: FinishReason,
    vendor_finish_reason: str | None,
    usage: Usage,
    trace_id: str,
    request_id: str | None,
    raw_response: dict[str, Any] | None,
    effective_tier: object = None,
) -> ModelResponse:
    """
    组装 ModelResponse，text 与 toolCalls 由内容片段计算
    """
    execution = ExecutionInfo(
        dispatch="sent",
        failure_confirmed=None,
        vendor_finish_reason=vendor_finish_reason,
        truncated=finish_reason == "length",
        filtered=finish_reason == "content_filter",
        usage=usage,
    )
    execution.record_tier(effective_tier)

    def invalid_call(message: str) -> CommonLlmError:
        failure = build_error(ErrorCategory.PROVIDER_ERROR, message, provider=provider, request_id=request_id)
        failure.info.execution = execution
        return failure

    parts: list[ResponseContentPart] = []
    identifiers: set[str] = set()
    for part in content_parts:
        if isinstance(part, ToolCallPart):
            if finish_reason in ("length", "content_filter"):
                continue

            if finish_reason != "tool_calls" or is_blank_tool_field(part.id) or is_blank_tool_field(part.name) or part.id in identifiers:
                raise invalid_call("工具调用标识、名称或终止状态无效")

            try:
                parse_tool_arguments(part.arguments)
            except (ValueError, RecursionError) as error:
                raise invalid_call("工具调用参数无效") from error

            identifiers.add(part.id)

        parts.append(part)

    if finish_reason == "tool_calls" and (not identifiers or len(identifiers) > 1024):
        raise invalid_call("工具调用数量无效")

    content_parts = parts
    execution.failure_confirmed = False
    return ModelResponse(
        execution=execution,
        provider=provider,
        model=model,
        id=response_id,
        content_parts=content_parts,
        text=collect_text(content_parts),
        tool_calls=build_tool_calls(content_parts),
        finish_reason=finish_reason,
        vendor_finish_reason=vendor_finish_reason,
        usage=usage,
        trace_id=trace_id,
        request_id=request_id,
        raw_response=raw_response,
    )


def sum_counts(first: int | None, second: int | None) -> int | None:
    """
    两个计数都可取时求和，否则返回 None
    """
    if first is None or second is None:
        return None

    return first + second


def read_mapping(container: Mapping[str, Any] | None, key: str) -> dict[str, Any]:
    """
    读取嵌套字典字段，缺失或为 null 时返回空字典
    """
    if container is None:
        return {}

    value = container.get(key)
    if isinstance(value, dict):
        return value

    return {}


class ModelEventSequencer:
    """
    为流式事件填充 traceId、provider 与递增 sequence，并保证只有一个终止事件
    """

    def __init__(self, provider: str, trace_id: str) -> None:
        self.provider = provider
        self.trace_id = trace_id
        self._next_sequence = 0
        self.is_terminated = False
        self.execution = ExecutionInfo()
        self.request_id: str | None = None

    def _take_sequence(self) -> int:
        sequence = self._next_sequence
        self._next_sequence += 1
        return sequence

    def started(self, model: str | None, response_id: str | None) -> ModelStartedEvent:
        return ModelStartedEvent(trace_id=self.trace_id, sequence=self._take_sequence(), provider=self.provider, model=model, id=response_id)

    def text(self, text: str | None) -> ModelTextDeltaEvent | None:
        # 空字符串增量不发出
        if not text:
            return None

        self.execution.has_output = True
        return ModelTextDeltaEvent(trace_id=self.trace_id, sequence=self._take_sequence(), provider=self.provider, text=text)

    def reasoning(self, text: str | None) -> ModelReasoningDeltaEvent | None:
        # 空字符串增量不发出
        if not text:
            return None

        self.execution.has_output = True
        return ModelReasoningDeltaEvent(trace_id=self.trace_id, sequence=self._take_sequence(), provider=self.provider, text=text)

    def tool_delta(self, index: int, call_id: str | None, name: str | None, arguments_delta: str | None) -> ModelToolCallDeltaEvent | None:
        # 首个增量带 id 与 name，即使参数为空也发出；后续空参数增量不发出
        if call_id is None and name is None and not arguments_delta:
            return None

        self.execution.has_output = True
        return ModelToolCallDeltaEvent(
            trace_id=self.trace_id,
            sequence=self._take_sequence(),
            provider=self.provider,
            index=index,
            id=call_id,
            name=name,
            arguments_delta=arguments_delta or "",
        )

    def usage(self, usage: Usage) -> ModelUsageEvent:
        self.execution.usage = usage
        return ModelUsageEvent(trace_id=self.trace_id, sequence=self._take_sequence(), provider=self.provider, usage=usage)

    def completed(self, response: ModelResponse) -> ModelCompletedEvent:
        self.is_terminated = True
        response.execution.requested_service_tier = self.execution.requested_service_tier
        return ModelCompletedEvent(trace_id=self.trace_id, sequence=self._take_sequence(), provider=self.provider, response=response)

    def error(self, info: ErrorInfo) -> ModelErrorEvent:
        self.is_terminated = True
        if not info.request_id and self.request_id:
            info.request_id = redact_text(self.request_id)

        if info.request_id or self._next_sequence or self.execution.has_output or self.execution.usage is not None:
            info.execution.dispatch = "sent"

        if info.execution.usage is None:
            info.execution.usage = self.execution.usage

        info.execution.has_output = self.execution.has_output
        info.execution.requested_service_tier = self.execution.requested_service_tier
        return ModelErrorEvent(trace_id=self.trace_id, sequence=self._take_sequence(), provider=self.provider, error=info)


def dump_sdk_object(value: Any) -> dict[str, Any]:
    """
    把 SDK 返回的 pydantic 对象转为字段名与厂商 JSON 一致的字典
    """
    dump_method = getattr(value, "model_dump", None)
    if dump_method is None:
        if isinstance(value, dict):
            return value

        return {}

    dumped = dump_method(mode="json", by_alias=True, warnings=False)
    if isinstance(dumped, dict):
        return dumped

    return {}


def read_error_body(body: object) -> dict[str, Any]:
    """
    读取 SDK 异常中的错误对象，body 带外层 error 字段时取内层
    """
    if not isinstance(body, dict):
        return {}

    inner = body.get("error")
    if isinstance(inner, dict):
        return inner

    return body
