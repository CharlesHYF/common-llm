// OpenAI Chat Completions 的请求组装、响应映射与流式事件映射
// 创建日期：2026-11-16
// 修改日期：2026-12-31

package openai

import (
	"context"
	"encoding/json"
	"math"
	"strings"

	sdk "github.com/openai/openai-go/v3"
	"github.com/openai/openai-go/v3/packages/respjson"
	"github.com/openai/openai-go/v3/shared"

	"github.com/CharlesHYF/common-llm/golang/core"
)

// chatMappedKeys Chat Completions 中由适配器映射的请求体字段，providerOptions 不得重名
var chatMappedKeys = []string{
	"model",
	"messages",
	"temperature",
	"max_completion_tokens",
	"tools",
	"tool_choice",
	"response_format",
	"stream",
	"stream_options",
}

// 校验原始值，避免 SDK 将布尔值、数组或对象转换为可用的文本。
func isValidChatHeader(raw string) bool {
	var fields struct {
		ID      *string           `json:"id"`
		Model   *string           `json:"model"`
		Choices []json.RawMessage `json:"choices"`
		Usage   map[string]any    `json:"usage"`
	}

	if json.Unmarshal([]byte(raw), &fields) != nil {
		return false
	}

	for _, choice := range fields.Choices {
		if string(choice) == "null" {
			return false
		}
	}

	return isValidChatCounts(fields.Usage, "prompt_tokens", "completion_tokens", "total_tokens") &&
		isValidChatCounts(fields.Usage["prompt_tokens_details"], "cached_tokens") &&
		isValidChatCounts(fields.Usage["completion_tokens_details"], "reasoning_tokens")
}

func isValidChatCounts(value any, names ...string) bool {
	if value == nil {
		return true
	}

	fields, valid := value.(map[string]any)
	if !valid {
		return false
	}

	for _, name := range names {
		count, valid := fields[name].(float64)
		if fields[name] != nil && (!valid || count < 0 || count > 9007199254740991 || math.Trunc(count) != count) {
			return false
		}
	}

	return true
}

func isValidChatChoice(raw string) bool {
	type messageFields struct {
		Content   *string `json:"content"`
		Reasoning *string `json:"reasoning_content"`
	}
	var fields struct {
		Index        *float64       `json:"index"`
		Message      *messageFields `json:"message"`
		Delta        *messageFields `json:"delta"`
		FinishReason *string        `json:"finish_reason"`
	}

	if !strings.HasPrefix(strings.TrimSpace(raw), "{") || json.Unmarshal([]byte(raw), &fields) != nil {
		return false
	}

	return fields.Index == nil || (*fields.Index >= 0 && *fields.Index <= math.MaxInt32 && math.Trunc(*fields.Index) == *fields.Index)
}

func isEmptyChatDelta(raw string) bool {
	if raw == "" {
		return true
	}

	var fields map[string]any
	if json.Unmarshal([]byte(raw), &fields) != nil {
		return false
	}

	for _, value := range fields {
		if value != nil && value != "" {
			return false
		}
	}

	return true
}

func isValidToolList(field respjson.Field) bool {
	raw := strings.TrimSpace(field.Raw())
	return raw == "" || raw == "null" || strings.HasPrefix(raw, "[")
}

// 校验原始字段类型，避免 SDK 将非字符串标识转换为同名字符串。
func isValidChatTool(raw string, isDelta bool) bool {
	var fields struct {
		ID       *string `json:"id"`
		Function struct {
			Name      *string `json:"name"`
			Arguments *string `json:"arguments"`
		} `json:"function"`
		Index json.RawMessage `json:"index"`
	}

	if !strings.HasPrefix(strings.TrimSpace(raw), "{") || json.Unmarshal([]byte(raw), &fields) != nil {
		return false
	}

	if !isDelta || len(fields.Index) == 0 {
		return true
	}

	var index float64
	return json.Unmarshal(fields.Index, &index) == nil && index >= 0 && index <= math.MaxInt32 && math.Trunc(index) == index
}

// chatReasoningKey 请求设置 reasoning 时由适配器映射的思考参数字段
const chatReasoningKey = "reasoning_effort"

