// Gemini Provider 适配器：经官方 google.golang.org/genai 的 generateContent 调用
// 创建日期：2026-11-16
// 修改日期：2026-12-31

package gemini

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"iter"
	"log/slog"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"

	"google.golang.org/genai"

	"github.com/CharlesHYF/common-llm/golang/config"
	"github.com/CharlesHYF/common-llm/golang/core"
	"github.com/CharlesHYF/common-llm/golang/internal/providerkit"
)

var generatedCallID = regexp.MustCompile("^gemini_call_[0-9]+$")

// resolveVendorCallID 本地生成的 gemini_call_<序号> 回传时为空，其余标识原样回传
func resolveVendorCallID(part core.ContentPart) string {
	if part.IDSource == "vendor" {
		return part.VendorID
	}
	if part.IDSource == "local" || generatedCallID.MatchString(part.ID) {
		return ""
	}

	return part.ID
}

// mappedTopLevelKeys 由适配器映射的请求体顶层字段，providerOptions 不得重名
var mappedTopLevelKeys = []string{
	"contents",
	"systemInstruction",
	"tools",
	"toolConfig",
}

// mappedGenerationKeys generationConfig 中由适配器映射的字段，providerOptions 不得重名
var mappedGenerationKeys = []string{
	"temperature",
	"maxOutputTokens",
	"responseMimeType",
	"responseJsonSchema",
	"responseSchema",
}

// thinkingConfigKey 请求设置 reasoning 时 generationConfig 中由适配器映射的思考参数字段
const thinkingConfigKey = "thinkingConfig"

// contentFilterReasons 映射为 content_filter 的 finishReason
var contentFilterReasons = []string{
	"SAFETY",
	"RECITATION",
	"BLOCKLIST",
	"PROHIBITED_CONTENT",
	"SPII",
	"IMAGE_SAFETY",
}

// capabilityFeatures Gemini 支持的能力
var capabilityFeatures = []string{
	core.FeatureStreaming,
	core.FeatureToolCalls,
	core.FeatureStructuredOutput,
	core.FeatureVision,
	core.FeatureReasoning,
	core.FeatureFileInput,
	core.FeatureEmbeddings,
}

// Options 创建适配器所需参数。
type Options struct {
	Config      config.ProviderConfig
	Logger      *slog.Logger
	IDGenerator core.IDGenerator
}

// Client Gemini 适配器，实现 core.ModelClient。
type Client struct {
	core.ModelIdentity
	isClosed    atomic.Bool
	config      config.ProviderConfig
	logger      *slog.Logger
	ids         core.IDGenerator
	clientMutex sync.Mutex
	native      *genai.Client
}

// New 创建适配器，SDK 客户端在首次调用时按配置创建。
func New(options Options) *Client {
	logger := options.Logger
	if logger == nil {
		logger = slog.Default()
	}

	ids := options.IDGenerator
	if ids == nil {
		ids = core.UUIDGenerator{}
	}

	return &Client{
		config: options.Config,
		logger: logger,
		ids:    ids,
	}
}

// nativeClient 创建或返回 SDK 客户端，重试次数映射为 attempts = max_retries + 1
func (c *Client) nativeClient(ctx context.Context) (*genai.Client, error) {
	c.clientMutex.Lock()
	defer c.clientMutex.Unlock()

	if c.native != nil {
		return c.native, nil
	}

	timeout := providerkit.RequestTimeout(&core.ModelRequest{}, c.config)
	attempts := int32(c.config.MaxRetries + 1)
	httpClient := providerkit.NewHTTPClient(c.config.ConnectTimeoutSeconds)
	httpClient.Transport = streamTransport{RoundTripper: httpClient.Transport}
	clientConfig := &genai.ClientConfig{
		APIKey:     c.config.APIKey,
		Backend:    genai.BackendGeminiAPI,
		HTTPClient: httpClient,
		HTTPOptions: genai.HTTPOptions{
			BaseURL:      c.config.BaseURL,
			Timeout:      &timeout,
			RetryOptions: &genai.HTTPRetryOptions{Attempts: &attempts},
		},
	}

	native, err := genai.NewClient(ctx, clientConfig)
	if err != nil {
		return nil, core.WrapError(core.CategoryConfigInvalid, "创建 Gemini 客户端失败", c.config.Name, err)
	}

	c.native = native
	return native, nil
}

