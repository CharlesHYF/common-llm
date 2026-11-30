// 把统一模型请求映射为 Anthropic Messages API 参数
// 创建日期：2026-11-16
// 修改日期：2026-11-30

package anthropic

import (
	"encoding/json"
	"strings"

	sdk "github.com/anthropics/anthropic-sdk-go/v2"

	"github.com/CharlesHYF/common-llm/golang/core"
)

// pdfMimeType Anthropic 三种文件来源都接受的类型
const pdfMimeType = "application/pdf"

// plainTextMimeType Anthropic 只在 fileId 来源时接受的纯文本类型
const plainTextMimeType = "text/plain"

// buildParams system 消息映射为 system，tool 消息映射为 user 消息中的 tool_result 块
func buildParams(request *core.ModelRequest, model string, maxTokens int64) (sdk.MessageNewParams, error) {
	params := sdk.MessageNewParams{
		Model:     model,
		MaxTokens: maxTokens,
	}

	systemTexts := []string{}

	for _, message := range request.Messages {
		switch message.Role {
		case core.RoleSystem:
			systemTexts = append(systemTexts, joinTextParts(message.Content))
		case core.RoleUser:
			params.Messages = append(params.Messages, sdk.MessageParam{
				OfUser: &sdk.UserMessageParam{Content: buildUserBlocks(message.Content)},
			})
		case core.RoleAssistant:
			blocks, err := buildAssistantBlocks(message.Content)
			if err != nil {
				return params, err
			}

			params.Messages = append(params.Messages, sdk.MessageParam{
				OfAssistant: &sdk.AssistantMessageParam{Content: blocks},
			})
		case core.RoleTool:
			params.Messages = append(params.Messages, sdk.MessageParam{
				OfUser: &sdk.UserMessageParam{Content: buildToolResultBlocks(message.Content)},
			})
		}
	}

	if hasSystemCacheControl(request.Messages) {
		params.System = buildSystemBlocks(request.Messages)
	} else if len(systemTexts) > 0 {
		params.System = []sdk.TextBlockParam{{Text: strings.Join(systemTexts, "\n")}}
	}

	for _, tool := range request.Tools {
		params.Tools = append(params.Tools, sdk.ToolUnionParam{OfTool: buildTool(tool)})
	}

	if request.ToolChoice != nil {
		params.ToolChoice = buildToolChoice(request.ToolChoice)
	}

	if request.ResponseFormat != nil && request.ResponseFormat.Type == core.ResponseFormatJSONSchema {
		params.OutputConfig = sdk.OutputConfigParam{
			Format: sdk.JSONOutputFormatParam{Schema: request.ResponseFormat.Schema},
		}
	}

	if !request.Reasoning.IsEmpty() {
		applyReasoning(&params, request.Reasoning)
	}

	return params, nil
}

// hasSystemCacheControl 判断 system 消息的 text 片段中是否设置了缓存断点
func hasSystemCacheControl(messages []core.Message) bool {
	for _, message := range messages {
		if message.Role != core.RoleSystem {
			continue
		}

		for _, part := range message.Content {
			if part.Type == core.PartText && part.CacheControl != nil {
				return true
			}
		}
	}

	return false
}

// buildSystemBlocks 按消息顺序与片段顺序把每个 system text 片段映射为一个 text 块，块之间不插入分隔符
func buildSystemBlocks(messages []core.Message) []sdk.TextBlockParam {
	blocks := []sdk.TextBlockParam{}

	for _, message := range messages {
		if message.Role != core.RoleSystem {
			continue
		}

		for _, part := range message.Content {
			if part.Type != core.PartText {
				continue
			}

			blocks = append(blocks, sdk.TextBlockParam{
				Text:         part.Text,
				CacheControl: buildCacheControl(part.CacheControl),
			})
		}
	}

	return blocks
}

// validateSystemCacheControl system 只接受 text 块，带缓存断点的非 text 片段报 SDK_UNSUPPORTED_FEATURE
func validateSystemCacheControl(messages []core.Message, provider string) error {
	for _, message := range messages {
		if message.Role != core.RoleSystem {
			continue
		}

		for _, part := range message.Content {
			if part.Type != core.PartText && part.CacheControl != nil {
				return core.NewUnsupportedCacheControlError("Anthropic system 只接受 text 块，不支持 "+string(part.Type)+" 片段", provider)
			}
		}
	}

	return nil
}

// buildCacheControl 映射缓存断点，nil 返回零值使 SDK 不发送 cache_control，ttl 为空时不发送 ttl
func buildCacheControl(cacheControl *core.CacheControl) sdk.CacheControlEphemeralParam {
	if cacheControl == nil {
		return sdk.CacheControlEphemeralParam{}
	}

	param := sdk.NewCacheControlEphemeralParam()
	param.TTL = sdk.CacheControlEphemeralTTL(cacheControl.TTL)

	return param
}

