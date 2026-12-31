# -*- coding: utf-8 -*-
"""
描述模型目录的来源、版本、别名和厂商声明的能力
创建日期：2026-12-31
修改日期：2026-12-31
"""
from pydantic import Field

from common_llm.core.contract import ContractModel


class ModelInfo(ContractModel):
    """
    用具体版本标识模型，未知档位与明确不支持分别表示为 None 和空列表
    """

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
    max_input_tokens: int | None = None
    max_output_tokens: int | None = None
    selectable_efforts: list[str] | None = None


class ModelCatalog(ContractModel):
    """
    一次查询得到的目录和当前应用的设置
    """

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
            if model.declared_efforts is None:
                continue

            model.selectable_efforts = []
            for effort in model.declared_efforts:
                if effort in allowed:
                    model.selectable_efforts.append(effort)

        return self