// preparedRequest 校验后的请求参数
type preparedRequest struct {
	tier     string
	native   *genai.Client
	model    string
	traceID  string
	contents []*genai.Content
	config   *genai.GenerateContentConfig
}

// Generate 发起非流式调用。
func (c *Client) Generate(ctx context.Context, request *core.ModelRequest) (*core.ModelResponse, error) {
	prepared, err := c.prepare(ctx, request, "")
	if err != nil {
		return nil, err
	}

	callLogger := providerkit.NewCallLogger(c.logger, c.config.Name, prepared.model, prepared.traceID)
	usage := &usageFields{}
	response, err := prepared.native.Models.GenerateContent(context.WithValue(ctx, usageKey{}, usage), prepared.model, prepared.contents, prepared.config)

	if err != nil {
		commonErr := c.mapError(ctx, err)
		callLogger.LogFailure(ctx, commonErr)
		commonErr.Info.Execution.RequestedServiceTier = core.NonEmptyStringPtr(prepared.tier)
		return nil, commonErr
	}

	collected, finishReason := collectParts(response, map[string]bool{})
	contentParts := []core.ContentPart{}

	for _, collectedPart := range collected {
		contentParts = append(contentParts, collectedPart.part)
	}

	finish, reason := resolveFinish(finishReason, readBlockReason(response), hasToolCall(contentParts))
	mapped := core.BuildModelResponse(c.config.Name, core.NonEmptyStringPtr(response.ModelVersion), core.NonEmptyStringPtr(response.ResponseID), contentParts, finish, reason, mapUsage(response.UsageMetadata, usage), prepared.traceID, nil)

	if request.IncludeRawResponse {
		raw, marshalErr := json.Marshal(response)
		if marshalErr == nil {
			mapped.RawResponse = raw
		}
	}

	mapped.Execution.RequestedServiceTier = core.NonEmptyStringPtr(prepared.tier)
	if err := mapped.ValidateToolCalls(); err != nil {
		return nil, err
	}

	callLogger.LogSuccess(ctx, mapped.Usage)
	mapped.BindOrigin(c.ModelOrigin(), "gemini")
	return mapped, nil
}

// Stream 发起流式调用，只取第一个候选，各片段按出现顺序累积。
func (c *Client) Stream(ctx context.Context, request *core.ModelRequest) iter.Seq[core.ModelEvent] {
	return func(yield func(core.ModelEvent) bool) {
		traceID := ""
		if request != nil {
			traceID = request.TraceID
		}

		builder := core.NewModelEventBuilder(c.config.Name, core.ResolveTraceID(traceID, c.ids))
		builder.BindOrigin(c.ModelOrigin(), "gemini")
		prepared, err := c.prepare(ctx, request, builder.TraceID())
		if prepared != nil {
			builder.Execution.RequestedServiceTier = core.NonEmptyStringPtr(prepared.tier)
		}

		if err != nil {
			commonErr := core.AsError(err, c.config.Name)
			yield(builder.ErrorEvent(commonErr))
			return
		}

		hasStarted := false
		var model *string
		var responseID *string
		accumulated := []collectedPart{}
		usedIDs := map[string]bool{}
		blockReason := ""
		toolCount := 0
		finishReason := ""
		var lastUsage *genai.GenerateContentResponseUsageMetadata

		fields := &usageFields{}
		streamContext := context.WithValue(ctx, usageKey{}, fields)
		for chunk, chunkErr := range prepared.native.Models.GenerateContentStream(streamContext, prepared.model, prepared.contents, prepared.config) {
			if chunkErr != nil {
				streamErr := c.mapError(ctx, chunkErr)
				var syntaxError *json.SyntaxError
				if streamErr.Info.Category == core.CategoryProviderError && errors.As(chunkErr, &syntaxError) {
					streamErr = core.NewError(core.CategoryProviderError, "Gemini 流返回了无效分片", c.config.Name).WithRetriable(true)
				}

				yield(builder.ErrorEvent(streamErr))
				return
			}

			if !hasStarted {
				hasStarted = true
				model = core.NonEmptyStringPtr(chunk.ModelVersion)
				responseID = core.NonEmptyStringPtr(chunk.ResponseID)

				if !yield(builder.Started(model, responseID)) {
					return
				}
			}

			chunkParts, chunkFinish := collectParts(chunk, usedIDs)
			if (finishReason != "" || blockReason != "") && (len(chunkParts) != 0 || isFinishReason(chunkFinish) || readBlockReason(chunk) != "") {
				yield(builder.ErrorEvent(core.NewError(core.CategoryProviderError, "终态之后仍有候选内容或结束原因", c.config.Name)))
				return
			}

			for _, chunkPart := range chunkParts {
				event, hasEvent := buildStreamEvent(builder, chunkPart.part, toolCount)

				if chunkPart.part.Type == core.PartToolCall {
					toolCount++
				}

				accumulated = accumulateStreamPart(accumulated, chunkPart)

				if hasEvent && !yield(event) {
					return
				}
			}

			if isFinishReason(chunkFinish) {
				finishReason = chunkFinish
			}

			blockReason = core.FirstNonEmpty(readBlockReason(chunk), blockReason)

			if chunk.UsageMetadata != nil {
				lastUsage = chunk.UsageMetadata
			}
		}

		if finishReason == "" && blockReason == "" {
			streamErr := core.NewError(core.CategoryProviderError, "Gemini 流缺少结束原因", c.config.Name).WithRetriable(true)
			yield(builder.ErrorEvent(streamErr))
			return
		}

		finalParts := []core.ContentPart{}
		for _, accumulatedPart := range accumulated {
			finalParts = append(finalParts, accumulatedPart.part)
		}

		usage := mapUsage(lastUsage, fields)

		if lastUsage != nil && !yield(builder.UsageEvent(usage)) {
			return
		}

		finish, reason := resolveFinish(finishReason, blockReason, toolCount > 0)
		response := core.BuildModelResponse(c.config.Name, model, responseID, finalParts, finish, reason, usage, builder.TraceID(), nil)
		yield(builder.Completed(response))
	}
}

