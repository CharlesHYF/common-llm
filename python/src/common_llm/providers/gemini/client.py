# -*- coding: utf-8 -*-
"""
基于官方 google-genai SDK 的 Gemini generateContent 适配器
创建日期：2026-11-16
修改日期：2026-12-31
"""
import base64
import json
import re
from collections.abc import AsyncGenerator
from dataclasses import dataclass
from decimal import Decimal
from typing import Any

from google import genai
from google.genai import errors as genai_errors
from google.genai import types

from common_llm.core.errors import CommonLlmError, ErrorCategory, build_error, classify_http_status
from common_llm.core.ids import IdFactory
from common_llm.core.model_client import BaseModelClient
from common_llm.core.model_support import (
    ModelCallContext,
    ModelEventSequencer,
    build_model_response,
    compact_json,
    dump_sdk_object,
    has_reasoning_options,
)
from common_llm.core.settings import ProviderSettings
from common_llm.core.types import (
    FEATURE_FILE_INPUT,
    FEATURE_REASONING,
    FEATURE_STREAMING,
    FEATURE_STRUCTURED_OUTPUT,
    FEATURE_TOOL_CALLS,
    FEATURE_VISION,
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
from common_llm.providers.gemini.response import GeminiHttpClient, GeminiProtocolError, validate_numbers

CONTENT_FILTER_REASONS = ("SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII", "IMAGE_SAFETY")
# 顶层请求体中由统一请求字段负责的键，extra_body 按深度合并，两种大小写都要检查
MAPPED_KEYS = (
    "contents",
    "systemInstruction",
    "system_instruction",
    "tools",
    "toolConfig",
    "tool_config",
)
GENERATION_CONFIG_KEYS = ("generationConfig", "generation_config")
MAPPED_GENERATION_KEYS = (
    "temperature",
    "maxOutputTokens",
    "max_output_tokens",
    "responseMimeType",
    "response_mime_type",
    "responseJsonSchema",
    "response_json_schema",
    "responseSchema",
    "response_schema",
)
# 只在请求设置了 reasoning 时才算已映射字段的 generationConfig 键
THINKING_GENERATION_KEYS = ("thinkingConfig", "thinking_config")
TIMEOUT_ERROR_NAMES = ("TimeoutException", "ReadTimeout", "ConnectTimeout", "WriteTimeout", "PoolTimeout")
NETWORK_ERROR_NAMES = ("ConnectError", "NetworkError", "RemoteProtocolError", "ReadError", "WriteError")


def map_gemini_finish(finish_reason: str | None, has_tool_call: bool) -> FinishReason:
    """
    仅在正常终止时交付函数调用
    """
    if has_tool_call and finish_reason == "STOP":
        return "tool_calls"

    if finish_reason == "STOP":
        return "stop"

    if finish_reason == "MAX_TOKENS":
        return "length"

    if finish_reason in CONTENT_FILTER_REASONS:
        return "content_filter"

    return "other"


def map_gemini_usage(usage: types.GenerateContentResponseUsageMetadata | None) -> Usage:
    """
    映射 usageMetadata
    """
    if usage is None:
        return Usage()

    return Usage(
        input_tokens=usage.prompt_token_count,
        output_tokens=usage.candidates_token_count,
        cached_input_tokens=usage.cached_content_token_count,
        reasoning_tokens=usage.thoughts_token_count,
        total_tokens=usage.total_token_count,
    )


def read_block_reason(response: types.GenerateContentResponse) -> str | None:
    feedback = response.prompt_feedback
    if not feedback or not feedback.block_reason:
        return None

    reason = str(feedback.block_reason.value)
    if not reason.strip() or reason in ("BLOCK_REASON_UNSPECIFIED", "BLOCKED_REASON_UNSPECIFIED"):
        return None

    return reason


def read_finish_reason(candidate: types.Candidate) -> str | None:
    """
    读取 finishReason 的字符串值
    """
    if candidate.finish_reason is None:
        return None

    reason = str(candidate.finish_reason.value)
    if not reason.strip() or reason == "FINISH_REASON_UNSPECIFIED":
        return None

    return reason


@dataclass
class GeminiFragment:
    """
    由单个厂商片段转换出的内容片段，has_signature 记录该厂商片段是否带 thoughtSignature
    """

    part: TextPart | ToolCallPart | ReasoningPart
    has_signature: bool


def encode_thought_signature(signature: bytes | None) -> str | None:
    """
    把 SDK 解码后的签名字节按标准 base64 重新编码
    """
    if signature is None:
        return None

    return base64.b64encode(signature).decode("ascii")


def decode_thought_signature(signature: str | None) -> bytes | None:
    """
    把 reasoning 片段中的标准 base64 签名解码为 SDK 需要的字节
    """
    if not signature:
        return None

    try:
        return base64.b64decode(signature, validate=True)
    except ValueError as error:
        raise build_error(ErrorCategory.CONFIG_INVALID, "Gemini 思考签名不是有效的 base64") from error


def encode_arguments(value: Any) -> str:
    """
    按 Unicode 码点排列键，与其他语言统一小数和指数表示
    """
    if isinstance(value, dict):
        fields = []
        for key in sorted(value):
            fields.append(encode_arguments(key) + ":" + encode_arguments(value[key]))

        return "{" + ",".join(fields) + "}"

    if isinstance(value, list):
        children = []
        for child in value:
            children.append(encode_arguments(child))

        return "[" + ",".join(children) + "]"

    if isinstance(value, float):
        if value.is_integer():
            return str(int(value))

        if abs(value) >= 1e-6:
            return format(Decimal(str(value)), "f")

        return str(value).replace("e-0", "e-")

    return compact_json(value).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")


def collect_response_parts(response: types.GenerateContentResponse, used_ids: set[str]) -> tuple[list[GeminiFragment], str | None]:
    """
    提取首个候选的思考、文本与函数调用，带签名的非 thought 片段先产生只含签名的 reasoning 片段，缺少 id 的函数调用按出现顺序生成 id
    """
    fragments: list[GeminiFragment] = []
    if not response.candidates:
        return fragments, None

    candidate = response.candidates[0]
    parts: list[types.Part] = []
    if candidate.content is not None and candidate.content.parts is not None:
        parts = candidate.content.parts

    for part in parts:
        signature = encode_thought_signature(part.thought_signature)
        has_signature = signature is not None
        if part.thought is True:
            fragments.append(GeminiFragment(ReasoningPart(text=part.text or "", signature=signature), has_signature))
            continue

        if has_signature:
            fragments.append(GeminiFragment(ReasoningPart(signature=signature), True))

        if part.text is not None:
            # 只带签名的空文本片段只产生 reasoning 片段
            if part.text == "" and has_signature:
                continue

            fragments.append(GeminiFragment(TextPart(text=part.text), has_signature))
        elif part.function_call is not None:
            function_call = part.function_call
            ordinal = len(used_ids)
            call_id = function_call.id or ""
            while not call_id or call_id in used_ids:
                call_id = f"gemini_call_{ordinal}"
                ordinal += 1

            used_ids.add(call_id)
            tool_part = ToolCallPart(
                id=call_id,
                id_source="vendor" if function_call.id else "local",
                vendor_id=function_call.id or None,
                name=function_call.name or "",
                arguments=encode_arguments(function_call.args or {}),
            )
            fragments.append(GeminiFragment(tool_part, has_signature))

    return fragments, read_finish_reason(candidate)


def append_stream_fragment(accumulated: list[GeminiFragment], fragment: GeminiFragment) -> None:
    """
    把流式片段合并进上一个同类片段，任一方的厂商片段带签名时不合并，作为新片段追加
    """
    if accumulated:
        last = accumulated[-1]
        is_unsigned = not last.has_signature and not fragment.has_signature
        if is_unsigned and isinstance(last.part, TextPart) and isinstance(fragment.part, TextPart):
            last.part = TextPart(text=last.part.text + fragment.part.text)
            return

        if is_unsigned and isinstance(last.part, ReasoningPart) and isinstance(fragment.part, ReasoningPart):
            last_text = last.part.text
            fragment_text = fragment.part.text
            if last_text is not None and fragment_text is not None:
                last.part = ReasoningPart(text=last_text + fragment_text)
                return

    accumulated.append(fragment)


def extract_content_parts(fragments: list[GeminiFragment]) -> list[ResponseContentPart]:
    """
    按顺序取出片段中的内容片段
    """
    content_parts: list[ResponseContentPart] = []
    for fragment in fragments:
        content_parts.append(fragment.part)

    return content_parts


def has_tool_call_part(content_parts: list[ResponseContentPart]) -> bool:
    """
    判断内容片段中是否含工具调用
    """
    for part in content_parts:
        if isinstance(part, ToolCallPart):
            return True

    return False


def build_media_part(part: ImagePart) -> types.Part:
    """
    url 转为 file_data，base64 转为 inline_data
    """
    if part.url:
        return types.Part(file_data=types.FileData(file_uri=part.url, mime_type=part.mime_type))

    return types.Part(inline_data=types.Blob(data=base64.b64decode(part.base64 or ""), mime_type=part.mime_type))


def build_file_part(part: FilePart, provider: str) -> types.Part:
    """
    base64 解码后转为 inline_data，url 与 fileId 转为 file_data，filename 不发送，base64 不合法时报 CONFIG_INVALID
    """
    if part.base64 is not None:
        try:
            data = base64.b64decode(part.base64, validate=True)
        except ValueError as error:
            raise build_error(ErrorCategory.CONFIG_INVALID, "file 片段的 base64 不是合法的标准 base64", provider=provider) from error

        return types.Part(inline_data=types.Blob(data=data, mime_type=part.mime_type))

    file_uri = part.url if part.url is not None else part.file_id
    return types.Part(file_data=types.FileData(file_uri=file_uri, mime_type=part.mime_type))


def build_thinking_config(reasoning: Reasoning | None) -> types.ThinkingConfig | None:
    """
    组装 thinkingConfig，none 映射为 thinkingBudget 0，其余档位映射为大写 thinkingLevel，未设置任何思考参数时返回 None
    """
    if reasoning is None:
        return None

    thinking_config = types.ThinkingConfig()
    is_configured = False
    if reasoning.effort == "none":
        thinking_config.thinking_budget = 0
        is_configured = True
    elif reasoning.effort is not None:
        thinking_config.thinking_level = types.ThinkingLevel(reasoning.effort.upper())
        is_configured = True

    if reasoning.budget_tokens is not None:
        thinking_config.thinking_budget = reasoning.budget_tokens
        is_configured = True

    if reasoning.include_content is True:
        thinking_config.include_thoughts = True
        is_configured = True

    if not is_configured:
        return None

    return thinking_config


def resolve_vendor_call_id(part: ToolCallPart) -> str | None:
    """
    本地生成的 gemini_call_<序号> 回传时为空，其余标识原样回传
    """
    if part.id_source == "vendor":
        return part.vendor_id or part.id

    if part.id_source == "local" or re.fullmatch(r"gemini_call_[0-9]+", part.id):
        return None

    return part.id or None


def build_message_parts(message: Message, calls: dict[str, ToolCallPart], provider: str) -> list[types.Part]:
    """
    转换单条消息的内容片段，只含签名的 reasoning 片段把签名挂到其后的文本或函数调用片段上
    """
    parts: list[types.Part] = []
    pending_signature: bytes | None = None
    for part in message.content:
        if isinstance(part, ReasoningPart):
            if part.text is not None:
                parts.append(types.Part(text=part.text, thought=True, thought_signature=decode_thought_signature(part.signature)))
            elif part.signature:
                # 连续两个只含签名的片段时，前一个签名单独作为空文本片段发送
                if pending_signature is not None:
                    parts.append(types.Part(text="", thought_signature=pending_signature))

                pending_signature = decode_thought_signature(part.signature)
        elif isinstance(part, TextPart):
            parts.append(types.Part(text=part.text, thought_signature=pending_signature))
            pending_signature = None
        elif isinstance(part, ImagePart):
            parts.append(build_media_part(part))
        elif isinstance(part, FilePart):
            parts.append(build_file_part(part, provider))
        elif isinstance(part, ToolCallPart):
            calls[part.id] = part
            try:
                arguments = json.loads(part.arguments) if part.arguments.strip() else {}
                validate_numbers(arguments)
            except ValueError as error:
                raise build_error(ErrorCategory.CONFIG_INVALID, "工具参数格式错误或整数超出安全范围", provider=provider) from error

            if not isinstance(arguments, dict):
                raise build_error(ErrorCategory.CONFIG_INVALID, "工具参数必须是 JSON 对象", provider=provider)

            function_call = types.FunctionCall(id=resolve_vendor_call_id(part), name=part.name, args=arguments)
            parts.append(types.Part(function_call=function_call, thought_signature=pending_signature))
            pending_signature = None
        elif isinstance(part, ToolResultPart):
            call = calls.pop(part.tool_call_id, None)
            if call is None:
                raise build_error(ErrorCategory.CONFIG_INVALID, "Gemini 工具结果缺少对应的工具调用", provider=provider)

            result_key = "error" if part.is_error else "output"
            function_response = types.FunctionResponse(id=resolve_vendor_call_id(call), name=call.name, response={result_key: part.content})
            parts.append(types.Part(function_response=function_response))

    if pending_signature is not None:
        parts.append(types.Part(text="", thought_signature=pending_signature))

    return parts


def build_gemini_contents(messages: list[Message], provider: str) -> tuple[types.Content | None, list[types.Content]]:
    """
    每个非空 system text 片段映射为 systemInstruction 的一个 part，assistant 映射为 model 角色，tool 结果映射为 functionResponse
    """
    calls: dict[str, ToolCallPart] = {}
    system_parts: list[types.Part] = []
    contents: list[types.Content] = []
    for message in messages:
        if message.role == "system":
            for part in message.content:
                if isinstance(part, TextPart) and part.text != "":
                    system_parts.append(types.Part(text=part.text))

            continue

        role = "model" if message.role == "assistant" else "user"
        contents.append(types.Content(role=role, parts=build_message_parts(message, calls, provider)))

    if not system_parts:
        return None, contents

    return types.Content(parts=system_parts), contents


def is_named_error(error: BaseException, names: tuple[str, ...]) -> bool:
    """
    按异常类及其父类名称判断类型，避免直接依赖底层 HTTP 库
    """
    for error_class in type(error).__mro__:
        if error_class.__name__ in names:
            return True

    return False


class GeminiModelClient(BaseModelClient):
    """
    Gemini 适配器，providerOptions 经 HttpOptions.extra_body 透传
    """

    features = (FEATURE_STREAMING, FEATURE_TOOL_CALLS, FEATURE_STRUCTURED_OUTPUT, FEATURE_VISION, FEATURE_REASONING, FEATURE_FILE_INPUT)
    mapped_option_keys = MAPPED_KEYS

    def __init__(self, settings: ProviderSettings, trace_id_factory: IdFactory | None = None) -> None:
        super().__init__(settings, trace_id_factory)
        # attempts 含首次请求，因此为 max_retries + 1；SDK 不支持单独的连接超时，connect_timeout_seconds 被忽略
        # 与 SDK 默认客户端一致跟随重定向
        self._http_client = GeminiHttpClient(follow_redirects=True)
        http_options = types.HttpOptions(
            httpx_async_client=self._http_client,
            base_url=settings.base_url,
            timeout=int(settings.timeout_seconds * 1000),
            retry_options=types.HttpRetryOptions(attempts=settings.max_retries + 1),
        )
        self._client = genai.Client(api_key=settings.api_key, http_options=http_options)

    def native_client(self) -> genai.Client:
        return self._client

    async def close_native_client(self) -> None:
        try:
            await self._client.aio.aclose()
        finally:
            await self._http_client.aclose()

    def merge_options(self, request: ModelRequest) -> dict[str, Any]:
        merged = super().merge_options(request)
        mapped_generation_keys: tuple[str, ...] = MAPPED_GENERATION_KEYS
        if has_reasoning_options(request.reasoning):
            mapped_generation_keys = MAPPED_GENERATION_KEYS + THINKING_GENERATION_KEYS

        for config_key in GENERATION_CONFIG_KEYS:
            generation_config = merged.get(config_key)
            if not isinstance(generation_config, dict):
                continue

            for key in generation_config:
                if key in mapped_generation_keys:
                    raise build_error(
                        ErrorCategory.CONFIG_INVALID,
                        f"providerOptions.{config_key}.{key} 与已映射字段重名，请改用统一请求字段",
                        provider=self.name,
                    )

        return merged

    def build_config(self, context: ModelCallContext, system_instruction: types.Content | None) -> types.GenerateContentConfig:
        """
        组装 GenerateContentConfig，单次超时与 extra_body 经 http_options 传入
        """
        request = context.request
        config = types.GenerateContentConfig(
            http_options=types.HttpOptions(
                timeout=int(context.timeout_seconds * 1000),
                extra_body=context.extra_body or None,
            ),
        )
        if system_instruction is not None:
            config.system_instruction = system_instruction

        if request.temperature is not None:
            config.temperature = request.temperature

        if request.max_output_tokens is not None:
            config.max_output_tokens = request.max_output_tokens

        thinking_config = build_thinking_config(request.reasoning)
        if thinking_config is not None:
            config.thinking_config = thinking_config

        if request.tools:
            declarations: list[types.FunctionDeclaration] = []
            for tool in request.tools:
                declarations.append(types.FunctionDeclaration(name=tool.name, description=tool.description, parameters_json_schema=tool.parameters))

            config.tools = [types.Tool(function_declarations=declarations)]

        tool_choice = request.tool_choice
        if tool_choice is not None:
            mode = types.FunctionCallingConfigMode.AUTO
            allowed_names: list[str] | None = None
            if tool_choice.type == "none":
                mode = types.FunctionCallingConfigMode.NONE
            elif tool_choice.type == "required":
                mode = types.FunctionCallingConfigMode.ANY
            elif tool_choice.type == "tool":
                mode = types.FunctionCallingConfigMode.ANY
                allowed_names = [tool_choice.name or ""]

            config.tool_config = types.ToolConfig(function_calling_config=types.FunctionCallingConfig(mode=mode, allowed_function_names=allowed_names))

        response_format = request.response_format
        if response_format is not None and response_format.type == "json_schema":
            config.response_mime_type = "application/json"
            config.response_json_schema = response_format.json_schema

        return config

    async def invoke_generate(self, context: ModelCallContext) -> ModelResponse:
        system_instruction, contents = build_gemini_contents(context.request.messages, self.name)
        response = await self._client.aio.models.generate_content(model=context.model, contents=contents, config=self.build_config(context, system_instruction))
        fragments, finish_reason = collect_response_parts(response, set())
        block_reason = read_block_reason(response)
        content_parts = extract_content_parts(fragments)
        raw_response: dict[str, Any] | None = None
        if context.request.include_raw_response is True:
            raw_response = dump_sdk_object(response)

        return build_model_response(
            provider=self.name,
            model=response.model_version,
            response_id=response.response_id,
            content_parts=content_parts,
            finish_reason="content_filter" if block_reason and not finish_reason else map_gemini_finish(finish_reason, has_tool_call_part(content_parts)),
            vendor_finish_reason=finish_reason or block_reason,
            usage=map_gemini_usage(response.usage_metadata),
            trace_id=context.trace_id,
            request_id=None,
            raw_response=raw_response,
        )

    async def invoke_stream(self, context: ModelCallContext, sequencer: ModelEventSequencer) -> AsyncGenerator[ModelEvent, None]:
        system_instruction, contents = build_gemini_contents(context.request.messages, self.name)
        chunks = await self._client.aio.models.generate_content_stream(model=context.model, contents=contents, config=self.build_config(context, system_instruction))
        is_started = False
        model: str | None = None
        response_id: str | None = None
        accumulated: list[GeminiFragment] = []
        used_ids: set[str] = set()
        tool_count = 0
        finish_reason: str | None = None
        block_reason: str | None = None
        usage_metadata: types.GenerateContentResponseUsageMetadata | None = None
        try:
            async for chunk in chunks:
                if not is_started:
                    is_started = True
                    model = chunk.model_version
                    response_id = chunk.response_id
                    yield sequencer.started(model, response_id)

                fragments, chunk_finish = collect_response_parts(chunk, used_ids)
                if (finish_reason or block_reason) and (fragments or chunk_finish or read_block_reason(chunk)):
                    raise build_error(ErrorCategory.PROVIDER_ERROR, "终态之后仍有候选内容或结束原因", provider=self.name)

                for fragment in fragments:
                    part = fragment.part
                    if isinstance(part, ReasoningPart):
                        reasoning_event = sequencer.reasoning(part.text)
                        if reasoning_event is not None:
                            yield reasoning_event
                    elif isinstance(part, TextPart):
                        text_event = sequencer.text(part.text)
                        if text_event is not None:
                            yield text_event
                    elif isinstance(part, ToolCallPart):
                        delta_event = sequencer.tool_delta(tool_count, part.id, part.name, part.arguments)
                        tool_count += 1
                        if delta_event is not None:
                            yield delta_event

                    # 不带签名的空文本与空思考片段没有内容，不进入累积结果
                    is_empty_text = isinstance(part, TextPart | ReasoningPart) and not part.text
                    if is_empty_text and not fragment.has_signature:
                        continue

                    append_stream_fragment(accumulated, fragment)

                finish_reason = chunk_finish or finish_reason
                block_reason = read_block_reason(chunk) or block_reason

                if chunk.usage_metadata is not None:
                    usage_metadata = chunk.usage_metadata
        except genai_errors.UnknownApiResponseError as error:
            raise build_error(ErrorCategory.PROVIDER_ERROR, "Gemini 流返回了无效分片", provider=self.name, retriable=True) from error
        finally:
            close_stream = getattr(chunks, "aclose", None)
            if close_stream is not None:
                await close_stream()

        if not finish_reason and not block_reason:
            raise build_error(ErrorCategory.PROVIDER_ERROR, "Gemini 流缺少结束原因", provider=self.name, retriable=True)

        final_parts = extract_content_parts(accumulated)
        usage = map_gemini_usage(usage_metadata)
        if usage_metadata is not None:
            yield sequencer.usage(usage)

        response = build_model_response(
            provider=self.name,
            model=model,
            response_id=response_id,
            content_parts=final_parts,
            finish_reason="content_filter" if block_reason and not finish_reason else map_gemini_finish(finish_reason, tool_count > 0),
            vendor_finish_reason=finish_reason or block_reason,
            usage=usage,
            trace_id=context.trace_id,
            request_id=None,
            raw_response=None,
        )
        yield sequencer.completed(response)

    def map_exception(self, error: Exception) -> CommonLlmError:
        if isinstance(error, GeminiProtocolError):
            return build_error(ErrorCategory.PROVIDER_ERROR, str(error), provider=self.name)

        if isinstance(error, genai_errors.APIError):
            details_text = json.dumps(error.details, ensure_ascii=False, default=str)
            is_auth_failure = error.code == 400 and "API_KEY_INVALID" in details_text
            category, retriable = classify_http_status(error.code, False, is_auth_failure)
            return build_error(
                category,
                f"Gemini 返回 HTTP {error.code}：{error.message}",
                provider=self.name,
                retriable=retriable,
                vendor_code=error.status,
                status_code=error.code,
                cause=error,
            )

        if is_named_error(error, TIMEOUT_ERROR_NAMES) or isinstance(error, TimeoutError):
            return build_error(ErrorCategory.TIMEOUT, "Gemini 请求超时", provider=self.name, cause=error)

        if is_named_error(error, NETWORK_ERROR_NAMES):
            return build_error(ErrorCategory.NETWORK_ERROR, "无法连接 Gemini 服务", provider=self.name, cause=error)

        return build_error(ErrorCategory.INTERNAL_ERROR, "Gemini 适配层内部错误", provider=self.name, cause=error)
