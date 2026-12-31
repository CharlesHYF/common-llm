# -*- coding: utf-8 -*-
"""
描述模型目录的来源、版本、别名和厂商声明的能力
创建日期：2026-12-31
修改日期：2026-12-31
"""
import math
from dataclasses import dataclass

from pydantic import Field, PrivateAttr

from common_llm.core.contract import ContractModel
from common_llm.core.errors import ErrorCategory, build_error


@dataclass(frozen=True)
class CatalogOptions:
    """
    限定目录来源、起始游标、单页数量与查询范围
    """

    source: str | None = None
    cursor: str | None = None
    limit: int | None = None
    max_pages: int = 64
    include_hidden: bool = False
    timeout_seconds: float | None = None
    max_response_bytes: int | None = None

    def validate(self, kind: str, provider: str) -> None:
        source = "models"
        if kind == "cli":
            source = "model/list" if provider == "codex" else "list_models"

        if self.source is not None and self.source != source:
            raise build_error(ErrorCategory.CONFIG_INVALID, "目录来源与提供商不符", provider=provider)

        if self.max_response_bytes is not None and (kind != "api" or type(self.max_response_bytes) is not int or not 1 <= self.max_response_bytes <= 4194304):
            raise build_error(ErrorCategory.CONFIG_INVALID, "目录响应字节上限无效", provider=provider)

        if self.limit is not None and (type(self.limit) is not int or not 1 <= self.limit <= 1000):
            raise build_error(ErrorCategory.CONFIG_INVALID, "目录单页数量无效", provider=provider)

        if type(self.max_pages) is not int or not 1 <= self.max_pages <= 64 or type(self.include_hidden) is not bool:
            raise build_error(ErrorCategory.CONFIG_INVALID, "目录分页选项无效", provider=provider)

        if self.cursor is not None and (not isinstance(self.cursor, str) or not self.cursor.strip()):
            raise build_error(ErrorCategory.CONFIG_INVALID, "目录游标无效", provider=provider)

        if self.timeout_seconds is not None and (
            type(self.timeout_seconds) not in (int, float) or not math.isfinite(self.timeout_seconds) or not 0 < self.timeout_seconds <= 86400
        ):
            raise build_error(ErrorCategory.CONFIG_INVALID, "目录超时无效", provider=provider)

        if source == "list_models" and (self.cursor or self.limit or self.include_hidden):
            raise build_error(ErrorCategory.CONFIG_INVALID, "Claude Code 不支持分页和隐藏项选项", provider=provider)


DEFAULT_CATALOG_OPTIONS = CatalogOptions()


