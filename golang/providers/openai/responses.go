// OpenAI Responses API 的请求组装、响应映射与流式事件映射
// 创建日期：2026-11-16
// 修改日期：2026-12-31

package openai

import (
	"context"
	"encoding/json"
	"reflect"
	"strconv"
	"strings"

	sdk "github.com/openai/openai-go/v3"
	"github.com/openai/openai-go/v3/responses"
	"github.com/openai/openai-go/v3/shared"

	"github.com/CharlesHYF/common-llm/golang/core"
)

// responsesMappedKeys Responses API 中由适配器映射的请求体字段，providerOptions 不得重名
var responsesMappedKeys = []string{
	"model",
	"input",
	"instructions",
	"temperature",
	"max_output_tokens",
	"tools",
	"tool_choice",
	"text",
	"stream",
}

// responsesReasoningKey 请求设置 reasoning 时由适配器映射的思考参数字段
const responsesReasoningKey = "reasoning"

// responsesSummarySeparator 多段 reasoning summary 合并为一段文本时的分隔符
const responsesSummarySeparator = "\n\n"

// buildResponsesParams 把统一请求映射为 Responses API 参数，system 消息映射为 instructions
func buildResponsesParams(request *core.ModelRequest, model string) responses.ResponseNewParams {
	params := responses.ResponseNewParams{
		Model: model,
	}

	instructions := []string{}
	inputItems := responses.ResponseInputParam{}

	for _, message := range request.Messages {
		switch message.Role {
		case core.RoleSystem:
			for _, part := range message.Content {
				if part.Type == core.PartText && part.Text != "" {
					instructions = append(instructions, part.Text)
				}
			}
		case core.RoleUser:
			inputItems = append(inputItems, buildResponsesUserItem(message))
		case core.RoleAssistant:
			inputItems = append(inputItems, buildResponsesAssistantItems(message)...)
		case core.RoleTool:
			inputItems = append(inputItems, buildResponsesToolItems(message)...)
		}
	}

	// instructions 只接受字符串，全部 system text 片段按顺序用空行连接
	if len(instructions) > 0 {
		params.Instructions = sdk.String(strings.Join(instructions, "\n\n"))
	}

	params.Input = responses.ResponseNewParamsInputUnion{OfInputItemList: inputItems}

	if request.Temperature != nil {
		params.Temperature = sdk.Float(*request.Temperature)
	}

	if request.MaxOutputTokens != nil {
		params.MaxOutputTokens = sdk.Int(*request.MaxOutputTokens)
	}

	for _, tool := range request.Tools {
		functionTool := responses.FunctionToolParam{
			Name:       tool.Name,
			Parameters: tool.Parameters,
			Strict:     sdk.Bool(false),
		}

		if tool.Description != "" {
			functionTool.Description = sdk.String(tool.Description)
		}

		params.Tools = append(params.Tools, responses.ToolUnionParam{OfFunction: &functionTool})
	}

	if request.ToolChoice != nil {
		params.ToolChoice = buildResponsesToolChoice(request.ToolChoice)
	}

	if request.ResponseFormat != nil {
		params.Text = buildResponsesTextConfig(request.ResponseFormat)
	}

	if !request.Reasoning.IsEmpty() {
		params.Reasoning = buildResponsesReasoning(request.Reasoning)
	}

	return params
}

// buildResponsesReasoning 映射思考参数，includeContent 为 true 时请求自动生成的思考摘要
func buildResponsesReasoning(reasoning *core.Reasoning) shared.ReasoningParam {
	reasoningParam := shared.ReasoningParam{
		Effort: shared.ReasoningEffort(reasoning.Effort),
	}

	if reasoning.SummaryMode != "" {
		reasoningParam.Summary = shared.ReasoningSummary(reasoning.SummaryMode)
	} else if reasoning.IncludeContent {
		reasoningParam.Summary = shared.ReasoningSummaryAuto
	}

	return reasoningParam
}