// applyReasoning 映射思考参数：none 关闭思考，low、medium、high 写入 output_config.effort，budgetTokens 开启固定预算思考
func applyReasoning(params *sdk.MessageNewParams, reasoning *core.Reasoning) {
	switch reasoning.Effort {
	case core.ReasoningEffortNone:
		params.Thinking = sdk.ThinkingConfigParamUnion{OfDisabled: &sdk.ThinkingConfigDisabledParam{}}
	case core.ReasoningEffortLow, core.ReasoningEffortMedium, core.ReasoningEffortHigh:
		params.OutputConfig.Effort = sdk.OutputConfigEffort(reasoning.Effort)
	}

	if reasoning.BudgetTokens != nil {
		enabled := &sdk.ThinkingConfigEnabledParam{BudgetTokens: *reasoning.BudgetTokens}

		if reasoning.IncludeContent {
			enabled.Display = sdk.ThinkingConfigEnabledDisplaySummarized
		}

		params.Thinking = sdk.ThinkingConfigParamUnion{OfEnabled: enabled}
		return
	}

	// 没有 thinking 对象时要求返回思考摘要需开启 adaptive thinking
	if reasoning.IncludeContent {
		params.Thinking = sdk.ThinkingConfigParamUnion{
			OfAdaptive: &sdk.ThinkingConfigAdaptiveParam{Display: sdk.ThinkingConfigAdaptiveDisplaySummarized},
		}
	}
}

// buildUserBlocks 映射文本、图片与文档块
func buildUserBlocks(parts []core.ContentPart) []sdk.ContentBlockParamUnion {
	blocks := []sdk.ContentBlockParamUnion{}

	for _, part := range parts {
		if part.Type == core.PartText {
			blocks = append(blocks, buildTextBlock(part))
			continue
		}

		if part.Type == core.PartFile {
			blocks = append(blocks, sdk.ContentBlockParamUnion{OfDocument: buildDocumentBlock(part)})
			continue
		}

		if part.Type != core.PartImage {
			continue
		}

		source := sdk.ImageBlockParamSourceUnion{}
		if part.URL != "" {
			source.OfURL = &sdk.URLImageSourceParam{URL: part.URL}
		} else {
			source.OfBase64 = &sdk.Base64ImageSourceParam{
				Data:      part.Base64,
				MediaType: sdk.Base64ImageSourceMediaType(part.MimeType),
			}
		}

		blocks = append(blocks, sdk.ContentBlockParamUnion{
			OfImage: &sdk.ImageBlockParam{
				Source:       source,
				CacheControl: buildCacheControl(part.CacheControl),
			},
		})
	}

	return blocks
}

// buildTextBlock 映射 user 与 assistant 消息中的 text 块
func buildTextBlock(part core.ContentPart) sdk.ContentBlockParamUnion {
	return sdk.ContentBlockParamUnion{
		OfText: &sdk.TextBlockParam{
			Text:         part.Text,
			CacheControl: buildCacheControl(part.CacheControl),
		},
	}
}

// buildDocumentBlock 映射 document 块，filename 不映射为 title；mimeType 已在预检中校验
func buildDocumentBlock(part core.ContentPart) *sdk.DocumentBlockParam {
	source := sdk.DocumentBlockParamSourceUnion{}

	if part.Base64 != "" {
		source.OfBase64 = &sdk.Base64PDFSourceParam{Data: part.Base64}
	} else if part.URL != "" {
		source.OfURL = &sdk.URLPDFSourceParam{URL: part.URL}
	} else {
		source.OfFile = &sdk.FileDocumentSourceParam{FileID: part.FileID}
	}

	return &sdk.DocumentBlockParam{
		Source:       source,
		CacheControl: buildCacheControl(part.CacheControl),
	}
}

// validateFileParts base64 与 url 来源只接受 application/pdf，fileId 来源另接受 text/plain
func validateFileParts(messages []core.Message, provider string) error {
	for _, message := range messages {
		for _, part := range message.Content {
			if part.Type != core.PartFile || part.MimeType == pdfMimeType {
				continue
			}

			if part.FileID != "" && part.MimeType == plainTextMimeType {
				continue
			}

			return core.NewUnsupportedFileError("Anthropic 不支持该来源的 "+part.MimeType, provider)
		}
	}

	return nil
}