// chatReasoningContentKey 兼容端点（如 DeepSeek）在消息与增量上返回思考文本的字段，SDK 没有对应类型字段
const chatReasoningContentKey = "reasoning_content"

// chatFileMimeType Chat Completions 文件输入唯一支持的类型
const chatFileMimeType = "application/pdf"

// buildChatParams 把统一请求映射为 Chat Completions 参数，system 消息保留为 system 角色
func buildChatParams(request *core.ModelRequest, model string, isStream bool) sdk.ChatCompletionNewParams {
	params := sdk.ChatCompletionNewParams{
		Model: model,
	}

	for _, message := range request.Messages {
		params.Messages = append(params.Messages, buildChatMessages(message)...)
	}

	if request.Temperature != nil {
		params.Temperature = sdk.Float(*request.Temperature)
	}

	if request.MaxOutputTokens != nil {
		params.MaxCompletionTokens = sdk.Int(*request.MaxOutputTokens)
	}

	for _, tool := range request.Tools {
		definition := shared.FunctionDefinitionParam{
			Name:       tool.Name,
			Parameters: tool.Parameters,
		}

		if tool.Description != "" {
			definition.Description = sdk.String(tool.Description)
		}

		params.Tools = append(params.Tools, sdk.ChatCompletionToolUnionParam{
			OfFunction: &sdk.ChatCompletionFunctionToolParam{Function: definition},
		})
	}

	if request.ToolChoice != nil {
		params.ToolChoice = buildChatToolChoice(request.ToolChoice)
	}

	if request.ResponseFormat != nil {
		params.ResponseFormat = buildChatResponseFormat(request.ResponseFormat)
	}

	if request.Reasoning != nil && request.Reasoning.Effort != "" {
		params.ReasoningEffort = shared.ReasoningEffort(request.Reasoning.Effort)
	}

	if isStream {
		params.StreamOptions = sdk.ChatCompletionStreamOptionsParam{IncludeUsage: sdk.Bool(true)}
	}

	return params
}

// buildChatMessages 把一条统一消息映射为 Chat Completions 消息，tool 消息按结果逐条展开
func buildChatMessages(message core.Message) []sdk.ChatCompletionMessageParamUnion {
	switch message.Role {
	case core.RoleSystem:
		systemText := joinTextParts(message.Content)

		// 没有非空文本的 system 消息不发送
		if systemText == "" {
			return nil
		}

		return []sdk.ChatCompletionMessageParamUnion{{
			OfSystem: &sdk.ChatCompletionSystemMessageParam{
				Content: sdk.ChatCompletionSystemMessageParamContentUnion{OfString: sdk.String(systemText)},
			},
		}}
	case core.RoleUser:
		parts := []sdk.ChatCompletionContentPartUnionParam{}

		for _, part := range message.Content {
			if part.Type == core.PartText {
				parts = append(parts, sdk.ChatCompletionContentPartUnionParam{
					OfText: &sdk.ChatCompletionContentPartTextParam{Text: part.Text},
				})
				continue
			}

			if part.Type == core.PartImage {
				parts = append(parts, sdk.ChatCompletionContentPartUnionParam{
					OfImageURL: &sdk.ChatCompletionContentPartImageParam{
						ImageURL: sdk.ChatCompletionContentPartImageImageURLParam{URL: buildImageURL(part)},
					},
				})
				continue
			}

			if part.Type == core.PartFile {
				parts = append(parts, sdk.ChatCompletionContentPartUnionParam{OfFile: buildChatFilePart(part)})
			}
		}

		return []sdk.ChatCompletionMessageParamUnion{{
			OfUser: &sdk.ChatCompletionUserMessageParam{
				Content: sdk.ChatCompletionUserMessageParamContentUnion{OfArrayOfContentParts: parts},
			},
		}}
	case core.RoleAssistant:
		assistant := sdk.ChatCompletionAssistantMessageParam{}
		text := joinTextParts(message.Content)

		if text != "" {
			assistant.Content = sdk.ChatCompletionAssistantMessageParamContentUnion{OfString: sdk.String(text)}
		}

		reasoningContent := joinReasoningTexts(message.Content)
		if reasoningContent != "" {
			assistant.SetExtraFields(map[string]any{chatReasoningContentKey: reasoningContent})
		}

		for _, part := range message.Content {
			if part.Type != core.PartToolCall {
				continue
			}

			assistant.ToolCalls = append(assistant.ToolCalls, sdk.ChatCompletionMessageToolCallUnionParam{
				OfFunction: &sdk.ChatCompletionMessageFunctionToolCallParam{
					ID: part.ID,
					Function: sdk.ChatCompletionMessageFunctionToolCallFunctionParam{
						Name:      part.Name,
						Arguments: part.Arguments,
					},
				},
			})
		}

		return []sdk.ChatCompletionMessageParamUnion{{OfAssistant: &assistant}}
	default:
		messages := []sdk.ChatCompletionMessageParamUnion{}

		for _, part := range message.Content {
			if part.Type != core.PartToolResult {
				continue
			}

			messages = append(messages, sdk.ChatCompletionMessageParamUnion{
				OfTool: &sdk.ChatCompletionToolMessageParam{
					ToolCallID: part.ToolCallID,
					Content:    sdk.ChatCompletionToolMessageParamContentUnion{OfString: sdk.String(part.Content)},
				},
			})
		}

		return messages
	}
}

