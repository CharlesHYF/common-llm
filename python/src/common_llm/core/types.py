# -*- coding: utf-8 -*-
"""
模型调用与 Agent 调用的请求、响应、事件与能力契约类型
创建日期：2026-11-16
修改日期：2026-12-31
"""
import base64 as base64_module
import mimetypes
import os
import re
from collections.abc import Awaitable, Callable
from dataclasses import dataclass, field
from pathlib import Path
from typing import Annotated, Any, Literal

from pydantic import Field, PrivateAttr, SerializeAsAny, field_serializer

from common_llm.core.catalog import ModelInfo
from common_llm.core.contract import ContractModel
from common_llm.core.errors import ErrorCategory, ErrorInfo, ExecutionInfo, build_error

MessageRole = Literal["system", "user", "assistant", "tool"]
FinishReason = Literal["stop", "length", "tool_calls", "content_filter", "other"]
AgentName = Literal["claude_code", "codex"]
AgentStatus = Literal["completed", "failed", "cancelled"]
SandboxMode = Literal["read-only", "workspace-write", "danger-full-access"]
ApprovalKind = Literal["command", "file_change", "tool"]
ApprovalDecision = Literal["approve", "approve_for_session", "decline", "cancel"]
FileChangeKind = Literal["add", "update", "delete"]
ReasoningEffort = Literal["none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra", "persistent"]

FEATURE_STREAMING = "streaming"
FEATURE_TOOL_CALLS = "tool_calls"
FEATURE_STRUCTURED_OUTPUT = "structured_output"
FEATURE_VISION = "vision"
FEATURE_REASONING = "reasoning"
FEATURE_FILE_INPUT = "file_input"
FEATURE_PROMPT_CACHING = "prompt_caching"
FEATURE_SESSION_RESUME = "session_resume"
FEATURE_APPROVALS = "approvals"
FEATURE_INTERRUPT = "interrupt"
FEATURE_COST = "cost"


def is_unset_value(value: Any) -> bool:
    """
    判断可选字段是否未设置，用于序列化时跳过只出现在请求中的字段
    """
    return value is None


class CacheControl(ContractModel):
    """
    缓存断点，type 与 ttl 不在构造时限制取值，由公共校验报 CONFIG_INVALID
    """

    type: str | None = None
    ttl: str | None = None


class TextPart(ContractModel):
    """
    文本内容片段
    """

    type: Literal["text"] = "text"
    text: str
    cache_control: CacheControl | None = Field(default=None, exclude_if=is_unset_value)


class ImagePart(ContractModel):
    """
    图片内容片段，url 与 base64 二选一，base64 时必须带 mime_type
    """

    type: Literal["image"] = "image"
    url: str | None = None
    base64: str | None = None
    mime_type: str | None = None
    cache_control: CacheControl | None = Field(default=None, exclude_if=is_unset_value)


class FilePart(ContractModel):
    """
    user 消息中的文件输入，base64、url、file_id 三选一，必须带 mime_type
    """

    type: Literal["file"] = "file"
    mime_type: str | None = None
    base64: str | None = None
    url: str | None = None
    file_id: str | None = None
    filename: str | None = None
    cache_control: CacheControl | None = Field(default=None, exclude_if=is_unset_value)


def is_blank_tool_field(value: str) -> bool:
    """
    判断工具调用字段是否为空，统一按 Unicode 空白字符和字节顺序标记判断
    """
    return re.fullmatch(r"[\t-\r \x85\xa0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000\ufeff]*", value) is not None


class ToolCallPart(ContractModel):
    """
    assistant 消息中的工具调用，arguments 为 JSON 字符串
    """

    type: Literal["tool_call"] = "tool_call"
    id: str
    name: str
    arguments: str
    id_source: Literal["vendor", "local"] | None = Field(default=None, exclude=True)
    vendor_id: str | None = Field(default=None, exclude=True)
    cache_control: CacheControl | None = Field(default=None, exclude_if=is_unset_value)


class ToolResultPart(ContractModel):
    """
    tool 消息中的工具执行结果
    """

    type: Literal["tool_result"] = "tool_result"
    tool_call_id: str
    content: str
    is_error: bool | None = None
    cache_control: CacheControl | None = Field(default=None, exclude_if=is_unset_value)