// buildResponsesUserItem 组装 user 消息，文本、图片与文件保持原顺序
func buildResponsesUserItem(message core.Message) responses.ResponseInputItemUnionParam {
	contents := responses.ResponseInputMessageContentListParam{}

	for _, part := range message.Content {
		if part.Type == core.PartText {
			contents = append(contents, responses.ResponseInputContentUnionParam{
				OfInputText: &responses.ResponseInputTextParam{Text: part.Text},
			})
			continue
		}

		if part.Type == core.PartImage {
			contents = append(contents, responses.ResponseInputContentUnionParam{
				OfInputImage: &responses.ResponseInputImageParam{
					ImageURL: sdk.String(buildImageURL(part)),
					Detail:   responses.ResponseInputImageDetailAuto,
				},
			})
			continue
		}

		if part.Type == core.PartFile {
			contents = append(contents, responses.ResponseInputContentUnionParam{OfInputFile: buildResponsesInputFile(part)})
		}
	}

	return responses.ResponseInputItemUnionParam{
		OfMessage: &responses.EasyInputMessageParam{
			Role:    responses.EasyInputMessageRoleUser,
			Content: responses.EasyInputMessageContentUnionParam{OfInputItemContentList: contents},
		},
	}
}

// buildResponsesInputFile 映射 input_file 条目，filename 只在 base64 来源时发送；空 filename 已在预检中拦截
func buildResponsesInputFile(part core.ContentPart) *responses.ResponseInputFileParam {
	inputFile := &responses.ResponseInputFileParam{}

	if part.Base64 != "" {
		inputFile.FileData = sdk.String(buildFileDataURL(part))
		inputFile.Filename = sdk.String(part.Filename)
		return inputFile
	}

	if part.URL != "" {
		inputFile.FileURL = sdk.String(part.URL)
		return inputFile
	}

	inputFile.FileID = sdk.String(part.FileID)
	return inputFile
}

// buildResponsesAssistantItems 按片段顺序组装 assistant 文本、reasoning 条目与历史工具调用，相邻文本合并为一条消息
func buildResponsesAssistantItems(message core.Message) []responses.ResponseInputItemUnionParam {
	items := []responses.ResponseInputItemUnionParam{}
	var pendingText strings.Builder

	for _, part := range message.Content {
		if part.Type == core.PartText {
			pendingText.WriteString(part.Text)
			continue
		}

		if part.Type != core.PartReasoning && part.Type != core.PartToolCall {
			continue
		}

		items = appendResponsesAssistantText(items, pendingText.String())
		pendingText.Reset()

		if part.Type == core.PartToolCall {
			items = append(items, responses.ResponseInputItemUnionParam{
				OfFunctionCall: &responses.ResponseFunctionToolCallParam{
					CallID:    part.ID,
					Name:      part.Name,
					Arguments: part.Arguments,
				},
			})
			continue
		}

		// 回传 reasoning 条目时 id 必填，缺少 id 的片段跳过
		if part.ID == "" {
			continue
		}

		items = append(items, responses.ResponseInputItemUnionParam{OfReasoning: buildResponsesReasoningItem(part)})
	}

	return appendResponsesAssistantText(items, pendingText.String())
}

// appendResponsesAssistantText 文本非空时追加一条 assistant 消息
func appendResponsesAssistantText(items []responses.ResponseInputItemUnionParam, text string) []responses.ResponseInputItemUnionParam {
	if text == "" {
		return items
	}

	return append(items, responses.ResponseInputItemUnionParam{
		OfMessage: &responses.EasyInputMessageParam{
			Role:    responses.EasyInputMessageRoleAssistant,
			Content: responses.EasyInputMessageContentUnionParam{OfString: sdk.String(text)},
		},
	})
}

// buildResponsesReasoningItem 把 reasoning 片段转为输入条目，text 为 nil 时 summary 为空数组，signature 为 nil 时不带 encrypted_content
func buildResponsesReasoningItem(part core.ContentPart) *responses.ResponseReasoningItemParam {
	item := &responses.ResponseReasoningItemParam{
		ID:      part.ID,
		Summary: []responses.ResponseReasoningItemSummaryParam{},
	}

	if part.ReasoningText != nil {
		item.Summary = append(item.Summary, responses.ResponseReasoningItemSummaryParam{Text: *part.ReasoningText})
	}

	if part.Signature != nil {
		item.EncryptedContent = sdk.String(*part.Signature)
	}

	return item
}

