# -*- coding: utf-8 -*-
"""
ModelClient 抽象接口与各 Provider 共用的调用流程
创建日期：2026-11-16
修改日期：2026-12-31
"""
import asyncio
import time
from abc import ABC, abstractmethod
from collections.abc import AsyncGenerator, AsyncIterator, Callable
from contextlib import aclosing
from typing import Any, Generic, TypeVar
from uuid import uuid4

from common_llm.core.errors import CommonLlmError, ErrorCategory, build_error, build_error_info
from common_llm.core.ids import IdFactory, resolve_trace_id
from common_llm.core.model_support import (
    ModelCallContext,
    ModelEventSequencer,
    has_cache_control,
    has_reasoning_options,
    merge_provider_options,
    resolve_model_name,
    validate_model_request,
)
from common_llm.core.settings import ProviderSettings
from common_llm.core.types import FEATURE_PROMPT_CACHING, ModelCompletedEvent, ModelEvent, ModelRequest, ModelResponse, ProviderCapability
from common_llm.observability.logging import log_model_call

StreamEvent = TypeVar("StreamEvent")


class StreamRegistry(Generic[StreamEvent]):
    """
    跟踪流及当前读取操作，关闭时无需等待调用方继续迭代。
    """

    def __init__(self) -> None:
        self._readers: dict[AsyncGenerator[StreamEvent, None], asyncio.Future[StreamEvent] | None] = {}

    async def iterate(self, source: AsyncGenerator[StreamEvent, None], build_cancelled: Callable[[StreamEvent | None], StreamEvent | None]) -> AsyncGenerator[StreamEvent, None]:
        """
        读取流事件，客户端关闭时按最后一个已发出的事件判断是否补发取消事件，保证流有终止事件
        """
        self._readers[source] = None
        last_event: StreamEvent | None = None
        try:
            while True:
                if source not in self._readers:
                    cancelled_event = build_cancelled(last_event)
                    if cancelled_event is not None:
                        yield cancelled_event

                    return

                reader = asyncio.ensure_future(anext(source))
                self._readers[source] = reader
                try:
                    event = await reader
                except StopAsyncIteration:
                    return
                except asyncio.CancelledError:
                    if source in self._readers:
                        raise

                    continue

                if source not in self._readers:
                    continue

                self._readers[source] = None
                last_event = event
                yield event
        finally:
            if source in self._readers:
                del self._readers[source]
                await source.aclose()

    async def close(self) -> None:
        readers = self._readers
        self._readers = {}
        pending = []
        for reader in readers.values():
            if reader is not None:
                reader.cancel()
                pending.append(reader)

        if pending:
            await asyncio.gather(*pending, return_exceptions=True)

        for source in readers:
            await source.aclose()


class ModelClient(ABC):
    """
    单个 Provider 实例的模型调用接口
    """

    origin: str

    @property
    @abstractmethod
    def name(self) -> str:
        """
        Provider 实例名
        """

    @abstractmethod
    async def generate(self, request: ModelRequest) -> ModelResponse:
        """
        非流式生成，失败时抛出 CommonLlmError
        """

    @abstractmethod
    def stream(self, request: ModelRequest) -> AsyncIterator[ModelEvent]:
        """
        流式生成，错误以 error 终止事件返回
        """

    @abstractmethod
    def capability(self) -> ProviderCapability:
        """
        获取实际支持的能力集合
        """

    def supports(self, feature: str) -> bool:
        """
        查询是否支持指定能力，未知能力返回 False
        """
        return feature in self.capability().features

    @abstractmethod
    def native_client(self) -> Any:
        """
        获取底层官方 SDK 客户端
        """

    @abstractmethod
    async def close(self) -> None:
        """
        等待进行中的请求结束后释放 SDK 客户端
        """


