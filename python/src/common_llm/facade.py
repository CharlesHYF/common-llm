# -*- coding: utf-8 -*-
"""
CommonLlm 门面：按配置装配模型客户端与 Agent 客户端，并按请求路由
创建日期：2026-11-16
修改日期：2026-12-31
"""
import asyncio
import time
from collections.abc import AsyncIterator, Awaitable, Mapping
from typing import Any

from common_llm.agents.claude_code.catalog import list_claude_models
from common_llm.agents.claude_code.client import ClaudeCodeAgentClient
from common_llm.agents.codex.client import CodexAgentClient
from common_llm.config.loader import ConfigProvider, ConfigResolver, build_agent_settings, build_provider_settings
from common_llm.config.models import CommonLlmConfig
from common_llm.core.agent_client import AgentClient, BaseAgentClient
from common_llm.core.catalog import DEFAULT_CATALOG_OPTIONS, CatalogOptions, ModelCatalog
from common_llm.core.discovery import CodexProbe, list_api_models, list_codex_models
from common_llm.core.embedding_client import BaseEmbeddingClient, EmbeddingClient
from common_llm.core.errors import CommonLlmError, ErrorCategory, build_error, build_error_info
from common_llm.core.ids import IdFactory, resolve_trace_id
from common_llm.core.image_client import BaseImageClient, ImageClient, ImageEventSequencer
from common_llm.core.model_client import BaseModelClient, ModelClient
from common_llm.core.model_support import ModelEventSequencer
from common_llm.core.quota import QuotaSnapshot, QuotaWatch
from common_llm.core.settings import ProviderSettings
from common_llm.core.types import (
    FEATURE_EMBEDDINGS,
    AgentCapability,
    EmbeddingRequest,
    EmbeddingResponse,
    ImageEvent,
    ImageRequest,
    ImageResponse,
    ModelErrorEvent,
    ModelEvent,
    ModelRequest,
    ModelResponse,
    ProviderCapability,
)
from common_llm.observability.logging import apply_log_level
from common_llm.providers.anthropic.client import AnthropicModelClient
from common_llm.providers.gemini.client import GeminiModelClient
from common_llm.providers.gemini.embeddings import GeminiEmbeddingClient
from common_llm.providers.gemini.images import GeminiImageClient
from common_llm.providers.openai.client import create_openai_client
from common_llm.providers.openai.embeddings import OpenAiEmbeddingClient
from common_llm.providers.openai.images import OpenAiImagesClient, OpenAiResponsesImageClient