// buildResponsesToolItems 组装工具结果
func buildResponsesToolItems(message core.Message) []responses.ResponseInputItemUnionParam {
	items := []responses.ResponseInputItemUnionParam{}

	for _, part := range message.Content {
		if part.Type != core.PartToolResult {
			continue
		}

		items = append(items, responses.ResponseInputItemUnionParam{
			OfFunctionCallOutput: &responses.ResponseInputItemFunctionCallOutputParam{
				CallID: sdk.String(part.ToolCallID),
				Output: responses.ResponseInputItemFunctionCallOutputOutputUnionParam{OfString: sdk.String(part.Content)},
			},
		})
	}

	return items
}

// buildResponsesToolChoice 映射工具选择策略
func buildResponsesToolChoice(choice *core.ToolChoice) responses.ResponseNewParamsToolChoiceUnion {
	switch choice.Type {
	case core.ToolChoiceNone:
		return responses.ResponseNewParamsToolChoiceUnion{OfToolChoiceMode: sdk.Opt(responses.ToolChoiceOptionsNone)}
	case core.ToolChoiceRequired:
		return responses.ResponseNewParamsToolChoiceUnion{OfToolChoiceMode: sdk.Opt(responses.ToolChoiceOptionsRequired)}
	case core.ToolChoiceTool:
		return responses.ResponseNewParamsToolChoiceUnion{OfFunctionTool: &responses.ToolChoiceFunctionParam{Name: choice.Name}}
	default:
		return responses.ResponseNewParamsToolChoiceUnion{OfToolChoiceMode: sdk.Opt(responses.ToolChoiceOptionsAuto)}
	}
}

// buildResponsesTextConfig 映射输出格式，json_schema 映射为 text.format
func buildResponsesTextConfig(format *core.ResponseFormat) responses.ResponseTextConfigParam {
	if format.Type != core.ResponseFormatJSONSchema {
		return responses.ResponseTextConfigParam{
			Format: responses.ResponseFormatTextConfigUnionParam{OfText: &sdk.ResponseFormatTextParam{}},
		}
	}

	schemaConfig := responses.ResponseFormatTextJSONSchemaConfigParam{
		Name:   format.Name,
		Schema: format.Schema,
	}

	if format.Strict != nil {
		schemaConfig.Strict = sdk.Bool(*format.Strict)
	}

	return responses.ResponseTextConfigParam{
		Format: responses.ResponseFormatTextConfigUnionParam{OfJSONSchema: &schemaConfig},
	}
}

// generateResponses 调用 responses.New 并映射响应
func (c *Client) generateResponses(ctx context.Context, request *core.ModelRequest, prepared *preparedRequest) (*core.ModelResponse, error) {
	params := buildResponsesParams(request, prepared.model)
	response, err := c.native.Responses.New(ctx, params, prepared.callOptions...)

	if err != nil {
		return nil, c.mapError(ctx, err)
	}

	mapped := mapResponsesResponse(c.config.Name, response, prepared.traceID, prepared.requestID())
	if request.IncludeRawResponse {
		mapped.RawResponse = json.RawMessage(response.RawJSON())
	}

	return mapped, nil
}

