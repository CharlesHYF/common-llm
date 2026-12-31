// 限定 Codex 单轮图片输入和工具提案，校验模型返回的工具名称与参数
// 创建日期：2026-12-31
// 修改日期：2026-12-31

package agentruntime

import (
	"encoding/base64"
	"encoding/json"
	"slices"
	"strconv"
	"strings"

	"github.com/CharlesHYF/common-llm/golang/core"
)

func (run *restrictedRun) buildTurn() error {
	request := run.request
	var flags map[string]bool
	if request.ModelInfo != nil {
		flags = request.ModelInfo.Capabilities
	}
	canUseTools, declared := flags["tools"]
	if (len(request.Tools)+len(request.Images) > 0 && (request.Agent != core.AgentCodex || request.ExecutionMode != "ephemeral")) || (len(request.Tools) > 0 && declared && !canUseTools) || (len(request.Images) > 0 && !flags["vision"]) {
		return core.NewError(core.CategorySDKUnsupportedFeature, "当前模式或模型未开放所选能力", request.Agent)
	}

	conflict := core.NewError(core.CategoryConfigInvalid, "工具定义或图片输入不符合受限模式要求", request.Agent)
	inputs := []any{map[string]any{
		"type":          "text",
		"text":          request.Prompt,
		"text_elements": []any{},
	}}
	remaining := 4194304
	for _, image := range request.Images {
		if image.Type != core.PartImage || image.URL != "" || (image.MimeType != "image/png" && image.MimeType != "image/jpeg") || image.Base64 == "" || len(image.Base64) > 5592408 {
			return conflict
		}

		decoded, err := base64.StdEncoding.Strict().DecodeString(image.Base64)
		remaining -= len(decoded)
		if err != nil || remaining < 0 || base64.StdEncoding.EncodeToString(decoded) != image.Base64 {
			return conflict
		}

		inputs = append(inputs, map[string]any{
			"type": "image",
			"url":  "data:" + image.MimeType + ";base64," + image.Base64,
		})
	}

	run.turnParams = map[string]any{"input": inputs}
	if len(request.Tools) == 0 {
		return nil
	}

	for _, tool := range request.Tools {
		if strings.TrimSpace(tool.Name) == "" || slices.Contains(run.names, tool.Name) || tool.Parameters["type"] != "object" || tool.CacheControl != nil {
			return conflict
		}
		run.names = append(run.names, tool.Name)
	}

	definitions, err := json.Marshal(request.Tools)
	if err != nil {
		return conflict
	}

	run.turnParams["outputSchema"] = map[string]any{
		"type":                 "object",
		"additionalProperties": false,
		"required":             []string{"text", "proposals"},
		"properties": map[string]any{
			"text": map[string]any{"type": "string"},
			"proposals": map[string]any{
				"type":        "array",
				"description": "仅提议调用，直接回答时返回空数组。可选工具 " + string(definitions),
				"items": map[string]any{
					"type":                 "object",
					"additionalProperties": false,
					"required":             []string{"name", "arguments"},
					"properties": map[string]any{
						"name":      map[string]any{"type": "string", "enum": run.names},
						"arguments": map[string]any{"type": "string", "description": "符合工具参数定义的 JSON 对象字符串"},
					},
				},
			},
		},
	}
	return nil
}

func (run *restrictedRun) parseProposals(turnID string) error {
	var reply map[string]any
	if !core.IsValidToolArguments(run.text) || json.Unmarshal([]byte(run.text), &reply) != nil || len(reply) != 2 {
		return run.invalid()
	}

	text, hasText := reply["text"].(string)
	proposals, ok := reply["proposals"].([]any)
	if !hasText || !ok || len(proposals) > 1024 {
		return run.invalid()
	}

	var calls []core.ToolCall
	for index, raw := range proposals {
		proposal, _ := raw.(map[string]any)
		name, _ := proposal["name"].(string)
		arguments, _ := proposal["arguments"].(string)
		if len(proposal) != 2 || !slices.Contains(run.names, name) || !core.IsValidToolArguments(arguments) {
			return run.invalid()
		}

		calls = append(calls, core.ToolCall{
			ID:        turnID + "-" + strconv.Itoa(index),
			Name:      name,
			Arguments: arguments,
			IDSource:  "local",
		})
	}
	run.text = text
	run.calls = calls
	return nil
}