// buildStreamEvent 按片段类型组装增量事件，空文本与只有签名的 reasoning 片段不发事件
func buildStreamEvent(builder *core.ModelEventBuilder, part core.ContentPart, toolIndex int) (core.ModelEvent, bool) {
	switch part.Type {
	case core.PartText:
		if part.Text == "" {
			return core.ModelEvent{}, false
		}

		return builder.TextDelta(part.Text), true
	case core.PartReasoning:
		if part.ReasoningText == nil || *part.ReasoningText == "" {
			return core.ModelEvent{}, false
		}

		return builder.ReasoningDelta(*part.ReasoningText), true
	case core.PartToolCall:
		return builder.ToolCallDelta(toolIndex, core.StringPtr(part.ID), core.StringPtr(part.Name), part.Arguments), true
	default:
		return core.ModelEvent{}, false
	}
}

// accumulateStreamPart 把片段累积到已有结果：同类文本且两侧厂商片段都不带签名时合并，否则追加新片段
func accumulateStreamPart(accumulated []collectedPart, incoming collectedPart) []collectedPart {
	part := incoming.part

	if part.Type == core.PartText && part.Text == "" {
		return accumulated
	}

	isThoughtText := part.Type == core.PartReasoning && part.ReasoningText != nil
	if isThoughtText && *part.ReasoningText == "" && part.Signature == nil {
		return accumulated
	}

	if len(accumulated) == 0 || incoming.hasSignature {
		return append(accumulated, incoming)
	}

	last := &accumulated[len(accumulated)-1]
	if last.hasSignature {
		return append(accumulated, incoming)
	}

	if part.Type == core.PartText && last.part.Type == core.PartText {
		last.part.Text += part.Text
		return accumulated
	}

	if isThoughtText && last.part.Type == core.PartReasoning && last.part.ReasoningText != nil {
		last.part.ReasoningText = core.StringPtr(*last.part.ReasoningText + *part.ReasoningText)
		return accumulated
	}

	return append(accumulated, incoming)
}

// Supports 判断是否支持指定能力，未知能力返回 false。
func (c *Client) Supports(feature string) bool {
	return core.HasFeature(c.features(), feature)
}

// Capability 返回模型与图片生成能力集合。
func (c *Client) Capability() core.ProviderCapability {
	return core.ProviderCapability{
		Provider: c.config.Name,
		Features: c.features(),
	}
}

// NativeClient 返回官方 SDK 客户端 *genai.Client，创建失败时返回 nil。
func (c *Client) NativeClient() any {
	native, err := c.nativeClient(context.Background())
	if err != nil {
		return nil
	}

	return native
}

// Close 拒绝后续请求。
func (c *Client) Close() error {
	c.isClosed.Store(true)
	return nil
}