// streamResponses 调用 responses.NewStreaming 并逐个映射事件
func (c *Client) streamResponses(ctx context.Context, request *core.ModelRequest, prepared *preparedRequest, builder *core.ModelEventBuilder, yield func(core.ModelEvent) bool) {
	params := buildResponsesParams(request, prepared.model)
	stream := c.native.Responses.NewStreaming(ctx, params, prepared.callOptions...)
	builder.RequestID = prepared.requestID()
	defer stream.Close()

	toolIndexes := map[string]int{}
	pending := map[string]core.ContentPart{}
	snapshots := map[string]string{}
	closed := map[string]responses.ResponseOutputItemUnion{}
	positions := map[string]int64{}
	invalid := core.NewError(core.CategoryProviderError, "工具参数增量与终态不一致", c.config.Name)
	emittedSummaries := map[string]bool{}

	for stream.Next() {
		event := stream.Current()

		if event.JSON.OutputIndex.Valid() {
			identity := event.ItemID
			if event.Item.Type == "function_call" {
				identity = event.Item.ID
			}

			if identity != "" {
				position, known := positions[identity]
				if known && position != event.OutputIndex {
					positions[identity] = -1
				} else {
					positions[identity] = event.OutputIndex
				}
			}
		}

		switch event.Type {
		case "response.created":
			if !yield(builder.Started(core.NonEmptyStringPtr(event.Response.Model), core.NonEmptyStringPtr(event.Response.ID))) {
				return
			}
		case "response.output_text.delta":
			if event.Delta == "" {
				continue
			}

			if !yield(builder.TextDelta(event.Delta)) {
				return
			}
		case "response.reasoning_summary_text.delta":
			if event.Delta == "" {
				continue
			}

			delta := event.Delta
			summaryKey := event.ItemID + "#" + strconv.FormatInt(event.SummaryIndex, 10)

			// 同一条目第二段起的 summary 在首个增量前补分隔符，与完整响应的合并文本一致
			if event.SummaryIndex >= 1 && !emittedSummaries[summaryKey] {
				delta = responsesSummarySeparator + delta
			}

			emittedSummaries[summaryKey] = true

			if !yield(builder.ReasoningDelta(delta)) {
				return
			}
		case "response.output_item.added":
			if event.Item.Type != "function_call" {
				continue
			}

			toolIndex := len(toolIndexes)
			if _, exists := pending[event.Item.ID]; exists || event.Item.ID == "" || toolIndex >= 1024 {
				yield(builder.ErrorEvent(invalid))
				return
			}
			pending[event.Item.ID] = core.ToolCallPart(event.Item.CallID, event.Item.Name, event.Item.Arguments.OfString)
			toolIndexes[event.Item.ID] = toolIndex

			if !yield(builder.ToolCallDelta(toolIndex, core.StringPtr(event.Item.CallID), core.StringPtr(event.Item.Name), event.Item.Arguments.OfString)) {
				return
			}
		case "response.function_call_arguments.delta":
			toolIndex, exists := toolIndexes[event.ItemID]
			call := pending[event.ItemID]
			if !exists || closed[event.ItemID].ID != "" || snapshots[event.ItemID] != "" || len(call.Arguments)+len(event.Delta) > 1048576 {
				yield(builder.ErrorEvent(invalid))
				return
			}
			call.Arguments += event.Delta
			pending[event.ItemID] = call
			if event.Delta == "" {
				continue
			}

			if !yield(builder.ToolCallDelta(toolIndex, nil, nil, event.Delta)) {
				return
			}
		case "response.function_call_arguments.done", "response.output_item.done":
			identity, snapshot := event.ItemID, event.Arguments
			if event.Type == "response.output_item.done" {
				if event.Item.Type != "function_call" {
					continue
				}
				identity, snapshot = event.Item.ID, event.Item.Arguments.OfString
			}
			if identity == "" || snapshot == "" || len(snapshot) > 1048576 {
				yield(builder.ErrorEvent(invalid))
				return
			}

			if event.Type == "response.output_item.done" {
				if _, exists := closed[identity]; exists || len(closed) >= 1024 {
					yield(builder.ErrorEvent(invalid))
					return
				}

				closed[identity] = event.Item
			} else {
				if snapshots[identity] != "" || len(snapshots) >= 1024 {
					yield(builder.ErrorEvent(invalid))
					return
				}

				snapshots[identity] = snapshot
			}
		case "response.completed", "response.incomplete":
			evidence := invalid.Info.Execution
			evidence.Dispatch = "sent"
			evidence.VendorFinishReason = core.NonEmptyStringPtr(string(event.Response.Status))
			evidence.RecordTier(string(event.Response.ServiceTier))
			if event.Response.JSON.Usage.Valid() {
				evidence.Usage = mapResponsesUsage(&event.Response)
			}

			if event.Type != "response."+string(event.Response.Status) {
				yield(builder.ErrorEvent(invalid))
				return
			}
			if event.Type == "response.completed" && (len(pending) > 0 || len(snapshots) > 0 || len(closed) > 0) {
				seen := map[string]bool{}
				for index, row := range event.Response.Output {
					if row.Type != "function_call" {
						continue
					}
					position, known := positions[row.ID]
					done, found := closed[row.ID]
					if seen[row.ID] || known && position != int64(index) || found && (done.CallID != row.CallID || done.Name != row.Name || done.Status != "" && done.Status != "completed") {
						yield(builder.ErrorEvent(invalid))
						return
					}

					seen[row.ID] = true
					delete(closed, row.ID)
					call := pending[row.ID]
					if call.ID != "" && call.ID != row.CallID || call.Name != "" && call.Name != row.Name {
						yield(builder.ErrorEvent(invalid))
						return
					}
					for _, sample := range []string{call.Arguments, snapshots[row.ID], done.Arguments.OfString} {
						if sample == "" {
							continue
						}
						var actual, received map[string]any
						if !core.IsValidToolArguments(sample) || json.Unmarshal([]byte(sample), &received) != nil || json.Unmarshal([]byte(row.Arguments.OfString), &actual) != nil || !reflect.DeepEqual(received, actual) {
							yield(builder.ErrorEvent(invalid))
							return
						}
					}
					delete(pending, row.ID)
					delete(snapshots, row.ID)
				}
				if len(pending) > 0 || len(snapshots) > 0 || len(closed) > 0 {
					yield(builder.ErrorEvent(invalid))
					return
				}
			}
			response := mapResponsesResponse(c.config.Name, &event.Response, builder.TraceID(), prepared.requestID())
			if request.IncludeRawResponse {
				response.RawResponse = json.RawMessage(event.Response.RawJSON())
			}

			if event.Response.JSON.Usage.Valid() && !yield(builder.UsageEvent(response.Usage)) {
				return
			}

			if stream.Next() || stream.Err() != nil {
				invalid.Info.Message = "终态之后仍有事件或流异常结束"
				yield(builder.ErrorEvent(invalid))
				return
			}

			yield(builder.Completed(response))
			return
		case "response.failed", "error":
			streamErr := streamFailure(c.config.Name, core.FirstNonEmpty(event.Code, string(event.Response.Error.Code)), core.FirstNonEmpty(event.Message, event.Response.Error.Message, "OpenAI 流式响应失败"), prepared.requestID())
			streamErr.Info.Execution.Dispatch = "sent"
			streamErr.Info.Execution.FailureConfirmed = core.BoolPtr(true)
			streamErr.Info.Execution.VendorFinishReason = core.NonEmptyStringPtr(string(event.Response.Status))
			streamErr.Info.Execution.RecordTier(string(event.Response.ServiceTier))
			if event.Response.JSON.Usage.Valid() {
				streamErr.Info.Execution.Usage = mapResponsesUsage(&event.Response)
			}

			yield(builder.ErrorEvent(streamErr))
			return
		}
	}

	streamErr := core.NewError(core.CategoryProviderError, "流在收到完成事件前结束", c.config.Name).WithRetriable(true)
	if err := stream.Err(); err != nil {
		streamErr = c.mapError(ctx, err)
	}

	yield(builder.ErrorEvent(streamErr))
}