class ReasoningPart(ContractModel):
    """
    assistant 消息中的思考内容，signature 原样保存厂商签名或加密内容，用于回传给同一 Provider
    """

    type: Literal["reasoning"] = "reasoning"
    id: str | None = None
    text: str | None = None
    signature: str | None = None
    redacted: bool = False


ContentPart = Annotated[TextPart | ImagePart | FilePart | ToolCallPart | ToolResultPart | ReasoningPart, Field(discriminator="type")]
ResponseContentPart = Annotated[TextPart | ToolCallPart | ReasoningPart, Field(discriminator="type")]


class Message(ContractModel):
    """
    对话消息，content 为有序的内容片段
    """

    _origin: str | None = PrivateAttr(default=None)
    role: MessageRole
    content: list[ContentPart]

    @classmethod
    def from_text(cls, role: MessageRole, text: str) -> "Message":
        """
        创建只含一段文本的消息
        """
        return cls(role=role, content=[TextPart(text=text)])


class ToolDefinition(ContractModel):
    """
    可供模型调用的工具定义，parameters 为 JSON Schema 对象
    """

    name: str
    description: str | None = None
    parameters: dict[str, Any]
    cache_control: CacheControl | None = Field(default=None, exclude_if=is_unset_value)


class ToolChoice(ContractModel):
    """
    工具选择策略，type 为 tool 时必须指定 name
    """

    type: Literal["auto", "none", "required", "tool"]
    name: str | None = None


class ResponseFormat(ContractModel):
    """
    输出格式，type 为 json_schema 时必须提供 name 与 schema
    """

    type: Literal["text", "json_schema"]
    name: str | None = None
    json_schema: dict[str, Any] | None = Field(default=None, alias="schema")
    strict: bool | None = None


class Reasoning(ContractModel):
    """
    思考参数，三个字段都缺省时不发送任何思考参数
    """

    fast: bool | None = Field(default=None, exclude_if=lambda value: value is None)
    service_tier: str | None = Field(default=None, exclude_if=lambda value: value is None)
    summary_mode: Literal["auto", "concise", "detailed", "none"] | None = Field(default=None, exclude_if=lambda value: value is None)
    ultracode: bool | None = Field(default=None, exclude_if=lambda value: value is None)
    effort: ReasoningEffort | None = None
    budget_tokens: int | None = None
    include_content: bool | None = None


    def resolve_tier(self, protocol: str, model: ModelInfo | None, provider: str) -> str | None:
        if self.fast is None and self.service_tier is None:
            return None

        if self.fast is not None and self.service_tier is not None:
            raise build_error(ErrorCategory.CONFIG_INVALID, "快速模式与服务等级不能同时指定", provider=provider)

        if (self.fast or self.service_tier in ("fast", "priority")) and model and model.supports_fast_mode is False:
            raise build_error(ErrorCategory.CONFIG_INVALID, "模型不支持快速模式", provider=provider)

        if protocol == "claude_code" and self.fast is not None:
            return None

        if protocol in ("anthropic", "gemini"):
            accelerated = "fast" if protocol == "anthropic" else "priority"
            selected = self.service_tier
            if self.fast is not None:
                selected = accelerated if self.fast else "standard"

            if selected not in (accelerated, "standard") or (selected == accelerated and model and model.service_tiers and accelerated not in model.service_tiers):
                raise build_error(ErrorCategory.CONFIG_INVALID, "模型不支持请求的速度", provider=provider)

            return selected

        if protocol not in ("codex", "openai"):
            raise build_error(ErrorCategory.CONFIG_INVALID, "当前协议不支持该服务等级", provider=provider)

        tiers = model.service_tiers if model else []
        tier = self.service_tier
        if self.fast is not None:
            tier = "default"
            if self.fast:
                tier = "fast" if "fast" in tiers or (protocol == "codex" and "priority" not in tiers) else "priority"

        supported = ("default", "fast", "priority") if protocol == "codex" else ("default", "auto", "fast", "priority", "flex", "scale")
        if tier not in supported or (tier != "default" and tiers and tier not in tiers):
            raise build_error(ErrorCategory.CONFIG_INVALID, "模型不支持请求的服务等级", provider=provider)

        return tier