// buildChatFilePart 映射 file 内容片段，filename 只在 base64 来源时发送；url 来源与空 filename 已在预检中拦截
func buildChatFilePart(part core.ContentPart) *sdk.ChatCompletionContentPartFileParam {
	file := sdk.ChatCompletionContentPartFileFileParam{}

	if part.Base64 != "" {
		file.FileData = sdk.String(buildFileDataURL(part))
		file.Filename = sdk.String(part.Filename)
	} else {
		file.FileID = sdk.String(part.FileID)
	}

	return &sdk.ChatCompletionContentPartFileParam{File: file}
}

// validateChatFileParts Chat Completions 不支持 url 来源，文件类型只接受 application/pdf
func validateChatFileParts(messages []core.Message, provider string) error {
	for _, message := range messages {
		for _, part := range message.Content {
			if part.Type != core.PartFile {
				continue
			}

			if part.URL != "" {
				return core.NewUnsupportedFileError("Chat Completions 不支持 url 来源", provider)
			}

			if part.MimeType != chatFileMimeType {
				return core.NewUnsupportedFileError("Chat Completions 只接受 "+chatFileMimeType+"，实际为 "+part.MimeType, provider)
			}
		}
	}

	return nil
}

// buildChatToolChoice 映射工具选择策略
func buildChatToolChoice(choice *core.ToolChoice) sdk.ChatCompletionToolChoiceOptionUnionParam {
	if choice.Type == core.ToolChoiceTool {
		return sdk.ChatCompletionToolChoiceOptionUnionParam{
			OfFunctionToolChoice: &sdk.ChatCompletionNamedToolChoiceParam{
				Function: sdk.ChatCompletionNamedToolChoiceFunctionParam{Name: choice.Name},
			},
		}
	}

	return sdk.ChatCompletionToolChoiceOptionUnionParam{OfAuto: sdk.String(string(choice.Type))}
}

// buildChatResponseFormat 映射输出格式，json_schema 映射为 response_format.json_schema
func buildChatResponseFormat(format *core.ResponseFormat) sdk.ChatCompletionNewParamsResponseFormatUnion {
	if format.Type != core.ResponseFormatJSONSchema {
		return sdk.ChatCompletionNewParamsResponseFormatUnion{OfText: &shared.ResponseFormatTextParam{}}
	}

	schema := shared.ResponseFormatJSONSchemaJSONSchemaParam{
		Name:   format.Name,
		Schema: format.Schema,
	}

	if format.Strict != nil {
		schema.Strict = sdk.Bool(*format.Strict)
	}

	return sdk.ChatCompletionNewParamsResponseFormatUnion{
		OfJSONSchema: &shared.ResponseFormatJSONSchemaParam{JSONSchema: schema},
	}
}