// mapResponsesResponse 把 Response 映射为统一响应
func mapResponsesResponse(provider string, response *responses.Response, traceID string, requestID *string) *core.ModelResponse {
	contentParts := []core.ContentPart{}
	hasToolCall := false

	for _, item := range response.Output {
		if item.Type == "message" {
			for _, content := range item.Content {
				if content.Type == "output_text" {
					contentParts = append(contentParts, core.TextPart(content.Text))
				}
			}

			continue
		}

		if item.Type == "reasoning" {
			contentParts = append(contentParts, mapResponsesReasoningItem(item))
			continue
		}

		if item.Type == "function_call" {
			hasToolCall = true
			arguments := item.Arguments.OfString
			if item.Status != "" && item.Status != "completed" {
				arguments = ""
			}
			contentParts = append(contentParts, core.ToolCallPart(item.CallID, item.Name, arguments))
		}
	}

	status := string(response.Status)
	vendorFinishReason := core.NonEmptyStringPtr(status)
	finishReason := core.FinishOther

	switch {
	case hasToolCall && status == "completed" && response.IncompleteDetails.Reason == "" && response.Error.Code == "":
		finishReason = core.FinishToolCalls
	case status == "completed":
		finishReason = core.FinishStop
	case status == "incomplete":
		reason := response.IncompleteDetails.Reason
		vendorFinishReason = core.NonEmptyStringPtr(reason)

		if reason == "max_output_tokens" {
			finishReason = core.FinishLength
		} else if reason == "content_filter" {
			finishReason = core.FinishContentFilter
		}
	}

	mapped := core.BuildModelResponse(provider, core.NonEmptyStringPtr(response.Model), core.NonEmptyStringPtr(response.ID), contentParts, finishReason, vendorFinishReason, mapResponsesUsage(response), traceID, requestID)
	mapped.Execution.RecordTier(string(response.ServiceTier))
	return mapped
}