// prepare 校验请求、检查 providerOptions 冲突并组装 SDK 参数
func (c *Client) prepare(ctx context.Context, request *core.ModelRequest, traceID string) (*preparedRequest, error) {
	if c.isClosed.Load() {
		return nil, core.NewError(core.CategoryConfigInvalid, "客户端已关闭", c.config.Name)
	}

	if err := core.ValidateModelRequest(request, c.config.Name); err != nil {
		return nil, err
	}

	if err := core.ValidateProtocolReasoning(request.Reasoning, c.config.Name, "gemini"); err != nil {
		return nil, err
	}

	model, err := providerkit.ResolveModel(request, c.config)
	if err != nil {
		return nil, err
	}
	tier, err := request.Reasoning.ResolveTier("gemini", request.ModelInfo, c.config.Name)
	if err != nil {
		return nil, err
	}
	if err := request.ValidateContinuation(c.ModelOrigin()); err != nil {
		return nil, err
	}
	if err := request.ModelInfo.ValidateSelection(c.config.Name, "api", model, request.Reasoning, c.ModelOrigin()); err != nil {
		return nil, err
	}

	if core.HasCacheControl(request) {
		return nil, core.NewUnsupportedCacheControlError("Gemini 显式缓存需要先创建 cachedContent 资源，本库不管理缓存资源", c.config.Name)
	}

	extraOptions := core.MergeProviderOptions(c.config.NativeOptions, request.ProviderOptions)
	if err := request.ModelInfo.ValidateNativeTier(extraOptions, c.config.Name); err != nil {
		return nil, err
	}

	if tier != "" {
		if len(core.FindConflictingKeys(extraOptions, []string{"service_tier", "serviceTier"})) > 0 {
			return nil, core.NewError(core.CategoryConfigInvalid, "速度与原生选项冲突", c.config.Name)
		}

		extraOptions["serviceTier"] = tier
	}

	conflicts := core.FindConflictingKeys(extraOptions, mappedTopLevelKeys)
	generationKeys := slices.Clone(mappedGenerationKeys)

	// 只有请求设置了 reasoning 时 thinkingConfig 才算已映射字段
	if !request.Reasoning.IsEmpty() {
		generationKeys = append(generationKeys, thinkingConfigKey)
	}

	if generationOptions, isMap := extraOptions["generationConfig"].(map[string]any); isMap {
		for _, conflict := range core.FindConflictingKeys(generationOptions, generationKeys) {
			conflicts = append(conflicts, "generationConfig."+conflict)
		}
	}

	if len(conflicts) > 0 {
		return nil, core.NewOptionConflictError(conflicts, c.config.Name)
	}

	contents, systemInstruction, err := buildContents(request.Messages, c.config.Name)
	if err != nil {
		return nil, core.AsError(err, c.config.Name)
	}

	timeout := providerkit.RequestTimeout(request, c.config)
	generateConfig := &genai.GenerateContentConfig{
		HTTPOptions:       &genai.HTTPOptions{Timeout: &timeout},
		SystemInstruction: systemInstruction,
	}

	if len(extraOptions) > 0 {
		generateConfig.HTTPOptions.ExtraBody = extraOptions
	}

	// SDK 的 Part.Text 带 omitempty，只携带签名的片段需在请求体中补回空文本
	if hasReasoningParts(request.Messages) {
		generateConfig.HTTPOptions.ExtrasRequestProvider = fillSignatureOnlyParts
	}

	applyGenerationOptions(generateConfig, request)

	native, err := c.nativeClient(ctx)
	if err != nil {
		return nil, err
	}

	return &preparedRequest{
		tier:     tier,
		native:   native,
		model:    model,
		traceID:  core.FirstNonEmpty(traceID, core.ResolveTraceID(request.TraceID, c.ids)),
		contents: contents,
		config:   generateConfig,
	}, nil
}