class ModelRequest(ContractModel):
    """
    统一的模型调用请求
    """

    provider: str
    model: str | None = None
    model_info: ModelInfo | None = Field(default=None, exclude=True)
    messages: list[Message]
    temperature: float | None = None
    max_output_tokens: int | None = None
    timeout_seconds: float | None = None
    tools: list[ToolDefinition] | None = None
    tool_choice: ToolChoice | None = None
    response_format: ResponseFormat | None = None
    reasoning: Reasoning | None = None
    provider_options: dict[str, Any] | None = None
    include_raw_response: bool | None = None
    trace_id: str | None = None
    request_id: str | None = None
    metadata: dict[str, str] | None = None


class ToolCall(ContractModel):
    """
    响应中的工具调用
    """

    id: str
    name: str
    arguments: str
    id_source: Literal["vendor", "local"] = Field(default="vendor", exclude=True)


class Usage(ContractModel):
    """
    模型 token 用量，取不到的字段为 None
    """

    input_tokens: int | None = None
    output_tokens: int | None = None
    cached_input_tokens: int | None = None
    cache_write_tokens: int | None = Field(default=None, exclude=True)
    reasoning_tokens: int | None = None
    total_tokens: int | None = None


class ModelResponse(ContractModel):
    """
    统一的模型调用响应
    """

    provider: str
    model: str | None = None
    id: str | None = None
    _origin: str | None = PrivateAttr(default=None)
    _protocol: str | None = PrivateAttr(default=None)
    execution: ExecutionInfo = Field(default_factory=ExecutionInfo, exclude=True)
    content_parts: list[ResponseContentPart]
    text: str
    tool_calls: list[ToolCall]
    finish_reason: FinishReason
    vendor_finish_reason: str | None = None
    usage: Usage
    trace_id: str
    request_id: str | None = None
    raw_response: dict[str, Any] | None = None


    def get_reasoning_parts(self, include_content: bool = False) -> list[str]:
        texts: list[str] = []
        for part in self.content_parts:
            if include_content and isinstance(part, ReasoningPart) and not part.redacted and part.text:
                texts.append(part.text)

        return texts

    def continuation(self, provider: str) -> Message:
        if self.provider != provider:
            raise build_error(ErrorCategory.CONFIG_INVALID, "工具续传必须使用原提供商实例", provider=provider)

        protocol = self._protocol or provider
        for part in self.content_parts:
            if not isinstance(part, ReasoningPart):
                continue

            if protocol in ("anthropic", "gemini") and not (part.signature or "").strip():
                raise build_error(ErrorCategory.CONFIG_INVALID, "思考片段缺少续传签名", provider=provider)

            if protocol in ("responses", "openai") and not (part.id or "").strip():
                raise build_error(ErrorCategory.CONFIG_INVALID, "思考片段缺少续传标识", provider=provider)

        result = Message(role="assistant", content=list(self.content_parts)).model_copy(deep=True)
        result._origin = self._origin
        return result


class ModelEvent(ContractModel):
    """
    流式模型事件基类
    """

    type: str
    trace_id: str
    sequence: int
    provider: str


class ModelStartedEvent(ModelEvent):
    """
    流的第一个事件
    """

    type: Literal["started"] = "started"
    model: str | None = None
    id: str | None = None


class ModelTextDeltaEvent(ModelEvent):
    """
    文本增量
    """

    type: Literal["text_delta"] = "text_delta"
    text: str


class ModelReasoningDeltaEvent(ModelEvent):
    """
    思考摘要或思考文本增量
    """

    type: Literal["reasoning_delta"] = "reasoning_delta"
    text: str


class ModelToolCallDeltaEvent(ModelEvent):
    """
    工具调用增量，id 与 name 只在该工具调用的首个增量中出现
    """

    type: Literal["tool_call_delta"] = "tool_call_delta"
    index: int
    id: str | None = None
    name: str | None = None
    arguments_delta: str


class ModelUsageEvent(ModelEvent):
    """
    用量事件，每个流最多一次，紧挨在 completed 之前
    """

    type: Literal["usage"] = "usage"
    usage: Usage


class ModelCompletedEvent(ModelEvent):
    """
    成功终止事件，response 为累积结果
    """

    type: Literal["completed"] = "completed"
    response: ModelResponse


class ModelErrorEvent(ModelEvent):
    """
    失败终止事件
    """

    type: Literal["error"] = "error"
    error: ErrorInfo


class AgentArtifact(ContractModel):
    """
    指向宿主核准目录中的本轮图片
    """

    thread_id: str
    turn_id: str
    item_id: str
    media_type: str
    path: str