class BaseModelClient(ModelClient):
    """
    Provider 适配层基类，统一处理校验、参数合并、错误映射、日志与流终止事件
    """

    mapped_option_keys: tuple[str, ...] = ()
    # 只在请求设置了 reasoning 时才算已映射字段的顶层参数名
    reasoning_option_keys: tuple[str, ...] = ()
    features: tuple[str, ...] = ()

    def __init__(self, settings: ProviderSettings, trace_id_factory: IdFactory | None = None) -> None:
        self.origin = uuid4().hex
        self.settings = settings
        self._trace_id_factory = trace_id_factory
        self._active_requests = 0
        self._idle_event = asyncio.Event()
        self._idle_event.set()
        self._is_closed = False
        self._streams = StreamRegistry[ModelEvent]()

    @property
    def name(self) -> str:
        return self.settings.name

    def capability(self) -> ProviderCapability:
        return ProviderCapability(provider=self.settings.name, features=list(self.features))

    def bind_response(self, response: ModelResponse) -> None:
        response._origin = self.origin
        response._protocol = self.settings.api if self.settings.provider_type == "openai" else self.settings.provider_type

    def build_context(self, request: ModelRequest) -> ModelCallContext:
        """
        校验请求并组装调用上下文
        """
        if self._is_closed:
            raise build_error(ErrorCategory.CONFIG_INVALID, f"provider {self.name} 已关闭", provider=self.name)

        validate_model_request(request, self.name)
        for message in request.messages:
            if message._origin and message._origin != self.origin:
                raise build_error(ErrorCategory.CONFIG_INVALID, "续传消息来自不同的配置实例", provider=self.name)

        reasoning = request.reasoning
        if reasoning is not None:
            is_responses = self.settings.provider_type == "openai" and self.settings.api == "responses"
            if reasoning.ultracode is not None or reasoning.summary_mode == "none" or (reasoning.summary_mode and not is_responses):
                raise build_error(ErrorCategory.CONFIG_INVALID, "该协议不支持请求的思考选项", provider=self.name)

            if reasoning.effort in ("ultra", "persistent") or (
                self.settings.provider_type == "gemini" and reasoning.effort in ("xhigh", "max")
            ):
                raise build_error(ErrorCategory.CONFIG_INVALID, "该协议不支持请求的思考档位", provider=self.name)

        model = resolve_model_name(request, self.settings.default_model, self.name)
        if request.model_info is not None:
            request.model_info.validate_selection(self.name, "api", model, reasoning.effort if reasoning else None, self.origin)

        extra_body = self.merge_options(request)
        if request.model_info is not None:
            request.model_info.validate_native_tier(extra_body, self.name)

        tier = reasoning.resolve_tier(self.settings.provider_type, request.model_info, self.name) if reasoning else None
        if tier:
            field = {"gemini": "serviceTier", "anthropic": "speed"}.get(self.settings.provider_type, "service_tier")
            if field in extra_body or (field != "speed" and ("service_tier" in extra_body or "serviceTier" in extra_body)):
                raise build_error(ErrorCategory.CONFIG_INVALID, "服务等级与原生选项冲突", provider=self.name)

            extra_body[field] = tier

        # 公共校验之后、Provider 映射之前拦截未声明 prompt_caching 能力的 Provider
        if not self.supports(FEATURE_PROMPT_CACHING) and has_cache_control(request):
            raise build_error(ErrorCategory.SDK_UNSUPPORTED_FEATURE, f"provider {self.name} 不支持 cacheControl", provider=self.name)

        timeout_seconds = request.timeout_seconds or self.settings.timeout_seconds
        trace_id = resolve_trace_id(request.trace_id, self._trace_id_factory)
        return ModelCallContext(request=request, model=model, trace_id=trace_id, timeout_seconds=timeout_seconds, extra_body=extra_body)

    def merge_options(self, request: ModelRequest) -> dict[str, Any]:
        """
        合并原生参数并做重名校验，子类可覆盖以处理厂商特殊键
        """
        return merge_provider_options(self.settings.native_options, request.provider_options, self.resolve_mapped_keys(request), self.name)

    def resolve_mapped_keys(self, request: ModelRequest) -> tuple[str, ...]:
        """
        获取本次请求的已映射参数名，请求设置了 reasoning 时加入思考参数名
        """
        if has_reasoning_options(request.reasoning):
            return self.mapped_option_keys + self.reasoning_option_keys

        return self.mapped_option_keys

    @abstractmethod
    async def invoke_generate(self, context: ModelCallContext) -> ModelResponse:
        """
        调用 SDK 完成非流式请求并映射响应
        """

    @abstractmethod
    def invoke_stream(self, context: ModelCallContext, sequencer: ModelEventSequencer) -> AsyncGenerator[ModelEvent, None]:
        """
        调用 SDK 完成流式请求并逐个产生事件，必须以 completed 结束
        """

    @abstractmethod
    def map_exception(self, error: Exception) -> CommonLlmError:
        """
        把 SDK 异常映射为 CommonLlmError
        """

    def _enter_request(self) -> None:
        self._active_requests += 1
        self._idle_event.clear()

    def _leave_request(self) -> None:
        self._active_requests -= 1
        if self._active_requests == 0:
            self._idle_event.set()

    def _requested_tier(self, context: ModelCallContext) -> str | None:
        key = {"anthropic": "speed", "gemini": "serviceTier"}.get(self.settings.provider_type, "service_tier")
        value = context.extra_body.get(key)
        return value if isinstance(value, str) else None

    async def generate(self, request: ModelRequest) -> ModelResponse:
        started_at = time.monotonic()
        context = self.build_context(request)
        self._enter_request()
        category: str | None = None
        usage: dict[str, Any] | None = None
        try:
            response = await self.invoke_generate(context)
            self.bind_response(response)
            response.execution.requested_service_tier = self._requested_tier(context)
            usage = response.usage.to_contract_dict()
            return response
        except CommonLlmError as error:
            error.info.execution.requested_service_tier = self._requested_tier(context)
            category = error.category.value
            raise
        except Exception as error:
            mapped = self.map_exception(error)
            mapped.info.execution.requested_service_tier = self._requested_tier(context)
            category = mapped.category.value
            raise mapped from error
        finally:
            self._leave_request()
            duration_ms = (time.monotonic() - started_at) * 1000
            log_model_call(provider=self.name, model=context.model, duration_ms=duration_ms, trace_id=context.trace_id, category=category, usage=usage)

    def stream(self, request: ModelRequest) -> AsyncGenerator[ModelEvent, None]:
        trace_id = resolve_trace_id(request.trace_id, self._trace_id_factory)
        sequencer = ModelEventSequencer(self.name, trace_id)

        def build_cancelled(last_event: ModelEvent | None) -> ModelEvent | None:
            if sequencer.is_terminated:
                return None

            return sequencer.error(build_error_info(ErrorCategory.CANCELLED, "客户端已关闭，流被取消", provider=self.name))

        return self._streams.iterate(self._stream(request, trace_id, sequencer), build_cancelled)

    async def _stream(self, request: ModelRequest, trace_id: str, sequencer: ModelEventSequencer) -> AsyncGenerator[ModelEvent, None]:
        started_at = time.monotonic()
        try:
            context = self.build_context(request.model_copy(update={"trace_id": trace_id}))
        except CommonLlmError as error:
            yield sequencer.error(error.info)
            return

        self._enter_request()
        category: str | None = None
        try:
            sequencer.execution.requested_service_tier = self._requested_tier(context)
            async with aclosing(self.invoke_stream(context, sequencer)) as events:
                async for event in events:
                    if isinstance(event, ModelCompletedEvent):
                        self.bind_response(event.response)

                    yield event
                    if sequencer.is_terminated:
                        return

            if not sequencer.is_terminated:
                info = build_error_info(ErrorCategory.PROVIDER_ERROR, "流在收到完成事件之前结束", provider=self.name, retriable=True)
                category = info.category.value
                yield sequencer.error(info)
        except CommonLlmError as error:
            category = error.category.value
            if not sequencer.is_terminated:
                yield sequencer.error(error.info)
        except Exception as error:
            mapped = self.map_exception(error)
            category = mapped.category.value
            if not sequencer.is_terminated:
                yield sequencer.error(mapped.info)
        finally:
            self._leave_request()
            duration_ms = (time.monotonic() - started_at) * 1000
            log_model_call(provider=self.name, model=context.model, duration_ms=duration_ms, trace_id=trace_id, category=category, usage=None)

    async def wait_until_idle(self) -> None:
        await self._idle_event.wait()

    def begin_close(self) -> None:
        self._is_closed = True

    async def close_streams(self) -> None:
        await self._streams.close()

    async def close(self) -> None:
        self.begin_close()
        await self.close_streams()
        await self._idle_event.wait()
        await self.close_native_client()

    @abstractmethod
    async def close_native_client(self) -> None:
        """
        关闭底层 SDK 客户端
        """