// applyGenerationOptions 映射温度、输出上限、工具、工具选择与结构化输出
func applyGenerationOptions(generateConfig *genai.GenerateContentConfig, request *core.ModelRequest) {
	if request.Temperature != nil {
		temperature := float32(*request.Temperature)
		generateConfig.Temperature = &temperature
	}

	if request.MaxOutputTokens != nil {
		generateConfig.MaxOutputTokens = int32(*request.MaxOutputTokens)
	}

	if len(request.Tools) > 0 {
		declarations := []*genai.FunctionDeclaration{}

		for _, tool := range request.Tools {
			declarations = append(declarations, &genai.FunctionDeclaration{
				Name:                 tool.Name,
				Description:          tool.Description,
				ParametersJsonSchema: tool.Parameters,
			})
		}

		generateConfig.Tools = []*genai.Tool{{FunctionDeclarations: declarations}}
	}

	if request.ToolChoice != nil {
		callingConfig := &genai.FunctionCallingConfig{Mode: genai.FunctionCallingConfigModeAuto}

		switch request.ToolChoice.Type {
		case core.ToolChoiceNone:
			callingConfig.Mode = genai.FunctionCallingConfigModeNone
		case core.ToolChoiceRequired:
			callingConfig.Mode = genai.FunctionCallingConfigModeAny
		case core.ToolChoiceTool:
			callingConfig.Mode = genai.FunctionCallingConfigModeAny
			callingConfig.AllowedFunctionNames = []string{request.ToolChoice.Name}
		}

		generateConfig.ToolConfig = &genai.ToolConfig{FunctionCallingConfig: callingConfig}
	}

	if request.ResponseFormat != nil && request.ResponseFormat.Type == core.ResponseFormatJSONSchema {
		generateConfig.ResponseMIMEType = "application/json"
		generateConfig.ResponseJsonSchema = request.ResponseFormat.Schema
	}

	if !request.Reasoning.IsEmpty() {
		generateConfig.ThinkingConfig = buildThinkingConfig(request.Reasoning)
	}
}

// buildThinkingConfig 映射思考参数：none 映射为预算 0，其余档位映射为大写的 thinkingLevel
func buildThinkingConfig(reasoning *core.Reasoning) *genai.ThinkingConfig {
	thinkingConfig := &genai.ThinkingConfig{IncludeThoughts: reasoning.IncludeContent}

	if reasoning.Effort == core.ReasoningEffortNone {
		thinkingConfig.ThinkingBudget = genai.Ptr[int32](0)
	} else if reasoning.Effort != "" {
		thinkingConfig.ThinkingLevel = genai.ThinkingLevel(strings.ToUpper(string(reasoning.Effort)))
	}

	if reasoning.BudgetTokens != nil {
		thinkingConfig.ThinkingBudget = genai.Ptr(int32(*reasoning.BudgetTokens))
	}

	return thinkingConfig
}

// buildContents 把消息映射为 Content，assistant 映射为 model 角色，tool 结果映射为 functionResponse
func buildContents(messages []core.Message, provider string) ([]*genai.Content, *genai.Content, error) {
	contents := []*genai.Content{}
	systemParts := []*genai.Part{}
	calls := map[string]core.ContentPart{}

	for _, message := range messages {
		switch message.Role {
		case core.RoleSystem:
			for _, part := range message.Content {
				if part.Type == core.PartText && part.Text != "" {
					systemParts = append(systemParts, &genai.Part{Text: part.Text})
				}
			}
		case core.RoleUser:
			parts, err := buildUserParts(message.Content, provider)
			if err != nil {
				return nil, nil, err
			}

			contents = append(contents, &genai.Content{Role: genai.RoleUser, Parts: parts})
		case core.RoleAssistant:
			parts, err := buildModelParts(message.Content, calls)
			if err != nil {
				return nil, nil, err
			}

			contents = append(contents, &genai.Content{Role: genai.RoleModel, Parts: parts})
		case core.RoleTool:
			parts := []*genai.Part{}

			for _, part := range message.Content {
				if part.Type != core.PartToolResult {
					continue
				}

				call, exists := calls[part.ToolCallID]
				if !exists {
					return nil, nil, core.NewError(core.CategoryConfigInvalid, "Gemini 工具结果缺少对应的工具调用", provider)
				}

				delete(calls, part.ToolCallID)
				responseKey := "output"
				if part.IsError {
					responseKey = "error"
				}

				parts = append(parts, &genai.Part{FunctionResponse: &genai.FunctionResponse{
					ID:       resolveVendorCallID(call),
					Name:     call.Name,
					Response: map[string]any{responseKey: part.Content},
				}})
			}

			contents = append(contents, &genai.Content{Role: genai.RoleUser, Parts: parts})
		}
	}

	if len(systemParts) == 0 {
		return contents, nil, nil
	}

	return contents, &genai.Content{Parts: systemParts}, nil
}