class AgentRequest(ContractModel):
    """
    统一的 Coding Agent 调用请求
    """

    agent: AgentName
    prompt: str
    tools: list[ToolDefinition] = Field(default_factory=list, exclude_if=lambda values: not values)
    images: list[ImagePart] = Field(default_factory=list, exclude_if=lambda values: not values)
    execution_mode: str = Field(default="standard", exclude_if=lambda value: value == "standard")
    scope: str = Field(default="isolated", exclude_if=lambda value: value == "isolated")
    output_directory: str | None = Field(default=None, exclude_if=lambda value: value is None)
    reasoning: Reasoning | None = Field(default=None, exclude_if=lambda value: value is None)
    model_info: ModelInfo | None = Field(default=None, exclude=True)
    working_directory: str | None = None
    session_id: str | None = None
    model: str | None = None
    timeout_seconds: float | None = None
    permission_mode: str | None = None
    sandbox_mode: SandboxMode | None = None
    allowed_tools: list[str] | None = None
    env_allowlist: list[str] | None = None
    native_options: dict[str, Any] | None = None
    trace_id: str | None = None


class AgentUsage(ContractModel):
    """
    Agent 用量，在 Usage 基础上增加成本与轮数
    """

    input_tokens: int | None = None
    output_tokens: int | None = None
    cached_input_tokens: int | None = None
    cache_write_tokens: int | None = Field(default=None, exclude=True)
    reasoning_tokens: int | None = None
    total_tokens: int | None = None
    cost_usd: float | None = None
    num_turns: int | None = None


class FileChange(ContractModel):
    """
    文件变更条目
    """

    path: str
    kind: FileChangeKind


class AgentEvent(ContractModel):
    """
    流式 Agent 事件基类
    """

    type: str
    trace_id: str
    run_id: str
    session_id: str | None = None
    sequence: int
    agent: AgentName


class AgentReasoningPart(ContractModel):
    """
    厂商允许展示的思考片段，段标识只在当前运行内有效
    """

    segment_id: str
    parent_tool_use_id: str | None = None
    text: str = ""


class AgentReasoningEvent(AgentEvent):
    """
    只在增量事件中传递公开文本
    """

    interrupted: bool = Field(default=False, exclude_if=lambda value: not value)
    type: Literal["reasoning_started", "reasoning_delta", "reasoning_completed"]
    segment_id: str
    parent_tool_use_id: str | None = None
    delta: str | None = None


class AgentResult(ContractModel):
    """
    单次 Agent run 的结果
    """

    run_id: str
    session_id: str | None = None
    execution: ExecutionInfo = Field(default_factory=ExecutionInfo, exclude=True)
    status: AgentStatus
    artifacts: list[AgentArtifact] | None = Field(default=None, exclude_if=lambda value: value is None)
    tool_calls: list[ToolCall] | None = Field(default=None, exclude_if=lambda value: value is None)
    final_text: str
    first_text_ms: int | None = Field(default=None, exclude_if=lambda value: value is None)
    reasoning_ms: int | None = Field(default=None, exclude_if=lambda value: value is None)
    elapsed_ms: int | None = Field(default=None, exclude_if=lambda value: value is None)
    reasoning_parts: list[AgentReasoningPart] = Field(default_factory=list, exclude_if=lambda parts: not parts)
    events: list[SerializeAsAny[AgentEvent]] | None = None
    usage: AgentUsage | None = None
    exit_code: int | None = None
    error: ErrorInfo | None = None


class AgentStartedEvent(AgentEvent):
    """
    run 开始
    """

    type: Literal["started"] = "started"
    model: str | None = None
    working_directory: str


class AgentMessageEvent(AgentEvent):
    """
    assistant 或 user 文本消息
    """

    type: Literal["message"] = "message"
    role: Literal["assistant", "user"]
    text: str
    is_delta: bool


class AgentToolStartedEvent(AgentEvent):
    """
    工具开始执行
    """

    type: Literal["tool_started"] = "tool_started"
    tool_call_id: str
    tool_name: str
    input: dict[str, Any] | None = None


class AgentToolCompletedEvent(AgentEvent):
    """
    工具执行结束，output 已按 max_tool_output_chars 截断
    """

    type: Literal["tool_completed"] = "tool_completed"
    tool_call_id: str
    tool_name: str | None = None
    output: str | None = None
    is_error: bool