// generateChat 调用 chat.completions.New 并映射响应
func (c *Client) generateChat(ctx context.Context, request *core.ModelRequest, prepared *preparedRequest) (*core.ModelResponse, error) {
	params := buildChatParams(request, prepared.model, false)
	completion, err := c.native.Chat.Completions.New(ctx, params, prepared.callOptions...)

	if err != nil {
		return nil, c.mapError(ctx, err)
	}

	if len(completion.Choices) == 0 {
		return nil, core.NewError(core.CategoryProviderError, "Chat Completions 响应没有 choices", c.config.Name).WithRequestID(stringValue(prepared.requestID()))
	}

	choice := completion.Choices[0]
	if !isValidChatHeader(completion.RawJSON()) || !isValidChatChoice(choice.RawJSON()) {
		return nil, core.NewError(core.CategoryProviderError, "模型响应字段类型无效", c.config.Name).WithRequestID(stringValue(prepared.requestID()))
	}

	contentParts := []core.ContentPart{}
	reasoningContent := readExtraString(choice.Message.JSON.ExtraFields, chatReasoningContentKey)

	if reasoningContent != "" {
		contentParts = append(contentParts, core.ReasoningPart("", core.StringPtr(reasoningContent), nil, false))
	}

	if choice.Message.Content != "" {
		contentParts = append(contentParts, core.TextPart(choice.Message.Content))
	}

	assignedIDs := map[string]bool{}
	if !isValidToolList(choice.Message.JSON.ToolCalls) {
		return nil, core.NewError(core.CategoryProviderError, "工具调用列表无效", c.config.Name).WithRequestID(stringValue(prepared.requestID()))
	}

	for _, toolCall := range choice.Message.ToolCalls {
		if !isValidChatTool(toolCall.RawJSON(), false) || core.IsBlankToolField(toolCall.ID) || core.IsBlankToolField(toolCall.Function.Name) || assignedIDs[toolCall.ID] {
			return nil, core.NewError(core.CategoryProviderError, "工具调用标识重复或标识、名称为空", c.config.Name).WithRequestID(stringValue(prepared.requestID()))
		}

		assignedIDs[toolCall.ID] = true
		contentParts = append(contentParts, core.ToolCallPart(toolCall.ID, toolCall.Function.Name, toolCall.Function.Arguments))
	}

	usage := core.Usage{}
	if completion.JSON.Usage.Valid() {
		usage = mapChatUsage(completion.Usage)
	}

	response := core.BuildModelResponse(c.config.Name, core.NonEmptyStringPtr(completion.Model), core.NonEmptyStringPtr(completion.ID), contentParts, mapChatFinishReason(choice.FinishReason), core.NonEmptyStringPtr(choice.FinishReason), usage, prepared.traceID, prepared.requestID())
	response.Execution.RecordTier(string(completion.ServiceTier))

	if request.IncludeRawResponse {
		response.RawResponse = json.RawMessage(completion.RawJSON())
	}

	return response, nil
}

// chatToolAccumulator 流式工具调用的累积状态
type chatToolAccumulator struct {
	id        string
	name      string
	arguments string
}