// buildModelParts 按片段顺序映射 assistant 文本、思考片段与历史函数调用，只有签名的 reasoning 片段把签名挂到紧随其后的文本或函数调用上
func buildModelParts(contentParts []core.ContentPart, calls map[string]core.ContentPart) ([]*genai.Part, error) {
	parts := []*genai.Part{}
	var pendingSignature []byte

	for _, part := range contentParts {
		switch part.Type {
		case core.PartText:
			parts = append(parts, &genai.Part{Text: part.Text, ThoughtSignature: pendingSignature})
			pendingSignature = nil
		case core.PartToolCall:
			args := map[string]any{}
			if strings.TrimSpace(part.Arguments) != "" {
				if err := json.Unmarshal([]byte(part.Arguments), &args); err != nil {
					return nil, core.WrapError(core.CategoryConfigInvalid, "tool_call.arguments 不是合法 JSON 对象："+part.ID, "", err)
				}
			}

			if args == nil || validateNumbers(args) != nil {
				return nil, core.NewError(core.CategoryConfigInvalid, "工具参数必须是 JSON 对象且整数不得超出安全范围", "")
			}

			calls[part.ID] = part
			parts = append(parts, &genai.Part{
				FunctionCall:     &genai.FunctionCall{ID: resolveVendorCallID(part), Name: part.Name, Args: args},
				ThoughtSignature: pendingSignature,
			})
			pendingSignature = nil
		case core.PartReasoning:
			parts = appendPendingSignature(parts, pendingSignature)
			pendingSignature = nil

			signature, err := decodeSignature(part.Signature)
			if err != nil {
				return nil, err
			}

			if part.ReasoningText != nil {
				parts = append(parts, &genai.Part{Text: *part.ReasoningText, Thought: true, ThoughtSignature: signature})
				continue
			}

			pendingSignature = signature
		}
	}

	return appendPendingSignature(parts, pendingSignature), nil
}

// appendPendingSignature 后面没有可挂签名的片段时，以空文本片段单独发送签名
func appendPendingSignature(parts []*genai.Part, signature []byte) []*genai.Part {
	if signature == nil {
		return parts
	}

	return append(parts, &genai.Part{Text: "", ThoughtSignature: signature})
}

// hasReasoningParts 判断消息中是否含 reasoning 片段
func hasReasoningParts(messages []core.Message) bool {
	for _, message := range messages {
		for _, part := range message.Content {
			if part.Type == core.PartReasoning {
				return true
			}
		}
	}

	return false
}

// partDataKeys Gemini 片段的数据字段，片段只有 thoughtSignature 而没有这些字段时补空文本
var partDataKeys = []string{
	"text",
	"functionCall",
	"functionResponse",
	"inlineData",
	"fileData",
	"executableCode",
	"codeExecutionResult",
}

// fillSignatureOnlyParts 为请求体中只带 thoughtSignature 的片段补上 text 为空字符串
func fillSignatureOnlyParts(body map[string]any) map[string]any {
	for _, content := range toMapList(body["contents"]) {
		for _, part := range toMapList(content["parts"]) {
			if part["thoughtSignature"] == nil || hasAnyKey(part, partDataKeys) {
				continue
			}

			part["text"] = ""
		}
	}

	return body
}

// toMapList 把 SDK 转换后的对象数组统一为 []map[string]any，跳过非对象元素
func toMapList(value any) []map[string]any {
	switch typed := value.(type) {
	case []map[string]any:
		return typed
	case []any:
		result := []map[string]any{}

		for _, element := range typed {
			elementMap, isMap := element.(map[string]any)
			if isMap {
				result = append(result, elementMap)
			}
		}

		return result
	default:
		return nil
	}
}

// hasAnyKey 判断对象是否含任一指定键
func hasAnyKey(values map[string]any, keys []string) bool {
	for _, key := range keys {
		if _, exists := values[key]; exists {
			return true
		}
	}

	return false
}

// decodeSignature 把标准 base64 编码的签名解码为 SDK 使用的 bytes，nil 表示没有签名
func decodeSignature(signature *string) ([]byte, error) {
	if signature == nil {
		return nil, nil
	}

	decoded, err := base64.StdEncoding.DecodeString(*signature)
	if err != nil {
		return nil, core.WrapError(core.CategoryConfigInvalid, "reasoning.signature 不是合法的 base64", "", err)
	}

	return decoded, nil
}