// mapResponsesReasoningItem 把 reasoning 输出条目映射为 reasoning 片段，多段 summary 以空行连接，summary 为空时 text 为 nil
func mapResponsesReasoningItem(item responses.ResponseOutputItemUnion) core.ContentPart {
	var text *string

	if len(item.Summary) > 0 {
		summaryTexts := []string{}

		for _, summary := range item.Summary {
			summaryTexts = append(summaryTexts, summary.Text)
		}

		text = core.StringPtr(strings.Join(summaryTexts, responsesSummarySeparator))
	}

	var signature *string
	if item.JSON.EncryptedContent.Valid() {
		signature = core.StringPtr(item.EncryptedContent)
	}

	return core.ReasoningPart(item.ID, text, signature, false)
}

// mapResponsesUsage 映射用量，响应中缺失的字段为 nil
func mapResponsesUsage(response *responses.Response) core.Usage {
	usage := core.Usage{}
	if !response.JSON.Usage.Valid() {
		return usage
	}

	raw := response.Usage
	usage.InputTokens = validCount(raw.JSON.InputTokens.Valid(), raw.InputTokens)
	usage.OutputTokens = validCount(raw.JSON.OutputTokens.Valid(), raw.OutputTokens)
	usage.TotalTokens = validCount(raw.JSON.TotalTokens.Valid(), raw.TotalTokens)

	if raw.JSON.InputTokensDetails.Valid() {
		usage.CachedInputTokens = validCount(raw.InputTokensDetails.JSON.CachedTokens.Valid(), raw.InputTokensDetails.CachedTokens)
	}

	if raw.JSON.OutputTokensDetails.Valid() {
		usage.ReasoningTokens = validCount(raw.OutputTokensDetails.JSON.ReasoningTokens.Valid(), raw.OutputTokensDetails.ReasoningTokens)
	}

	return usage
}

// validCount 字段存在时返回计数指针，否则返回 nil
func validCount(isValid bool, value int64) *int64 {
	if !isValid {
		return nil
	}

	return core.Int64Ptr(value)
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

// buildImageURL URL 图片原样返回，base64 图片转换为 data URL
func buildImageURL(part core.ContentPart) string {
	if part.URL != "" {
		return part.URL
	}

	return "data:" + part.MimeType + ";base64," + part.Base64
}

// validateBase64Filenames 校验 base64 文件的 Filename，OpenAI 缺少 filename 时返回 400，因此在本地报 CONFIG_INVALID
func validateBase64Filenames(messages []core.Message, provider string) error {
	for _, message := range messages {
		for _, part := range message.Content {
			if part.Type != core.PartFile || part.Base64 == "" {
				continue
			}

			if part.Filename == "" {
				return core.NewError(core.CategoryConfigInvalid, "base64 文件必须提供非空 filename", provider)
			}
		}
	}

	return nil
}

// buildFileDataURL 把 base64 文件转换为 data URL
func buildFileDataURL(part core.ContentPart) string {
	return "data:" + part.MimeType + ";base64," + part.Base64
}
