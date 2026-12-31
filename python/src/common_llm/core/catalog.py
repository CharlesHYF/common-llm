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