// buildUserParts 映射文本、图片与文件，base64 来源解码为 inlineData，URL 与 fileId 来源映射为 fileData
func buildUserParts(contentParts []core.ContentPart, provider string) ([]*genai.Part, error) {
	parts := []*genai.Part{}

	for _, part := range contentParts {
		if part.Type == core.PartText {
			parts = append(parts, &genai.Part{Text: part.Text})
			continue
		}

		if part.Type == core.PartFile {
			filePart, err := buildFilePart(part, provider)
			if err != nil {
				return nil, err
			}

			parts = append(parts, filePart)
			continue
		}

		if part.Type != core.PartImage {
			continue
		}

		if part.URL != "" {
			parts = append(parts, &genai.Part{FileData: &genai.FileData{FileURI: part.URL, MIMEType: part.MimeType}})
			continue
		}

		data, err := base64.StdEncoding.DecodeString(part.Base64)
		if err != nil {
			return nil, core.WrapError(core.CategoryConfigInvalid, "image.base64 不是合法的 base64", "", err)
		}

		parts = append(parts, &genai.Part{InlineData: &genai.Blob{Data: data, MIMEType: part.MimeType}})
	}

	return parts, nil
}

// buildFilePart 映射 file 片段，filename 不映射为 displayName；SDK 的 inlineData.data 为 bytes，需先解码再由 SDK 编码
func buildFilePart(part core.ContentPart, provider string) (*genai.Part, error) {
	if part.Base64 == "" {
		return &genai.Part{FileData: &genai.FileData{FileURI: core.FirstNonEmpty(part.URL, part.FileID), MIMEType: part.MimeType}}, nil
	}

	data, err := base64.StdEncoding.DecodeString(part.Base64)
	if err != nil {
		return nil, core.WrapError(core.CategoryConfigInvalid, "file.base64 不是合法的 base64", provider, err)
	}

	return &genai.Part{InlineData: &genai.Blob{Data: data, MIMEType: part.MimeType}}, nil
}

// collectedPart 一个厂商片段映射出的内容片段，hasSignature 表示对应厂商片段带 thoughtSignature
type collectedPart struct {
	part         core.ContentPart
	hasSignature bool
}

// normalizeArgumentZeros 将参数中的负零转换为统一的 JSON 数字零。
func normalizeArgumentZeros(value any) any {
	switch current := value.(type) {
	case float64:
		if current == 0 {
			return float64(0)
		}
	case map[string]any:
		for key, child := range current {
			current[key] = normalizeArgumentZeros(child)
		}
	case []any:
		for index, child := range current {
			current[index] = normalizeArgumentZeros(child)
		}
	}

	return value
}

// collectParts 按顺序提取首个候选的思考、文本与函数调用片段，缺少 id 的函数调用按出现顺序生成 gemini_call_<序号>
func collectParts(response *genai.GenerateContentResponse, usedIDs map[string]bool) ([]collectedPart, string) {
	collected := []collectedPart{}

	if response == nil || len(response.Candidates) == 0 || response.Candidates[0] == nil {
		return collected, ""
	}

	candidate := response.Candidates[0]

	if candidate.Content == nil {
		return collected, string(candidate.FinishReason)
	}

	for _, part := range candidate.Content.Parts {
		if part == nil {
			continue
		}

		signature := encodeSignature(part.ThoughtSignature)
		hasSignature := signature != nil

		if part.Thought {
			reasoning := core.ReasoningPart("", core.StringPtr(part.Text), signature, false)
			collected = append(collected, collectedPart{part: reasoning, hasSignature: hasSignature})
			continue
		}

		// 非 thought 片段带签名时，先产生只含签名的 reasoning 片段，再产生片段本身
		if hasSignature {
			collected = append(collected, collectedPart{part: core.ReasoningPart("", nil, signature, false), hasSignature: true})
		}

		if part.FunctionCall != nil {
			callID := part.FunctionCall.ID
			for ordinal := len(usedIDs); callID == "" || usedIDs[callID]; ordinal++ {
				callID = "gemini_call_" + strconv.Itoa(ordinal)
			}

			usedIDs[callID] = true
			arguments := "{}"

			if part.FunctionCall.Args != nil {
				encoded, err := core.CompactJSON(normalizeArgumentZeros(part.FunctionCall.Args))
				if err == nil {
					arguments = encoded
				}
			}

			call := core.ToolCallPart(callID, part.FunctionCall.Name, arguments)
			call.IDSource = "local"
			if part.FunctionCall.ID != "" {
				call.IDSource = "vendor"
				call.VendorID = part.FunctionCall.ID
			}
			collected = append(collected, collectedPart{part: call, hasSignature: hasSignature})
			continue
		}

		if part.InlineData != nil || part.FileData != nil || part.ExecutableCode != nil || part.CodeExecutionResult != nil || part.FunctionResponse != nil {
			continue
		}

		// 只带签名的空文本片段只产生 reasoning 片段
		if hasSignature && part.Text == "" {
			continue
		}

		collected = append(collected, collectedPart{part: core.TextPart(part.Text), hasSignature: hasSignature})
	}

	return collected, string(candidate.FinishReason)
}

