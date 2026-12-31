# -*- coding: utf-8 -*-
"""
校验 Agent 思考参数以及目录声明和原生参数之间的冲突
创建日期：2026-12-31
修改日期：2026-12-31
"""
from typing import Any

from common_llm.core.errors import ErrorCategory, build_error
from common_llm.core.model_support import validate_reasoning
from common_llm.core.types import AgentRequest


def validate_agent_reasoning(request: AgentRequest, options: dict[str, Any], origin: str | None = None) -> None:
    reasoning = request.reasoning
    if request.model_info is not None:
        request.model_info.validate_selection(request.agent, "cli", request.model, reasoning.effort if reasoning else None, origin)
        request.model_info.validate_native_tier(options, request.agent)

    if reasoning is None:
        return

    validate_reasoning(reasoning, request.agent)
    effort = reasoning.effort
    is_claude = request.agent == "claude_code"
    if is_claude:
        if reasoning.summary_mode or effort in ("none", "minimal", "ultra", "persistent") or (reasoning.ultracode and effort != "xhigh"):
            raise build_error(ErrorCategory.CONFIG_INVALID, "Claude Code 思考参数无效", provider=request.agent)
    elif reasoning.budget_tokens is not None or reasoning.ultracode is not None:
        raise build_error(ErrorCategory.CONFIG_INVALID, "Codex 不支持该思考参数", provider=request.agent)

    reasoning.resolve_tier(request.agent, request.model_info, request.agent)
    reserved: set[str] = set()
    if reasoning.fast is not None or reasoning.service_tier is not None:
        reserved.update(("service_tier", "serviceTier", "serviceTierForTurn", "fastMode", "fast_mode", "settings"))

    if effort or reasoning.budget_tokens:
        reserved.update(("effort", "effortLevel", "modelReasoningEffort", "model_reasoning_effort", "thinking", "max_thinking_tokens"))

    if reasoning.ultracode is not None:
        reserved.update(("settings", "ultracode"))

    if reasoning.summary_mode or (reasoning.include_content and not is_claude):
        reserved.update(("summary", "model_reasoning_summary"))

    for values in (options, options.get("turn"), options.get("config"), options.get("settings"), options.get("extra_args")):
        if isinstance(values, dict) and reserved.intersection(values):
            raise build_error(ErrorCategory.CONFIG_INVALID, "思考参数与原生选项冲突", provider=request.agent)