class ModelInfo(ContractModel):
    """
    用具体版本标识模型，未知档位与明确不支持分别表示为 None 和空列表
    """

    _origin: str | None = PrivateAttr(default=None)
    allowed_efforts: list[str] | None = Field(default=None, exclude=True)
    provider: str | None = None
    source_type: str | None = None
    source: str | None = None
    requested_model: str | None = None
    resolved_id: str | None = None
    is_pinned: bool | None = None
    lifecycle: str | None = None
    version: str | None = None
    capabilities: dict[str, bool] = Field(default_factory=dict)
    id: str
    display_name: str
    description: str | None = None
    aliases: list[str] = Field(default_factory=list)
    is_default: bool = False
    declared_efforts: list[str] | None = None
    supports_fast_mode: bool | None = None
    supports_auto_mode: bool | None = None
    default_effort: str | None = None
    effort_descriptions: dict[str, str] = Field(default_factory=dict)
    service_tiers: list[str] = Field(default_factory=list)
    methods: list[str] = Field(default_factory=list)
    context_window_tokens: int | None = Field(default=None, exclude_if=lambda value: value is None)
    max_input_tokens: int | None = None
    max_output_tokens: int | None = None
    selectable_efforts: list[str] | None = None


    def is_fast_disabled(self) -> bool:
        return self.supports_fast_mode is False or self.capabilities.get("fast") is False

    def validate_native_tier(self, options: dict[str, object], provider: str) -> None:
        for values in (options, options.get("turn"), options.get("config"), options.get("settings"), options.get("extra_args")):
            if not isinstance(values, dict):
                continue

            for key in ("service_tier", "serviceTier", "serviceTierForTurn", "fastMode", "fast_mode", "speed"):
                value = values.get(key)
                if value in ("fast", "priority", True, "true") and (
                    self.is_fast_disabled() or (isinstance(value, str) and value != "true" and self.service_tiers and value not in self.service_tiers)
                ):
                    raise build_error(ErrorCategory.CONFIG_INVALID, "模型不支持原生快速参数", provider=provider)

    def validate_selection(self, provider: str, kind: str, name: str | None, effort: str | None, origin: str | None) -> None:
        if self.provider not in (None, provider) or self.source_type not in (None, kind) or (self.source and not self._origin) or (self._origin and self._origin != origin):
            raise build_error(ErrorCategory.CONFIG_INVALID, "模型能力来源或配置已失效", provider=provider)

        if name != self.id and name not in self.aliases and not (name == "default" and self.is_default):
            raise build_error(ErrorCategory.CONFIG_INVALID, "目录模型与请求不一致", provider=provider)

        for levels in (self.declared_efforts, self.selectable_efforts, self.allowed_efforts):
            if levels is not None and effort and effort not in levels:
                raise build_error(ErrorCategory.CONFIG_INVALID, "模型不支持请求的思考档位", provider=provider)


class ModelCatalog(ContractModel):
    """
    一次查询得到的目录和当前应用的设置
    """

    _origin: str | None = PrivateAttr(default=None)
    observed_at: int | None = Field(default=None, exclude=True)
    provider: str
    source_type: str
    source: str
    scope: str
    status: str
    models: list[ModelInfo]
    current_model: str | None = None
    current_effort: str | None = None
    ultracode: bool | None = None
    next_cursor: str | None = None
    warnings: list[str] = Field(default_factory=list)
    discarded_rows: int = Field(default=0, exclude_if=lambda value: value == 0)

    def get_model(self, name: str) -> ModelInfo | None:
        for model in self.models:
            if model.id == name or name in model.aliases or (name == "default" and model.is_default):
                return model

        return None

    def get_model_capabilities(self, name: str, allowed_efforts: list[str] | None = None) -> ModelInfo | None:
        model = self.get_model(name)
        if model is None:
            return None

        result = model.model_copy(deep=True)
        result.allowed_efforts = None if allowed_efforts is None else list(allowed_efforts)
        result.requested_model = name
        if name != result.id:
            result.is_pinned = False

        if allowed_efforts is not None and model.selectable_efforts is not None:
            result.selectable_efforts = []
            for level in model.selectable_efforts:
                if level in allowed_efforts:
                    result.selectable_efforts.append(level)

        return result

    def resolve_efforts(self, protocol: str = "") -> "ModelCatalog":
        allowed = {"low", "medium", "high", "xhigh", "max"}
        if self.provider == "codex" and self.source_type == "cli":
            allowed.update(("none", "minimal", "ultra", "persistent"))
        elif self.source_type == "api":
            allowed.add("none")
            if protocol != "anthropic":
                allowed.add("minimal")

            if protocol == "gemini":
                allowed.difference_update(("xhigh", "max"))

        for model in self.models:
            model._origin = self._origin
            model.provider = self.provider
            model.source_type = self.source_type
            model.source = self.source
            model.resolved_id = model.id
            model.requested_model = model.id
            if self.source == "list_models" and model.aliases:
                model.is_pinned = True

            if model.declared_efforts is None:
                continue

            model.selectable_efforts = []
            for effort in model.declared_efforts:
                if effort in allowed:
                    model.selectable_efforts.append(effort)

        return self