// streamChat 调用 chat.completions.NewStreaming，首个 chunk 发 started，末尾 usage chunk 的 choices 为空
func (c *Client) streamChat(ctx context.Context, request *core.ModelRequest, prepared *preparedRequest, builder *core.ModelEventBuilder, yield func(core.ModelEvent) bool) {
	params := buildChatParams(request, prepared.model, true)
	stream := c.native.Chat.Completions.NewStreaming(ctx, params, prepared.callOptions...)
	builder.RequestID = prepared.requestID()
	defer stream.Close()

	hasStarted := false
	var model *string
	var responseID *string
	text := ""
	reasoningContent := ""
	assignedIDs := map[string]bool{}
	toolOrdinals := map[int64]int{}
	tools := []*chatToolAccumulator{}
	finishReason := ""
	var usage *core.Usage
	var actualTier string

	for stream.Next() {
		chunk := stream.Current()
		if !isValidChatHeader(chunk.RawJSON()) {
			yield(builder.ErrorEvent(core.NewError(core.CategoryProviderError, "模型响应头、用量或候选列表无效", c.config.Name).WithRequestID(stringValue(prepared.requestID()))))
			return
		}

		if !hasStarted {
			hasStarted = true
			model = core.NonEmptyStringPtr(chunk.Model)
			responseID = core.NonEmptyStringPtr(chunk.ID)

			if !yield(builder.Started(model, responseID)) {
				return
			}
		}

		if chunk.ServiceTier != "" {
			actualTier = string(chunk.ServiceTier)
		}

		if chunk.JSON.Usage.Valid() {
			mapped := mapChatUsage(chunk.Usage)
			builder.Execution.Usage = mapped
			usage = &mapped
		}

		indexes := make(map[int64]bool)
		for _, choice := range chunk.Choices {
			if !isValidChatChoice(choice.RawJSON()) || indexes[choice.Index] {
				yield(builder.ErrorEvent(core.NewError(core.CategoryProviderError, "候选序号或内容类型无效", c.config.Name).WithRequestID(stringValue(prepared.requestID()))))
				return
			}

			indexes[choice.Index] = true
		}

		for _, choice := range chunk.Choices {
			if choice.Index != 0 {
				continue
			}

			if finishReason != "" {
				if strings.TrimSpace(choice.FinishReason) == "" && isEmptyChatDelta(choice.Delta.RawJSON()) {
					continue
				}

				yield(builder.ErrorEvent(core.NewError(core.CategoryProviderError, "模型候选结束后仍有响应", c.config.Name)))
				return
			}

			reasoningDelta := readExtraString(choice.Delta.JSON.ExtraFields, chatReasoningContentKey)

			if reasoningDelta != "" {
				reasoningContent += reasoningDelta

				if !yield(builder.ReasoningDelta(reasoningDelta)) {
					return
				}
			}

			if choice.Delta.Content != "" {
				text += choice.Delta.Content

				if !yield(builder.TextDelta(choice.Delta.Content)) {
					return
				}
			}

			if !isValidToolList(choice.Delta.JSON.ToolCalls) {
				yield(builder.ErrorEvent(core.NewError(core.CategoryProviderError, "工具调用列表无效", c.config.Name).WithRequestID(stringValue(prepared.requestID()))))
				return
			}

			for _, toolDelta := range choice.Delta.ToolCalls {
				if !isValidChatTool(toolDelta.RawJSON(), true) {
					yield(builder.ErrorEvent(core.NewError(core.CategoryProviderError, "工具调用序号、标识或名称无效", c.config.Name).WithRequestID(stringValue(prepared.requestID()))))
					return
				}

				ordinal, exists := toolOrdinals[toolDelta.Index]
				if !exists {
					ordinal = len(tools)
					toolOrdinals[toolDelta.Index] = ordinal
					tools = append(tools, &chatToolAccumulator{})
				}

				tool := tools[ordinal]
				wasReady := tool.id != "" && tool.name != ""
				id := toolDelta.ID
				name := toolDelta.Function.Name
				if (id != "" && tool.id != "" && tool.id != id) || (name != "" && tool.name != "" && tool.name != name) {
					yield(builder.ErrorEvent(core.NewError(core.CategoryProviderError, "同一工具调用的标识或名称冲突", c.config.Name).WithRequestID(stringValue(prepared.requestID()))))
					return
				}

				tool.id = core.FirstNonEmpty(tool.id, id)
				tool.name = core.FirstNonEmpty(tool.name, name)
				tool.arguments += toolDelta.Function.Arguments
				if tool.id == "" || tool.name == "" {
					continue
				}

				if !wasReady {
					if core.IsBlankToolField(tool.id) || core.IsBlankToolField(tool.name) || assignedIDs[tool.id] {
						yield(builder.ErrorEvent(core.NewError(core.CategoryProviderError, "工具调用标识重复或标识、名称为空", c.config.Name).WithRequestID(stringValue(prepared.requestID()))))
						return
					}

					assignedIDs[tool.id] = true
					if !yield(builder.ToolCallDelta(ordinal, core.StringPtr(tool.id), core.StringPtr(tool.name), tool.arguments)) {
						return
					}
				} else if toolDelta.Function.Arguments != "" && !yield(builder.ToolCallDelta(ordinal, nil, nil, toolDelta.Function.Arguments)) {
					return
				}
			}

			if strings.TrimSpace(choice.FinishReason) != "" {
				finishReason = choice.FinishReason
			}
		}
	}

	if err := stream.Err(); err != nil {
		streamErr := c.mapError(ctx, err)
		yield(builder.ErrorEvent(streamErr))
		return
	}

	if strings.TrimSpace(finishReason) == "" {
		streamErr := core.NewError(core.CategoryProviderError, "Chat Completions 流缺少结束原因", c.config.Name).
			WithRequestID(stringValue(prepared.requestID())).WithRetriable(true)
		yield(builder.ErrorEvent(streamErr))
		return
	}

	contentParts := []core.ContentPart{}
	if reasoningContent != "" {
		contentParts = append(contentParts, core.ReasoningPart("", core.StringPtr(reasoningContent), nil, false))
	}

	if text != "" {
		contentParts = append(contentParts, core.TextPart(text))
	}

	for _, tool := range tools {
		if tool.id == "" || tool.name == "" {
			yield(builder.ErrorEvent(core.NewError(core.CategoryProviderError, "工具调用缺少标识或名称", c.config.Name).WithRequestID(stringValue(prepared.requestID())).WithRetriable(true)))
			return
		}

		contentParts = append(contentParts, core.ToolCallPart(tool.id, tool.name, tool.arguments))
	}

	finalUsage := core.Usage{}
	if usage != nil {
		finalUsage = *usage

		if !yield(builder.UsageEvent(finalUsage)) {
			return
		}
	}

	response := core.BuildModelResponse(c.config.Name, model, responseID, contentParts, mapChatFinishReason(finishReason), core.NonEmptyStringPtr(finishReason), finalUsage, builder.TraceID(), prepared.requestID())
	response.Execution.RecordTier(actualTier)
	yield(builder.Completed(response))
}

