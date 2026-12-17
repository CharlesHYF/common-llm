# -*- coding: utf-8 -*-
"""
EmbeddingClient 抽象接口与 OpenAI、Gemini embedding 共用的校验、参数合并、错误处理与日志流程
创建日期：2026-11-30
修改日期：2026-12-17
"""
import asyncio
import time
from abc import ABC, abstractmethod
from dataclasses import dataclass
from typing import Any, get_args

from common_llm.core.errors import CommonLlmError, ErrorCategory, build_error
from common_llm.core.ids import IdFactory, resolve_trace_id
from common_llm.core.model_client import BaseModelClient
from common_llm.core.model_support import merge_provider_options
from common_llm.core.settings import ProviderSettings
from common_llm.core.types import FEATURE_EMBEDDINGS, EmbeddingRequest, EmbeddingResponse, EmbeddingTaskType
from common_llm.observability.logging import log_model_call

# 运行时校验 taskType 取值，覆盖跳过 pydantic 校验构造的请求
EMBEDDING_TASK_TYPES = get_args(EmbeddingTaskType)


@dataclass
class EmbeddingCallContext:
    """
    单次 embedding 调用在适配层内部使用的已校验参数
    """

    request: EmbeddingRequest
    model: str
    inputs: list[str]
    trace_id: str
    timeout_seconds: float
    extra_body: dict[str, Any]


def build_vector_count_error(provider: str, message: str) -> CommonLlmError:
    """
    厂商返回的向量数量或下标与 inputs 不符时报 PROVIDER_ERROR，不可重试
    """
    return build_error(ErrorCategory.PROVIDER_ERROR, message, provider=provider, retriable=False)


class EmbeddingClient(ABC):
    """
    单个 Provider 实例的 embedding 接口
    """

    @property
    @abstractmethod
    def name(self) -> str:
        """
        Provider 实例名
        """

    @abstractmethod
    async def embed(self, request: EmbeddingRequest) -> EmbeddingResponse:
        """
        计算 inputs 的向量，失败时抛出 CommonLlmError
        """

    def supports(self, feature: str) -> bool:
        """
        查询是否支持指定能力，只有 embeddings 返回 True
        """
        return feature == FEATURE_EMBEDDINGS

    @abstractmethod
    def native_client(self) -> Any:
        """
        获取底层官方 SDK 客户端，与同名 ModelClient 共用
        """

    @abstractmethod
    async def close(self) -> None:
        """
        等待进行中的请求结束，SDK 客户端由同名 ModelClient 关闭
        """


class BaseEmbeddingClient(EmbeddingClient):
    """
    embedding 适配层基类，统一处理公共校验、参数合并、错误映射与日志
    """

    mapped_option_keys: tuple[str, ...] = ()
    # 当前 Provider 不支持的请求字段，传入时报 SDK_UNSUPPORTED_FEATURE
    unsupported_fields: tuple[str, ...] = ()

    def __init__(self, settings: ProviderSettings, model_client: BaseModelClient, trace_id_factory: IdFactory | None = None) -> None:
        self.settings = settings
        self.model_client = model_client
        self._trace_id_factory = trace_id_factory
        self._active_requests = 0
        self._idle_event = asyncio.Event()
        self._idle_event.set()
        self._is_closed = False

    @property
    def name(self) -> str:
        return self.settings.name

    def native_client(self) -> Any:
        return self.model_client.native_client()

    @abstractmethod
    async def invoke_embed(self, context: EmbeddingCallContext) -> EmbeddingResponse:
        """
        完成一次厂商调用并映射响应
        """

    def map_exception(self, error: Exception) -> CommonLlmError:
        """
        复用同名 ModelClient 的错误映射
        """
        return self.model_client.map_exception(error)

    def validate_inputs(self, request: EmbeddingRequest) -> list[str]:
        """
        校验 inputs 至少 1 条且每条为非空字符串，只含空白的字符串原样保留
        """
        if not request.inputs:
            raise build_error(ErrorCategory.CONFIG_INVALID, "inputs 至少包含 1 条文本", provider=self.name)

        inputs: list[str] = []
        for input_text in request.inputs:
            if not isinstance(input_text, str) or input_text == "":
                raise build_error(ErrorCategory.CONFIG_INVALID, "inputs 中的每条文本都不能为 null 或空字符串", provider=self.name)

            inputs.append(input_text)

        return inputs

    def build_context(self, request: EmbeddingRequest) -> EmbeddingCallContext:
        """
        按公共校验、providerOptions 冲突、Provider 专有字段的顺序校验请求并组装调用上下文
        """
        if self._is_closed:
            raise build_error(ErrorCategory.CONFIG_INVALID, f"provider {self.name} 已关闭", provider=self.name)

        if request.provider != self.name:
            raise build_error(ErrorCategory.CONFIG_INVALID, f"请求的 provider {request.provider} 与客户端 {self.name} 不一致", provider=self.name)

        inputs = self.validate_inputs(request)
        if request.task_type is not None and request.task_type not in EMBEDDING_TASK_TYPES:
            raise build_error(ErrorCategory.CONFIG_INVALID, f"taskType 不支持取值 {request.task_type}", provider=self.name)

        if request.dimensions is not None and request.dimensions < 1:
            raise build_error(ErrorCategory.CONFIG_INVALID, "dimensions 必须大于等于 1", provider=self.name)

        model = request.model or self.settings.default_embedding_model
        if not model:
            raise build_error(ErrorCategory.CONFIG_INVALID, f"请求未指定 model，且 provider {self.name} 未配置 default_embedding_model", provider=self.name)

        # 配置级 native_options 面向模型调用，embedding 请求只透传请求级 providerOptions
        extra_body = merge_provider_options({}, request.provider_options, self.mapped_option_keys, self.name)
        for field_name in self.unsupported_fields:
            if getattr(request, field_name) is not None:
                raise build_error(ErrorCategory.SDK_UNSUPPORTED_FEATURE, f"provider {self.name} 的 embedding 不支持 {field_name}", provider=self.name)

        return EmbeddingCallContext(
            request=request,
            model=model,
            inputs=inputs,
            trace_id=resolve_trace_id(request.trace_id, self._trace_id_factory),
            timeout_seconds=request.timeout_seconds or self.settings.timeout_seconds,
            extra_body=extra_body,
        )

    def _enter_request(self) -> None:
        self._active_requests += 1
        self._idle_event.clear()

    def _leave_request(self) -> None:
        self._active_requests -= 1
        if self._active_requests == 0:
            self._idle_event.set()

    async def embed(self, request: EmbeddingRequest) -> EmbeddingResponse:
        started_at = time.monotonic()
        context = self.build_context(request)
        self._enter_request()
        category: str | None = None
        usage: dict[str, Any] | None = None
        try:
            response = await self.invoke_embed(context)
            usage = response.usage.to_contract_dict()
            return response
        except CommonLlmError as error:
            category = error.category.value
            raise
        except Exception as error:
            mapped = self.map_exception(error)
            category = mapped.category.value
            raise mapped from error
        finally:
            self._leave_request()
            duration_ms = (time.monotonic() - started_at) * 1000
            log_model_call(provider=self.name, model=context.model, duration_ms=duration_ms, trace_id=context.trace_id, category=category, usage=usage)

    def begin_close(self) -> None:
        self._is_closed = True

    async def close(self) -> None:
        self.begin_close()
        await self._idle_event.wait()