class AgentFileChangedEvent(AgentEvent):
    """
    文件变更
    """

    type: Literal["file_changed"] = "file_changed"
    changes: list[FileChange]


class AgentApprovalRequestedEvent(AgentEvent):
    """
    审批请求及其处理结果
    """

    type: Literal["approval_requested"] = "approval_requested"
    approval_id: str
    kind: ApprovalKind
    summary: str
    decision: ApprovalDecision


class AgentUsageEvent(AgentEvent):
    """
    run 用量
    """

    type: Literal["usage"] = "usage"
    usage: AgentUsage


class AgentCompletedEvent(AgentEvent):
    """
    成功终止事件
    """

    type: Literal["completed"] = "completed"
    result: AgentResult


class AgentFailedEvent(AgentEvent):
    """
    失败终止事件
    """

    type: Literal["failed"] = "failed"
    error: ErrorInfo

    @property
    def is_confirmed(self) -> bool | None:
        return self.error.execution.failure_confirmed


class AgentCancelledEvent(AgentEvent):
    """
    取消终止事件
    """

    execution: ExecutionInfo = Field(default_factory=ExecutionInfo, exclude=True)
    type: Literal["cancelled"] = "cancelled"


class AgentRawVendorEvent(AgentEvent):
    """
    无法映射为标准事件的厂商原始事件
    """

    type: Literal["raw_vendor_event"] = "raw_vendor_event"
    vendor_type: str
    payload: dict[str, Any]


AGENT_TERMINAL_EVENT_TYPES = ("completed", "failed", "cancelled")


class ProviderCapability(ContractModel):
    """
    Provider 实际支持的能力集合
    """

    provider: str
    features: list[str]


class AgentCapability(ContractModel):
    """
    Agent 的实现方式、运行时探测结果与能力集合
    """

    agent: AgentName
    implementation: Literal["sdk", "cli", "app_server"]
    executable_path: str | None = None
    version: str | None = None
    features: list[str]
    event_types: list[str]
    supported_options: list[str] | None = None


@dataclass
class ApprovalRequest:
    """
    传给审批处理器的请求内容，raw 为厂商原始参数
    """

    approval_id: str
    kind: ApprovalKind
    summary: str
    agent: AgentName
    run_id: str
    raw: dict[str, Any] = field(default_factory=dict)


ApprovalHandler = Callable[[ApprovalRequest], Awaitable[ApprovalDecision]]


FEATURE_IMAGE_GENERATION = "image_generation"
FEATURE_IMAGE_EDIT = "image_edit"
FEATURE_IMAGE_MASK = "image_mask"
FEATURE_IMAGE_STREAMING = "image_streaming"
FEATURE_IMAGE_MULTIPLE = "image_multiple"
# 文件头魔数与 MIME 类型的对应关系，用于从字节推断输入图片类型
IMAGE_SIGNATURES = (
    (b"\x89PNG\r\n\x1a\n", "image/png"),
    (b"\xff\xd8\xff", "image/jpeg"),
    (b"GIF87a", "image/gif"),
    (b"GIF89a", "image/gif"),
)


def detect_image_mime_type(data: bytes) -> str | None:
    """
    按文件头魔数识别 PNG、JPEG、GIF、WebP，无法识别时返回 None
    """
    for signature, mime_type in IMAGE_SIGNATURES:
        if data.startswith(signature):
            return mime_type

    if data[:4] == b"RIFF" and data[8:12] == b"WEBP":
        return "image/webp"

    return None


class ImageInput(ContractModel):
    """
    图片生成的输入图片或蒙版，base64 加 mime_type 与 url 二选一
    """

    base64: str | None = None
    mime_type: str | None = None
    url: str | None = None

    @classmethod
    def from_bytes(cls, data: bytes, mime_type: str | None = None) -> "ImageInput":
        """
        从图片字节创建，未指定 mime_type 时按文件头识别，无法识别时报 CONFIG_INVALID
        """
        resolved_mime_type = mime_type or detect_image_mime_type(data)
        if resolved_mime_type is None:
            raise build_error(ErrorCategory.CONFIG_INVALID, "无法识别输入图片的 MIME 类型，请显式指定 mime_type")

        return cls(base64=base64_module.b64encode(data).decode("ascii"), mime_type=resolved_mime_type)

    @classmethod
    def from_file(cls, path: str | os.PathLike[str], mime_type: str | None = None) -> "ImageInput":
        """
        从图片文件创建，未指定 mime_type 时依次按文件头与扩展名识别
        """
        data = Path(path).read_bytes()
        resolved_mime_type = mime_type or detect_image_mime_type(data) or mimetypes.guess_type(str(path))[0]
        return cls.from_bytes(data, resolved_mime_type)