// mapChatFinishReason 映射 finish_reason
func mapChatFinishReason(finishReason string) core.FinishReason {
	switch finishReason {
	case "stop":
		return core.FinishStop
	case "length":
		return core.FinishLength
	case "tool_calls", "function_call":
		return core.FinishToolCalls
	case "content_filter":
		return core.FinishContentFilter
	default:
		return core.FinishOther
	}
}

// mapChatUsage 映射用量，缺失的字段为 nil
func mapChatUsage(raw sdk.CompletionUsage) core.Usage {
	usage := core.Usage{
		InputTokens:  validCount(raw.JSON.PromptTokens.Valid(), raw.PromptTokens),
		OutputTokens: validCount(raw.JSON.CompletionTokens.Valid(), raw.CompletionTokens),
		TotalTokens:  validCount(raw.JSON.TotalTokens.Valid(), raw.TotalTokens),
	}

	if raw.JSON.PromptTokensDetails.Valid() {
		usage.CachedInputTokens = validCount(raw.PromptTokensDetails.JSON.CachedTokens.Valid(), raw.PromptTokensDetails.CachedTokens)
	}

	if raw.JSON.CompletionTokensDetails.Valid() {
		usage.ReasoningTokens = validCount(raw.CompletionTokensDetails.JSON.ReasoningTokens.Valid(), raw.CompletionTokensDetails.ReasoningTokens)
	}

	return usage
}

// joinReasoningTexts 按顺序拼接消息中 text 非空的 reasoning 片段，用于回传 reasoning_content
func joinReasoningTexts(parts []core.ContentPart) string {
	var builder strings.Builder

	for _, part := range parts {
		if part.Type != core.PartReasoning || part.ReasoningText == nil {
			continue
		}

		builder.WriteString(*part.ReasoningText)
	}

	return builder.String()
}

// readExtraString 读取 SDK 未声明的字符串字段，字段缺失、为 null 或不是字符串时返回空字符串
func readExtraString(fields map[string]respjson.Field, key string) string {
	field, exists := fields[key]
	if !exists {
		return ""
	}

	var value string
	if err := json.Unmarshal([]byte(field.Raw()), &value); err != nil {
		return ""
	}

	return value
}

// stringValue 读取可空字符串，nil 返回空字符串
func stringValue(value *string) string {
	if value == nil {
		return ""
	}

	return *value
}