// buildAssistantBlocks 按片段顺序映射 assistant 文本、思考块与历史工具调用，工具参数解析为对象
func buildAssistantBlocks(parts []core.ContentPart) ([]sdk.ContentBlockParamUnion, error) {
	blocks := []sdk.ContentBlockParamUnion{}

	for _, part := range parts {
		if part.Type == core.PartText {
			blocks = append(blocks, buildTextBlock(part))
			continue
		}

		if part.Type == core.PartReasoning {
			// 回传思考块必须带签名，没有签名的片段跳过
			if part.Signature == nil {
				continue
			}

			blocks = append(blocks, buildThinkingBlock(part))
			continue
		}

		if part.Type != core.PartToolCall {
			continue
		}

		var input any = map[string]any{}
		if strings.TrimSpace(part.Arguments) != "" {
			if err := json.Unmarshal([]byte(part.Arguments), &input); err != nil {
				return nil, core.WrapError(core.CategoryConfigInvalid, "tool_call.arguments 不是合法 JSON："+part.ID, "", err)
			}
		}

		blocks = append(blocks, sdk.ContentBlockParamUnion{
			OfToolUse: &sdk.ToolUseBlockParam{
				ID:    part.ID,
				Name:  part.Name,
				Input: input,
			},
		})
	}

	return blocks, nil
}

// buildThinkingBlock 脱敏片段回传为 redacted_thinking，其余回传为带签名的 thinking 块
func buildThinkingBlock(part core.ContentPart) sdk.ContentBlockParamUnion {
	if part.Redacted {
		return sdk.ContentBlockParamUnion{OfRedactedThinking: &sdk.RedactedThinkingBlockParam{Data: *part.Signature}}
	}

	thinking := ""
	if part.ReasoningText != nil {
		thinking = *part.ReasoningText
	}

	return sdk.ContentBlockParamUnion{
		OfThinking: &sdk.ThinkingBlockParam{
			Thinking:  thinking,
			Signature: *part.Signature,
		},
	}
}

// buildToolResultBlocks 映射工具结果块
func buildToolResultBlocks(parts []core.ContentPart) []sdk.ContentBlockParamUnion {
	blocks := []sdk.ContentBlockParamUnion{}

	for _, part := range parts {
		if part.Type != core.PartToolResult {
			continue
		}

		toolResult := sdk.ToolResultBlockParam{
			ToolUseID: part.ToolCallID,
			Content: []sdk.ToolResultBlockParamContentUnion{
				{OfText: &sdk.TextBlockParam{Text: part.Content}},
			},
		}

		if part.IsError {
			toolResult.IsError = sdk.Bool(true)
		}

		blocks = append(blocks, sdk.ContentBlockParamUnion{OfToolResult: &toolResult})
	}

	return blocks
}

// buildTool 把 JSON Schema 拆为 properties、required 与其余字段
func buildTool(tool core.ToolDefinition) *sdk.ToolParam {
	schema := sdk.ToolInputSchemaParam{
		Properties:  tool.Parameters["properties"],
		ExtraFields: map[string]any{},
	}

	for key, value := range tool.Parameters {
		switch key {
		case "type", "properties":
			continue
		case "required":
			schema.Required = toStrings(value)
		default:
			schema.ExtraFields[key] = value
		}
	}

	toolParam := &sdk.ToolParam{
		Name:         tool.Name,
		InputSchema:  schema,
		CacheControl: buildCacheControl(tool.CacheControl),
	}

	if tool.Description != "" {
		toolParam.Description = sdk.String(tool.Description)
	}

	return toolParam
}

// buildToolChoice auto、none 直接映射，required 映射为 any，tool 映射为指定工具
func buildToolChoice(choice *core.ToolChoice) sdk.ToolChoiceUnionParam {
	switch choice.Type {
	case core.ToolChoiceNone:
		return sdk.ToolChoiceUnionParam{OfNone: &sdk.ToolChoiceNoneParam{}}
	case core.ToolChoiceRequired:
		return sdk.ToolChoiceUnionParam{OfAny: &sdk.ToolChoiceAnyParam{}}
	case core.ToolChoiceTool:
		return sdk.ToolChoiceUnionParam{OfTool: &sdk.ToolChoiceToolParam{Name: choice.Name}}
	default:
		return sdk.ToolChoiceUnionParam{OfAuto: &sdk.ToolChoiceAutoParam{}}
	}
}

// toStrings 把 JSON 数组转换为字符串切片，跳过非字符串元素
func toStrings(value any) []string {
	switch typed := value.(type) {
	case []string:
		return typed
	case []any:
		result := []string{}

		for _, element := range typed {
			text, isString := element.(string)
			if isString {
				result = append(result, text)
			}
		}

		return result
	default:
		return nil
	}
}

// joinTextParts 按顺序拼接消息中的文本片段
func joinTextParts(parts []core.ContentPart) string {
	var builder strings.Builder

	for _, part := range parts {
		if part.Type == core.PartText {
			builder.WriteString(part.Text)
		}
	}

	return builder.String()
}