class CommonLlm:
    """
    业务层统一入口，持有当前配置下已启用的全部客户端
    """

    def __init__(
        self,
        resolver: ConfigResolver,
        config: CommonLlmConfig,
        *,
        run_id_factory: IdFactory | None = None,
        trace_id_factory: IdFactory | None = None,
    ) -> None:
        self._resolver = resolver
        self._run_id_factory = run_id_factory
        self._trace_id_factory = trace_id_factory
        self._is_closed = False
        self._config = config
        self._retired_providers: set[ImageClient | ModelClient | EmbeddingClient] = set()
        self._retired_agents: set[AgentClient] = set()
        self._close_lock = asyncio.Lock()
        self._refreshes: dict[tuple[int, str, str, str, CatalogOptions], asyncio.Task[ModelCatalog]] = {}
        self._waiters: dict[asyncio.Task[ModelCatalog], int] = {}
        self._released_clients: set[AgentClient | ModelClient | ImageClient | EmbeddingClient] = set()
        self._retry_agents: set[AgentClient] = set()
        self._retire_errors: list[Exception] = []
        self._retire_tasks: set[asyncio.Task[None]] = set()
        self._models, self._images, self._embeddings, self._agents = self.build_clients(config)
        apply_log_level(config.common.log_level)

    @classmethod
    def create(
        cls,
        config_provider: ConfigProvider | None = None,
        *,
        config_path: str | None = None,
        overrides: Mapping[str, Any] | None = None,
        run_id_factory: IdFactory | None = None,
        trace_id_factory: IdFactory | None = None,
    ) -> "CommonLlm":
        """
        加载配置并创建客户端；未传 config_path 时依次查找 COMMON_LLM_CONFIG 与当前目录的 common-llm.yaml
        """
        resolver = ConfigResolver(config_path=config_path, config_provider=config_provider, overrides=overrides)
        return cls(resolver, resolver.resolve(), run_id_factory=run_id_factory, trace_id_factory=trace_id_factory)

    @property
    def config(self) -> CommonLlmConfig:
        return self._config

    def build_clients(
        self,
        config: CommonLlmConfig,
    ) -> tuple[dict[str, ModelClient], dict[str, ImageClient], dict[str, EmbeddingClient], dict[str, AgentClient]]:
        """
        为已启用的 Provider 与 Agent 创建客户端，图片与 embedding 客户端复用同名模型客户端的 SDK 客户端
        """
        models: dict[str, ModelClient] = {}
        images: dict[str, ImageClient] = {}
        embeddings: dict[str, EmbeddingClient] = {}
        for name, provider in config.providers.items():
            if not provider.enabled:
                continue

            settings = build_provider_settings(config, name)
            model_client: BaseModelClient
            if settings.provider_type == "openai":
                model_client = create_openai_client(settings, self._trace_id_factory)
            elif settings.provider_type == "anthropic":
                model_client = AnthropicModelClient(settings, self._trace_id_factory)
            else:
                model_client = GeminiModelClient(settings, self._trace_id_factory)

            models[name] = model_client
            image_client = self.build_image_client(settings, model_client)
            if image_client is not None:
                images[name] = image_client

            embedding_client = self.build_embedding_client(settings, model_client)
            if embedding_client is not None:
                embeddings[name] = embedding_client

        agents: dict[str, AgentClient] = {}
        for agent_name, agent in config.agents.items():
            if not agent.enabled:
                continue

            agent_settings = build_agent_settings(config, agent_name)
            if agent_name == "claude_code":
                agents[agent_name] = ClaudeCodeAgentClient(agent_settings, run_id_factory=self._run_id_factory, trace_id_factory=self._trace_id_factory)
            else:
                agents[agent_name] = CodexAgentClient(agent_settings, run_id_factory=self._run_id_factory, trace_id_factory=self._trace_id_factory)

        return models, images, embeddings, agents

    def build_image_client(self, settings: ProviderSettings, model_client: BaseModelClient) -> BaseImageClient | None:
        """
        OpenAI 按 image_api 选择路径，Gemini 使用 generateContent，Anthropic 不支持图片生成
        """
        if settings.provider_type == "openai" and settings.image_api == "responses":
            return OpenAiResponsesImageClient(settings, model_client, self._trace_id_factory)

        if settings.provider_type == "openai":
            return OpenAiImagesClient(settings, model_client, self._trace_id_factory)

        if settings.provider_type == "gemini":
            return GeminiImageClient(settings, model_client, self._trace_id_factory)

        return None

    def build_embedding_client(self, settings: ProviderSettings, model_client: BaseModelClient) -> BaseEmbeddingClient | None:
        """
        OpenAI 不区分 api 都调用 embeddings.create，Gemini 调用 embed_content，Anthropic 不支持 embedding
        """
        if settings.provider_type == "openai":
            return OpenAiEmbeddingClient(settings, model_client, self._trace_id_factory)

        if settings.provider_type == "gemini":
            return GeminiEmbeddingClient(settings, model_client, self._trace_id_factory)

        return None

    def model(self, provider: str) -> ModelClient:
        """
        获取 ModelClient，未启用或未配置时报 CONFIG_INVALID
        """
        client = self._models.get(provider)
        if client is None:
            raise build_error(ErrorCategory.CONFIG_INVALID, f"provider {provider} 未配置或未启用", provider=provider)

        return client

    def image(self, provider: str) -> ImageClient:
        """
        获取 ImageClient，Provider 不支持图片生成时报 SDK_UNSUPPORTED_FEATURE，未启用或未配置时报 CONFIG_INVALID
        """
        client = self._images.get(provider)
        if client is not None:
            return client

        if provider in self._models:
            raise build_error(ErrorCategory.SDK_UNSUPPORTED_FEATURE, f"provider {provider} 不支持图片生成", provider=provider)

        raise build_error(ErrorCategory.CONFIG_INVALID, f"provider {provider} 未配置或未启用", provider=provider)

    def embedding(self, provider: str) -> EmbeddingClient:
        """
        获取 EmbeddingClient，Provider 不支持 embedding 时报 SDK_UNSUPPORTED_FEATURE，未启用或未配置时报 CONFIG_INVALID
        """
        client = self._embeddings.get(provider)
        if client is not None:
            return client

        if provider in self._models:
            raise build_error(ErrorCategory.SDK_UNSUPPORTED_FEATURE, f"provider {provider} 不支持 embedding", provider=provider)

        raise build_error(ErrorCategory.CONFIG_INVALID, f"provider {provider} 未配置或未启用", provider=provider)

    def agent(self, name: str) -> AgentClient:
        """
        获取 AgentClient，未启用或未配置时报 CONFIG_INVALID
        """
        client = self._agents.get(name)
        if client is None:
            raise build_error(ErrorCategory.CONFIG_INVALID, f"agent {name} 未配置或未启用", provider=name)

        return client

    async def generate(self, request: ModelRequest) -> ModelResponse:
        """
        按 request.provider 路由到对应 ModelClient 完成非流式生成
        """
        return await self.model(request.provider).generate(request)

    async def stream(self, request: ModelRequest) -> AsyncIterator[ModelEvent]:
        """
        按 request.provider 路由到对应 ModelClient 完成流式生成，provider 不存在时返回 error 事件
        """
        try:
            client = self.model(request.provider)
        except CommonLlmError as error:
            trace_id = resolve_trace_id(request.trace_id, self._trace_id_factory)
            failure: ModelErrorEvent = ModelEventSequencer(request.provider, trace_id).error(error.info)
            yield failure
            return

        async for event in client.stream(request):
            yield event

    async def generate_image(self, request: ImageRequest) -> ImageResponse:
        """
        按 request.provider 路由到对应 ImageClient 生成图片，失败时抛出 CommonLlmError
        """
        return await self.image(request.provider).generate(request)

    async def stream_image(self, request: ImageRequest) -> AsyncIterator[ImageEvent]:
        """
        按 request.provider 路由到对应 ImageClient 流式生成图片，Provider 不可用时返回 error 事件
        """
        try:
            client = self.image(request.provider)
        except CommonLlmError as error:
            trace_id = resolve_trace_id(request.trace_id, self._trace_id_factory)
            yield ImageEventSequencer(request.provider, trace_id).error(error.info)
            return

        async for event in client.stream(request):
            yield event

    async def embed(self, request: EmbeddingRequest) -> EmbeddingResponse:
        """
        按 request.provider 路由到对应 EmbeddingClient 计算向量，失败时抛出 CommonLlmError
        """
        return await self.embedding(request.provider).embed(request)

    async def list_models(self, source_type: str, provider: str, *, scope: str = "isolated", options: CatalogOptions = DEFAULT_CATALOG_OPTIONS) -> ModelCatalog:
        """
        查询指定来源的模型，只有显式选择 current_account 才读取用户配置
        """
        if self._is_closed or scope not in ("isolated", "current_account"):
            raise build_error(ErrorCategory.CONFIG_INVALID, "客户端已关闭或目录作用域无效", provider=provider)

        options.validate(source_type, provider)
        config = self._config
        if source_type == "api":
            self.model(provider)
            result = await list_api_models(build_provider_settings(config, provider), scope, options)
        elif source_type == "cli" and provider in ("claude_code", "codex"):
            self.agent(provider)
            agent = config.agents[provider]
            if options.timeout_seconds is not None:
                agent = agent.model_copy(update={"timeout_seconds": options.timeout_seconds})

            if provider == "codex":
                result = await list_codex_models(agent, scope, options)
            else:
                result = await list_claude_models(agent, scope)
        else:
            raise build_error(ErrorCategory.SDK_UNSUPPORTED_FEATURE, "当前来源不支持模型目录查询", provider=provider)

        if config is not self._config or self._is_closed:
            raise build_error(ErrorCategory.CONFIG_INVALID, "模型查询期间配置已失效", provider=provider)

        protocol = config.providers[provider].type if source_type == "api" else ""
        if options.source and options.source != result.source:
            raise build_error(ErrorCategory.CONFIG_INVALID, "未取得指定目录来源", provider=provider)

        result._origin = self.model(provider).origin if source_type == "api" else self.agent(provider).origin
        result.observed_at = int(time.time())
        return result.resolve_efforts(protocol or "")

    def is_catalog_current(self, catalog: ModelCatalog) -> bool:
        client = self._models.get(catalog.provider) if catalog.source_type == "api" else self._agents.get(catalog.provider)
        return not self._is_closed and client is not None and client.origin == catalog._origin

    async def refresh_models(self, source_type: str, provider: str, *, scope: str = "isolated", options: CatalogOptions = DEFAULT_CATALOG_OPTIONS) -> ModelCatalog:
        """
        同一配置下并发刷新共享一次查询，最后一位调用者取消时结束探测
        """
        config = self._config
        options.validate(source_type, provider)
        key = (id(config), source_type, provider, scope, options)
        task = self._refreshes.get(key)
        if task is None or task.done():
            task = asyncio.create_task(self.list_models(source_type, provider, scope=scope, options=options))
            self._refreshes[key] = task

        self._waiters[task] = self._waiters.get(task, 0) + 1
        try:
            result = await asyncio.shield(task)
            if self._config is not config or self._is_closed:
                raise build_error(ErrorCategory.CONFIG_INVALID, "模型刷新配置已失效", provider=provider)

            return result.model_copy(deep=True)
        finally:
            self._waiters[task] -= 1
            if not self._waiters[task]:
                del self._waiters[task]
                if self._refreshes.get(key) is task:
                    del self._refreshes[key]

                if not task.done():
                    task.cancel()
                    await asyncio.gather(task, return_exceptions=True)

    def watch_quota(self, provider: str) -> QuotaWatch:
        self.agent(provider)
        config = self._config
        return QuotaWatch(provider, lambda: not self._is_closed and config is self._config)

    async def get_quota(self, source_type: str, provider: str, *, scope: str = "isolated") -> QuotaSnapshot:
        if self._is_closed or scope not in ("isolated", "current_account") or source_type not in ("cli", "api"):
            raise build_error(ErrorCategory.CONFIG_INVALID, "客户端已关闭或额度作用域无效", provider=provider)

        if source_type == "api":
            self.model(provider)
            return QuotaSnapshot(provider=provider, source_type="api")

        watch = self.watch_quota(provider)
        config = self._config.agents[provider]
        if provider == "codex" and scope == "current_account" and config.auth_mode == "cli_existing_session":
            try:
                async with asyncio.timeout(min(config.timeout_seconds, 15)), CodexProbe(config, scope) as probe:
                    watch.observe(await probe.call("account/rateLimits/read", {}))
            except TimeoutError as error:
                raise build_error(ErrorCategory.TIMEOUT, "额度查询超时", provider=provider) from error
            except (ValueError, OSError, asyncio.IncompleteReadError):
                raise build_error(ErrorCategory.CLI_PROTOCOL_ERROR, "Codex 额度查询未返回有效响应", provider=provider) from None

        return watch.snapshot

    refresh_quota = get_quota

    async def list_quotas(self, scope: str = "isolated") -> list[QuotaSnapshot]:
        config = self._config
        results: list[QuotaSnapshot] = []
        for kind, clients in (("api", self._models), ("cli", self._agents)):
            for name in clients:
                try:
                    results.append(await self.get_quota(kind, name, scope=scope))
                except CommonLlmError as error:
                    results.append(QuotaSnapshot(provider=name, source_type=kind, status="unavailable", error=error.info.category.value))

        if config is not self._config or self._is_closed:
            raise build_error(ErrorCategory.CONFIG_INVALID, "额度查询配置已失效")

        return results

    async def list_models_all(self, scope: str = "isolated") -> list[ModelCatalog]:
        config = self._config
        results: list[ModelCatalog] = []
        for kind, clients in (("api", self._models), ("cli", self._agents)):
            for name in clients:
                try:
                    results.append(await self.list_models(kind, name, scope=scope))
                except CommonLlmError as error:
                    results.append(ModelCatalog(
                        provider=name, source_type=kind, source="unavailable", scope=scope, status="unavailable", models=[], warnings=[error.info.category.value],
                    ))

        if self._config is not config or self._is_closed:
            raise build_error(ErrorCategory.CONFIG_INVALID, "模型查询期间配置已失效")

        return results

    def list_providers(self) -> list[ProviderCapability]:
        """
        返回已启用 Provider 的能力，包含模型调用、图片生成与 embedding 三部分
        """
        capabilities: list[ProviderCapability] = []
        for name, client in self._models.items():
            capability = client.capability()
            image_client = self._images.get(name)
            if image_client is not None:
                for feature in image_client.capability().features:
                    capability.features.append(feature)

            if name in self._embeddings:
                capability.features.append(FEATURE_EMBEDDINGS)

            capabilities.append(capability)

        return capabilities

    async def list_agents(self) -> list[AgentCapability]:
        """
        返回已启用 Agent 的能力，会触发运行时探测
        """
        capabilities: list[AgentCapability] = []
        for client in self._agents.values():
            capabilities.append(await client.capabilities())

        return capabilities

    async def reload(self) -> None:
        """
        重新加载全部配置来源，失败时保留旧配置并抛出 CONFIG_INVALID；成功后重建客户端，旧客户端在请求结束后关闭
        """
        if self._is_closed:
            raise build_error(ErrorCategory.CONFIG_INVALID, "客户端已关闭")

        try:
            new_config = self._resolver.resolve()
        except CommonLlmError as error:
            info = build_error_info(ErrorCategory.CONFIG_INVALID, f"配置刷新失败，继续使用旧配置：{error.info.message}")
            raise CommonLlmError(info) from error

        new_models, new_images, new_embeddings, new_agents = self.build_clients(new_config)
        old_models = self._models
        old_images = self._images
        old_embeddings = self._embeddings
        old_agents = self._agents
        self._config = new_config
        self._models = new_models
        self._images = new_images
        self._embeddings = new_embeddings
        self._agents = new_agents
        apply_log_level(new_config.common.log_level)
        for agent in old_agents.values():
            if isinstance(agent, BaseAgentClient):
                agent.retire()

            self._retired_agents.add(agent)

        self._retired_providers.update(old_images.values())
        self._retired_providers.update(old_models.values())
        self._retired_providers.update(old_embeddings.values())
        retire_task = asyncio.create_task(self.retire_clients(old_models, old_images, old_embeddings, old_agents))
        self._retire_tasks.add(retire_task)
        retire_task.add_done_callback(self._retire_tasks.discard)

    async def retire_clients(
        self,
        models: dict[str, ModelClient],
        images: dict[str, ImageClient],
        embeddings: dict[str, EmbeddingClient],
        agents: dict[str, AgentClient],
    ) -> None:
        """
        等待旧客户端上进行中的请求与 run 结束后关闭
        """
        for agent_client in agents.values():
            if isinstance(agent_client, BaseAgentClient):
                await agent_client.wait_until_idle()

            if agent_client in self._retired_agents:
                await self._close_agent(agent_client, self._retire_errors)

        for image_client in images.values():
            await self._close_when_idle(image_client)

        for embedding_client in embeddings.values():
            await self._close_when_idle(embedding_client)

        for model_client in models.values():
            await self._close_when_idle(model_client)

    async def _close_agent(self, agent: AgentClient, errors: list[Exception]) -> None:
        self._retired_agents.discard(agent)
        self._retry_agents.discard(agent)
        is_released = False
        try:
            is_released = await self._collect_close_error(agent.close(), errors)
        finally:
            if not is_released:
                self._retry_agents.add(agent)

    async def _close_when_idle(self, client: ModelClient | ImageClient | EmbeddingClient) -> None:
        if isinstance(client, (BaseImageClient, BaseModelClient)):
            await client.wait_until_idle()

        if client in self._retired_providers:
            if await self._collect_close_error(client.close(), self._retire_errors):
                self._retired_providers.discard(client)

    @staticmethod
    async def _collect_close_error(operation: Awaitable[None], errors: list[Exception]) -> bool:
        try:
            await operation
        except Exception as error:
            errors.append(error)
            return False

        return True

    async def close(self) -> None:
        """
        释放全部 SDK 客户端、子进程与连接
        """
        async with self._close_lock:
            await self._close_clients()

    async def _close_current(self, client: AgentClient | ModelClient | ImageClient | EmbeddingClient, errors: list[Exception]) -> None:
        if client not in self._released_clients and await self._collect_close_error(client.close(), errors):
            self._released_clients.add(client)

    async def _close_clients(self) -> None:
        self._is_closed = True
        # 等待任一客户端清理前，先停止全部客户端接收任务。
        clients = (
            *self._agents.values(),
            *self._retired_agents,
            *self._models.values(),
            *self._images.values(),
            *self._embeddings.values(),
            *self._retired_providers,
        )
        for client in clients:
            if isinstance(client, (BaseAgentClient, BaseImageClient, BaseModelClient, BaseEmbeddingClient)):
                client.begin_close()

        errors: list[Exception] = []
        # 只移除当前正在关闭的客户端，取消后仍可重试剩余客户端。
        for agent_client in self._retired_agents | self._retry_agents:
            if agent_client in self._retired_agents or agent_client in self._retry_agents:
                await self._close_agent(agent_client, errors)

        # 终止未读完的旧流，等待原清理任务按图片、向量、模型的顺序释放共享连接。
        for client in tuple(self._retired_providers):
            if isinstance(client, (BaseImageClient, BaseModelClient)):
                await self._collect_close_error(client.close_streams(), errors)

        for task in list(self._retire_tasks):
            await self._collect_close_error(asyncio.shield(task), errors)

        errors.extend(self._retire_errors)
        self._retire_errors.clear()
        for agent_client in self._agents.values():
            await self._close_current(agent_client, errors)

        # 旧客户端关闭失败时保留引用，后续调用 close 时可以重新清理。
        for previous in tuple(self._retired_providers):
            if await self._collect_close_error(previous.close(), errors):
                self._retired_providers.discard(previous)

        for image_client in self._images.values():
            await self._close_current(image_client, errors)

        for embedding_client in self._embeddings.values():
            await self._close_current(embedding_client, errors)

        for model_client in self._models.values():
            await self._close_current(model_client, errors)

        if len(errors) == 1:
            raise errors[0]

        if errors:
            raise ExceptionGroup("关闭客户端失败", errors)