class GeneratedImage(ContractModel):
    """
    生成的图片，data 为图片字节，序列化为契约 JSON 时输出 base64
    """

    data: bytes
    mime_type: str
    url: str | None = None
    revised_prompt: str | None = None

    @field_serializer("data", when_used="json")
    def serialize_data(self, data: bytes) -> str:
        return base64_module.b64encode(data).decode("ascii")

    def save(self, path: str | os.PathLike[str]) -> None:
        """
        把图片字节写入文件
        """
        Path(path).write_bytes(self.data)


class ImageRequest(ContractModel):
    """
    统一的图片生成请求，images 有值时为图生图
    """

    provider: str
    model: str | None = None
    prompt: str
    images: list[ImageInput] | None = None
    mask: ImageInput | None = None
    n: int | None = None
    size: str | None = None
    aspect_ratio: str | None = None
    image_size: str | None = None
    quality: str | None = None
    output_format: str | None = None
    output_compression: int | None = None
    background: str | None = None
    partial_images: int | None = None
    provider_options: dict[str, Any] | None = None
    timeout_seconds: float | None = None
    include_raw_response: bool | None = None
    trace_id: str | None = None
    request_id: str | None = None
    metadata: dict[str, str] | None = None


class ImageResponse(ContractModel):
    """
    统一的图片生成响应
    """

    provider: str
    model: str | None = None
    id: str | None = None
    images: list[GeneratedImage]
    text: str
    usage: Usage
    trace_id: str
    request_id: str | None = None
    raw_response: dict[str, Any] | list[Any] | None = None


class ImageEvent(ContractModel):
    """
    流式图片生成事件基类
    """

    type: str
    trace_id: str
    sequence: int
    provider: str


class ImageStartedEvent(ImageEvent):
    """
    流的第一个事件
    """

    type: Literal["started"] = "started"
    model: str | None = None
    id: str | None = None


class ImagePartialEvent(ImageEvent):
    """
    厂商返回的部分图片
    """

    type: Literal["partial_image"] = "partial_image"
    image_index: int
    partial_index: int
    data: bytes
    mime_type: str

    @field_serializer("data", when_used="json")
    def serialize_data(self, data: bytes) -> str:
        return base64_module.b64encode(data).decode("ascii")


class ImageGeneratedEvent(ImageEvent):
    """
    单张图片生成完成
    """

    type: Literal["image_completed"] = "image_completed"
    image_index: int
    image: GeneratedImage


class ImageUsageEvent(ImageEvent):
    """
    用量事件，紧挨在 completed 之前
    """

    type: Literal["usage"] = "usage"
    usage: Usage


class ImageCompletedEvent(ImageEvent):
    """
    成功终止事件
    """

    type: Literal["completed"] = "completed"
    response: ImageResponse


class ImageErrorEvent(ImageEvent):
    """
    失败终止事件
    """

    type: Literal["error"] = "error"
    error: ErrorInfo


FEATURE_EMBEDDINGS = "embeddings"
EmbeddingTaskType = Literal["retrieval_query", "retrieval_document", "semantic_similarity", "classification", "clustering"]


class EmbeddingRequest(ContractModel):
    """
    统一的 embedding 请求，inputs 每条文本对应一个向量
    """

    provider: str
    model: str | None = None
    inputs: list[str] | None = None
    dimensions: int | None = None
    task_type: EmbeddingTaskType | None = None
    provider_options: dict[str, Any] | None = None
    timeout_seconds: float | None = None
    trace_id: str | None = None


class Embedding(ContractModel):
    """
    单条输入的向量，index 为该输入在 inputs 中的下标
    """

    index: int
    vector: list[float]


class EmbeddingUsage(ContractModel):
    """
    embedding 用量，厂商未返回时 input_tokens 为 None
    """

    input_tokens: int | None = None


class EmbeddingResponse(ContractModel):
    """
    统一的 embedding 响应，embeddings 按 inputs 顺序排列
    """

    provider: str
    model: str
    embeddings: list[Embedding]
    usage: EmbeddingUsage
    trace_id: str
    request_id: str | None = None
