// 校验 Agent 思考参数及其与模型目录和原生选项之间的冲突
// 创建日期：2026-12-31
// 修改日期：2026-12-31

package core

import "slices"

func (request *AgentRequest) ValidateAgentReasoning(config map[string]any) error {
	reasoning := request.Reasoning
	if reasoning == nil {
		return nil
	}
	if err := validateReasoning(reasoning, request.Agent); err != nil {
		return err
	}

	effort := string(reasoning.Effort)
	isClaude := request.Agent == AgentClaudeCode
	if model := request.ModelInfo; model != nil {
		if request.Model != model.ID && !slices.Contains(model.Aliases, request.Model) {
			return NewError(CategoryConfigInvalid, "目录模型与请求不一致", request.Agent)
		}

		for _, levels := range [][]string{model.DeclaredEfforts, model.SelectableEfforts} {
			if levels != nil && effort != "" && !slices.Contains(levels, effort) {
				return NewError(CategoryConfigInvalid, "模型不支持请求的思考档位", request.Agent)
			}
		}
	}

	if isClaude {
		if reasoning.SummaryMode != "" || slices.Contains([]string{"none", "minimal", "ultra", "persistent"}, effort) || (reasoning.Ultracode != nil && *reasoning.Ultracode && effort != "xhigh") {
			return NewError(CategoryConfigInvalid, "Claude Code 思考参数无效", request.Agent)
		}
	} else if reasoning.BudgetTokens != nil || reasoning.Ultracode != nil {
		return NewError(CategoryConfigInvalid, "Codex 不支持该思考参数", request.Agent)
	}

	reserved := []string{}
	if effort != "" || reasoning.BudgetTokens != nil {
		reserved = append(reserved, "effort", "effortLevel", "modelReasoningEffort", "model_reasoning_effort", "thinking", "max_thinking_tokens", "max-thinking-tokens")
	}

	if reasoning.Ultracode != nil {
		reserved = append(reserved, "settings", "ultracode")
	}

	if reasoning.SummaryMode != "" || (reasoning.IncludeContent && !isClaude) {
		reserved = append(reserved, "summary", "model_reasoning_summary")
	}

	options := MergeProviderOptions(config, request.NativeOptions)
	for _, values := range []any{options, options["turn"], options["config"], options["settings"]} {
		if entries, ok := values.(map[string]any); ok && len(FindConflictingKeys(entries, reserved)) > 0 {
			return NewError(CategoryConfigInvalid, "思考参数与原生选项冲突", request.Agent)
		}
	}
	return nil
}