// encodeSignature 把 SDK 解码后的签名按标准 base64 重新编码，没有签名时返回 nil
func encodeSignature(signature []byte) *string {
	if len(signature) == 0 {
		return nil
	}

	return core.StringPtr(base64.StdEncoding.EncodeToString(signature))
}

func mapUsage(usage *genai.GenerateContentResponseUsageMetadata, fields *usageFields) core.Usage {
	if usage == nil {
		return core.Usage{}
	}

	readCount := func(name string, value int32) *int64 {
		if value == 0 && fields.counts[name] == nil {
			return nil
		}

		return core.Int64Ptr(int64(value))
	}

	return core.Usage{
		InputTokens:       readCount("promptTokenCount", usage.PromptTokenCount),
		OutputTokens:      readCount("candidatesTokenCount", usage.CandidatesTokenCount),
		CachedInputTokens: readCount("cachedContentTokenCount", usage.CachedContentTokenCount),
		ReasoningTokens:   readCount("thoughtsTokenCount", usage.ThoughtsTokenCount),
		TotalTokens:       readCount("totalTokenCount", usage.TotalTokenCount),
	}
}

func isFinishReason(reason string) bool {
	return strings.TrimSpace(reason) != "" && reason != "FINISH_REASON_UNSPECIFIED"
}

func readBlockReason(response *genai.GenerateContentResponse) string {
	if response.PromptFeedback == nil {
		return ""
	}

	reason := string(response.PromptFeedback.BlockReason)
	if strings.TrimSpace(reason) == "" || reason == "BLOCK_REASON_UNSPECIFIED" || reason == "BLOCKED_REASON_UNSPECIFIED" {
		return ""
	}

	return reason
}

func resolveFinish(reason string, blockReason string, hasToolCall bool) (core.FinishReason, *string) {
	if !isFinishReason(reason) {
		if blockReason != "" {
			return core.FinishContentFilter, core.StringPtr(blockReason)
		}

		reason = ""
	}

	return mapFinishReason(reason, hasToolCall), core.NonEmptyStringPtr(reason)
}

// mapFinishReason 含函数调用时为 tool_calls，其余按 finishReason 映射
func mapFinishReason(finishReason string, hasToolCall bool) core.FinishReason {
	if hasToolCall && finishReason == "STOP" {
		return core.FinishToolCalls
	}

	switch {
	case finishReason == "STOP":
		return core.FinishStop
	case finishReason == "MAX_TOKENS":
		return core.FinishLength
	case slices.Contains(contentFilterReasons, finishReason):
		return core.FinishContentFilter
	default:
		return core.FinishOther
	}
}

// hasToolCall 判断内容片段中是否有工具调用
func hasToolCall(parts []core.ContentPart) bool {
	for _, part := range parts {
		if part.Type == core.PartToolCall {
			return true
		}
	}

	return false
}

// mapError 把 genai.APIError 按状态码映射，400 且详情含 API_KEY_INVALID 视为认证失败
func (c *Client) mapError(ctx context.Context, err error) *core.Error {
	var apiErr genai.APIError
	if errors.As(err, &apiErr) {
		details, _ := json.Marshal(apiErr.Details)
		isAuthFailure := apiErr.Code == 400 && strings.Contains(string(details), "API_KEY_INVALID")
		category, isRetriable := core.ClassifyHTTPStatus(apiErr.Code, false, isAuthFailure)

		return core.WrapError(category, core.FirstNonEmpty(apiErr.Message, "Gemini 请求失败"), c.config.Name, err).
			WithStatusCode(apiErr.Code).
			WithVendorCode(apiErr.Status).
			WithRetriable(isRetriable)
	}

	if errors.Is(err, io.ErrUnexpectedEOF) && ctx.Err() == nil {
		return core.WrapError(core.CategoryNetworkError, "Gemini 连接中断", c.config.Name, err).WithRetriable(true)
	}

	if transportErr := core.ClassifyTransportError(ctx, err, c.config.Name); transportErr != nil {
		return transportErr
	}

	return core.WrapError(core.CategoryProviderError, "Gemini 请求失败", c.config.Name, err)
}
