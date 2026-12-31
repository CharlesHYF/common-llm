// 模型调用的请求、响应、内容片段与用量结构
// 创建日期：2026-11-16
// 修改日期：2026-12-31

package core

import (
	"encoding/json"
	"slices"
	"strings"
)

// MessageRole 消息角色。
type MessageRole string

const (
	RoleSystem    MessageRole = "system"
	RoleUser      MessageRole = "user"
	RoleAssistant MessageRole = "assistant"
	RoleTool      MessageRole = "tool"
)

// ContentPartType 内容片段类型。
type ContentPartType string

const (
	PartText       ContentPartType = "text"
	PartImage      ContentPartType = "image"
	PartToolCall   ContentPartType = "tool_call"
	PartToolResult ContentPartType = "tool_result"
	PartReasoning  ContentPartType = "reasoning"
	PartFile       ContentPartType = "file"
)

// ToolChoiceType 工具选择方式。
type ToolChoiceType string

const (
	ToolChoiceAuto     ToolChoiceType = "auto"
	ToolChoiceNone     ToolChoiceType = "none"
	ToolChoiceRequired ToolChoiceType = "required"
	ToolChoiceTool     ToolChoiceType = "tool"
)

// ResponseFormatType 输出格式类型。
type ResponseFormatType string

const (
	ResponseFormatText       ResponseFormatType = "text"
	ResponseFormatJSONSchema ResponseFormatType = "json_schema"
)

// ReasoningEffort 统一的思考强度档位，Provider 不支持的档位报 SDK_UNSUPPORTED_FEATURE。
type ReasoningEffort string

const (
	ReasoningEffortNone       ReasoningEffort = "none"
	ReasoningEffortMinimal    ReasoningEffort = "minimal"
	ReasoningEffortLow        ReasoningEffort = "low"
	ReasoningEffortMedium     ReasoningEffort = "medium"
	ReasoningEffortHigh       ReasoningEffort = "high"
	ReasoningEffortXHigh      ReasoningEffort = "xhigh"
	ReasoningEffortMax        ReasoningEffort = "max"
	ReasoningEffortUltra      ReasoningEffort = "ultra"
	ReasoningEffortPersistent ReasoningEffort = "persistent"
)

// CacheControlType 缓存断点类型，只允许 ephemeral，其他取值在公共校验中报 CONFIG_INVALID。
type CacheControlType string

const (
	CacheControlEphemeral CacheControlType = "ephemeral"
)

// CacheTTL 缓存断点的存活时间，为空表示不发送，由厂商按 5m 处理。
type CacheTTL string

const (
	CacheTTL5m CacheTTL = "5m"
	CacheTTL1h CacheTTL = "1h"
)

// CacheControl 缓存断点，只有 Anthropic 映射为同位置块的 cache_control，OpenAI 与 Gemini 报 SDK_UNSUPPORTED_FEATURE。
type CacheControl struct {
	Type CacheControlType `json:"type"`
	TTL  CacheTTL         `json:"ttl,omitempty"`
}

// FinishReason 统一的结束原因。
type FinishReason string

const (
	FinishStop          FinishReason = "stop"
	FinishLength        FinishReason = "length"
	FinishToolCalls     FinishReason = "tool_calls"
	FinishContentFilter FinishReason = "content_filter"
	FinishOther         FinishReason = "other"
)

// ModelRequest 统一的模型调用请求。
type ModelRequest struct {
	ModelInfo          *ModelInfo        `json:"-"`
	Provider           string            `json:"provider"`
	Model              string            `json:"model,omitempty"`
	Messages           []Message         `json:"messages"`
	Temperature        *float64          `json:"temperature,omitempty"`
	MaxOutputTokens    *int64            `json:"maxOutputTokens,omitempty"`
	TimeoutSeconds     *float64          `json:"timeoutSeconds,omitempty"`
	Tools              []ToolDefinition  `json:"tools,omitempty"`
	ToolChoice         *ToolChoice       `json:"toolChoice,omitempty"`
	ResponseFormat     *ResponseFormat   `json:"responseFormat,omitempty"`
	Reasoning          *Reasoning        `json:"reasoning,omitempty"`
	ProviderOptions    map[string]any    `json:"providerOptions,omitempty"`
	IncludeRawResponse bool              `json:"includeRawResponse,omitempty"`
	TraceID            string            `json:"traceId,omitempty"`
	RequestID          string            `json:"requestId,omitempty"`
	Metadata           map[string]string `json:"metadata,omitempty"`
}

// Reasoning 思考参数，Effort 与 BudgetTokens 互斥，IncludeContent 为 false 时不发送对应参数。
type Reasoning struct {
	Fast           *bool           `json:"fast,omitempty"`
	ServiceTier    string          `json:"serviceTier,omitempty"`
	SummaryMode    string          `json:"summaryMode,omitempty"`
	Ultracode      *bool           `json:"ultracode,omitempty"`
	Effort         ReasoningEffort `json:"effort,omitempty"`
	BudgetTokens   *int64          `json:"budgetTokens,omitempty"`
	IncludeContent bool            `json:"includeContent,omitempty"`
}

// IsEmpty 判断思考参数是否为空，为空时不发送任何思考参数。
func (r *Reasoning) IsEmpty() bool {
	return r == nil || (r.Effort == "" && r.BudgetTokens == nil && !r.IncludeContent && r.SummaryMode == "" && r.Ultracode == nil)
}

// ResolveTier 校验服务等级与模型声明，快速模式独立于思考档位。
func (r *Reasoning) ResolveTier(protocol string, model *ModelInfo, provider string) (string, error) {
	if r == nil || (r.Fast == nil && r.ServiceTier == "") {
		return "", nil
	}
	isFast := (r.Fast != nil && *r.Fast) || r.ServiceTier == "fast" || r.ServiceTier == "priority"

	if (r.Fast != nil && r.ServiceTier != "") || (isFast && model != nil && model.SupportsFastMode != nil && !*model.SupportsFastMode) {
		return "", NewError(CategoryConfigInvalid, "快速模式不可用或与服务等级冲突", provider)
	}
	if protocol == AgentClaudeCode && r.Fast != nil {
		return "", nil
	}
	if protocol == "anthropic" || protocol == "gemini" {
		accelerated := "priority"
		if protocol == "anthropic" {
			accelerated = "fast"
		}

		selected := r.ServiceTier
		if r.Fast != nil {
			selected = "standard"
			if *r.Fast {
				selected = accelerated
			}
		}

		if selected != "standard" && (selected != accelerated || (model != nil && len(model.ServiceTiers) > 0 && !slices.Contains(model.ServiceTiers, selected))) {
			return "", NewError(CategoryConfigInvalid, "模型不支持请求的速度", provider)
		}

		return selected, nil
	}

	if protocol != AgentCodex && protocol != "openai" {
		return "", NewError(CategoryConfigInvalid, "当前协议不支持该服务等级", provider)
	}
	var tiers []string
	if model != nil {
		tiers = model.ServiceTiers
	}
	tier := r.ServiceTier
	if r.Fast != nil {
		tier = "default"
		if *r.Fast {
			tier = "priority"
			if slices.Contains(tiers, "fast") || (protocol == AgentCodex && !slices.Contains(tiers, "priority")) {
				tier = "fast"
			}
		}
	}
	supported := []string{"default", "fast", "priority"}
	if protocol == "openai" {
		supported = append(supported, "auto", "flex", "scale")
	}
	if !slices.Contains(supported, tier) || (tier != "default" && len(tiers) > 0 && !slices.Contains(tiers, tier)) {
		return "", NewError(CategoryConfigInvalid, "模型不支持请求的服务等级", provider)
	}
	return tier, nil
}

// Message 一条对话消息。
type Message struct {
	origin  *ModelOrigin
	Role    MessageRole   `json:"role"`
	Content []ContentPart `json:"content"`
}

// ContentPart 内容片段，按 Type 决定哪些字段有效；reasoning 片段的 ID 为空表示厂商未提供条目 ID。
type ContentPart struct {
	IDSource   string `json:"-"`
	VendorID   string `json:"-"`
	Type       ContentPartType
	Text       string
	URL        string
	Base64     string
	MimeType   string
	ID         string
	Name       string
	Arguments  string
	ToolCallID string
	Content    string
	IsError    bool
	// ReasoningText reasoning 片段的思考摘要或思考文本，nil 表示厂商未返回
	ReasoningText *string
	// Signature reasoning 片段的厂商签名或加密内容，nil 表示厂商未返回
	Signature *string
	// Redacted reasoning 片段是否为厂商脱敏的思考块
	Redacted bool
	// FileID file 片段引用的厂商 Files API 文件 ID，Gemini 为 File.uri
	FileID string
	// Filename file 片段的文件名提示，只有 OpenAI 在 base64 来源时发送
	Filename string
	// CacheControl text、image、file、tool_call、tool_result 片段的缓存断点，nil 表示不设断点
	CacheControl *CacheControl
}

// contentPartJSON 内容片段的序列化形态，可选字段为空时不输出
type contentPartJSON struct {
	Type         ContentPartType `json:"type"`
	Text         *string         `json:"text,omitempty"`
	URL          *string         `json:"url,omitempty"`
	Base64       *string         `json:"base64,omitempty"`
	MimeType     *string         `json:"mimeType,omitempty"`
	FileID       *string         `json:"fileId,omitempty"`
	Filename     *string         `json:"filename,omitempty"`
	ID           *string         `json:"id,omitempty"`
	Name         *string         `json:"name,omitempty"`
	Arguments    *string         `json:"arguments,omitempty"`
	ToolCallID   *string         `json:"toolCallId,omitempty"`
	Content      *string         `json:"content,omitempty"`
	IsError      *bool           `json:"isError,omitempty"`
	Signature    *string         `json:"signature,omitempty"`
	Redacted     *bool           `json:"redacted,omitempty"`
	CacheControl *CacheControl   `json:"cacheControl,omitempty"`
}

// reasoningPartJSON reasoning 片段的序列化形态，五个键固定输出
type reasoningPartJSON struct {
	Type      ContentPartType `json:"type"`
	ID        *string         `json:"id"`
	Text      *string         `json:"text"`
	Signature *string         `json:"signature"`
	Redacted  bool            `json:"redacted"`
}

// MarshalJSON 按片段类型输出契约字段。
func (p ContentPart) MarshalJSON() ([]byte, error) {
	if p.Type == PartReasoning {
		return json.Marshal(reasoningPartJSON{
			Type:      p.Type,
			ID:        NonEmptyStringPtr(p.ID),
			Text:      p.ReasoningText,
			Signature: p.Signature,
			Redacted:  p.Redacted,
		})
	}

	encoded := contentPartJSON{Type: p.Type}

	switch p.Type {
	case PartText:
		encoded.Text = StringPtr(p.Text)
		encoded.CacheControl = p.CacheControl
	case PartImage:
		encoded.URL = NonEmptyStringPtr(p.URL)
		encoded.Base64 = NonEmptyStringPtr(p.Base64)
		encoded.MimeType = NonEmptyStringPtr(p.MimeType)
		encoded.CacheControl = p.CacheControl
	case PartFile:
		encoded.MimeType = NonEmptyStringPtr(p.MimeType)
		encoded.Base64 = NonEmptyStringPtr(p.Base64)
		encoded.URL = NonEmptyStringPtr(p.URL)
		encoded.FileID = NonEmptyStringPtr(p.FileID)
		encoded.Filename = NonEmptyStringPtr(p.Filename)
		encoded.CacheControl = p.CacheControl
	case PartToolCall:
		encoded.ID = StringPtr(p.ID)
		encoded.Name = StringPtr(p.Name)
		encoded.Arguments = StringPtr(p.Arguments)
		encoded.CacheControl = p.CacheControl
	case PartToolResult:
		encoded.ToolCallID = StringPtr(p.ToolCallID)
		encoded.Content = StringPtr(p.Content)
		encoded.IsError = BoolPtr(p.IsError)
		encoded.CacheControl = p.CacheControl
	}

	return json.Marshal(encoded)
}

// UnmarshalJSON 解析契约 JSON 形态的内容片段。
func (p *ContentPart) UnmarshalJSON(raw []byte) error {
	var decoded contentPartJSON
	if err := json.Unmarshal(raw, &decoded); err != nil {
		return err
	}

	// 所有片段类型都保留 cacheControl，reasoning 片段出现时由公共校验报错
	*p = ContentPart{
		Type:         decoded.Type,
		CacheControl: decoded.CacheControl,
	}

	if decoded.Type == PartReasoning {
		p.ID = derefString(decoded.ID)
		p.ReasoningText = decoded.Text
		p.Signature = decoded.Signature
		p.Redacted = decoded.Redacted != nil && *decoded.Redacted
		return nil
	}

	p.Text = derefString(decoded.Text)
	p.URL = derefString(decoded.URL)
	p.Base64 = derefString(decoded.Base64)
	p.MimeType = derefString(decoded.MimeType)
	p.FileID = derefString(decoded.FileID)
	p.Filename = derefString(decoded.Filename)
	p.ID = derefString(decoded.ID)
	p.Name = derefString(decoded.Name)
	p.Arguments = derefString(decoded.Arguments)
	p.ToolCallID = derefString(decoded.ToolCallID)
	p.Content = derefString(decoded.Content)

	if decoded.IsError != nil {
		p.IsError = *decoded.IsError
	}

	return nil
}

// derefString 读取可空字符串，nil 返回空字符串
func derefString(value *string) string {
	if value == nil {
		return ""
	}

	return *value
}

// TextPart 创建文本片段。
func TextPart(text string) ContentPart {
	return ContentPart{
		Type: PartText,
		Text: text,
	}
}

// ImageURLPart 创建 URL 形式的图片片段。
func ImageURLPart(imageURL string) ContentPart {
	return ContentPart{
		Type: PartImage,
		URL:  imageURL,
	}
}

// ImageBase64Part 创建 base64 形式的图片片段。
func ImageBase64Part(base64Data string, mimeType string) ContentPart {
	return ContentPart{
		Type:     PartImage,
		Base64:   base64Data,
		MimeType: mimeType,
	}
}

// FileBase64Part 创建 base64 形式的文件片段，base64Data 为不带 data: 前缀的标准 base64，filename 可为空。
func FileBase64Part(base64Data string, mimeType string, filename string) ContentPart {
	return ContentPart{
		Type:     PartFile,
		Base64:   base64Data,
		MimeType: mimeType,
		Filename: filename,
	}
}

// FileURLPart 创建 URL 形式的文件片段，本库不下载 URL 内容。
func FileURLPart(fileURL string, mimeType string) ContentPart {
	return ContentPart{
		Type:     PartFile,
		URL:      fileURL,
		MimeType: mimeType,
	}
}

// FileIDPart 创建引用厂商 Files API 文件的片段，Gemini 传入 File.uri。
func FileIDPart(fileID string, mimeType string) ContentPart {
	return ContentPart{
		Type:     PartFile,
		FileID:   fileID,
		MimeType: mimeType,
	}
}

// ToolCallPart 创建 assistant 消息中的工具调用片段，arguments 为 JSON 字符串。
func ToolCallPart(callID string, name string, arguments string) ContentPart {
	return ContentPart{
		Type:      PartToolCall,
		ID:        callID,
		Name:      name,
		Arguments: arguments,
	}
}

// ToolResultPart 创建 tool 消息中的工具结果片段。
func ToolResultPart(toolCallID string, content string, isError bool) ContentPart {
	return ContentPart{
		Type:       PartToolResult,
		ToolCallID: toolCallID,
		Content:    content,
		IsError:    isError,
	}
}

// ReasoningPart 创建 reasoning 片段，itemID 为空或 text、signature 为 nil 表示厂商未返回。
func ReasoningPart(itemID string, text *string, signature *string, isRedacted bool) ContentPart {
	return ContentPart{
		Type:          PartReasoning,
		ID:            itemID,
		ReasoningText: text,
		Signature:     signature,
		Redacted:      isRedacted,
	}
}

// TextMessage 创建只含一段文本的消息。
func TextMessage(role MessageRole, text string) Message {
	return Message{
		Role:    role,
		Content: []ContentPart{TextPart(text)},
	}
}

// ToolDefinition 可供模型调用的函数工具定义，Parameters 为 JSON Schema 对象。
type ToolDefinition struct {
	Name        string         `json:"name"`
	Description string         `json:"description,omitempty"`
	Parameters  map[string]any `json:"parameters"`
	// CacheControl 工具定义的缓存断点，nil 表示不设断点
	CacheControl *CacheControl `json:"cacheControl,omitempty"`
}

// ToolChoice 工具选择策略，Type 为 tool 时 Name 必填。
type ToolChoice struct {
	Type ToolChoiceType `json:"type"`
	Name string         `json:"name,omitempty"`
}

// ResponseFormat 输出格式，Type 为 json_schema 时 Name 与 Schema 必填。
type ResponseFormat struct {
	Type   ResponseFormatType `json:"type"`
	Name   string             `json:"name,omitempty"`
	Schema map[string]any     `json:"schema,omitempty"`
	Strict *bool              `json:"strict,omitempty"`
}

// ToolCall 模型返回的一次工具调用，Arguments 为 JSON 字符串。
type ToolCall struct {
	IDSource  string `json:"-"`
	ID        string `json:"id"`
	Name      string `json:"name"`
	Arguments string `json:"arguments"`
}

// Usage 模型用量，取不到的统计值为 nil。
type Usage struct {
	CacheWriteTokens  *int64 `json:"-"`
	InputTokens       *int64 `json:"inputTokens"`
	OutputTokens      *int64 `json:"outputTokens"`
	CachedInputTokens *int64 `json:"cachedInputTokens"`
	ReasoningTokens   *int64 `json:"reasoningTokens"`
	TotalTokens       *int64 `json:"totalTokens"`
}

// ModelResponse 统一的模型调用响应。
type ModelResponse struct {
	Execution          *ExecutionInfo `json:"-"`
	origin             *ModelOrigin
	protocol           string
	Provider           string          `json:"provider"`
	Model              *string         `json:"model"`
	ID                 *string         `json:"id"`
	ContentParts       []ContentPart   `json:"contentParts"`
	Text               string          `json:"text"`
	ToolCalls          []ToolCall      `json:"toolCalls"`
	FinishReason       FinishReason    `json:"finishReason"`
	VendorFinishReason *string         `json:"vendorFinishReason"`
	Usage              Usage           `json:"usage"`
	TraceID            string          `json:"traceId"`
	RequestID          *string         `json:"requestId"`
	RawResponse        json.RawMessage `json:"rawResponse,omitempty"`
}

// GetReasoningParts 只提取非脱敏片段中的公开文本。
func (response *ModelResponse) GetReasoningParts(includeContent bool) []string {
	texts := []string{}
	for _, part := range response.ContentParts {
		if includeContent && part.Type == PartReasoning && !part.Redacted && part.ReasoningText != nil && *part.ReasoningText != "" {
			texts = append(texts, *part.ReasoningText)
		}
	}
	return texts
}

func (response *ModelResponse) BindOrigin(origin *ModelOrigin, protocol string) {
	response.origin, response.protocol = origin, protocol
}

func (request *ModelRequest) ValidateContinuation(origin *ModelOrigin) error {
	for _, message := range request.Messages {
		if message.origin != nil && message.origin != origin {
			return NewError(CategoryConfigInvalid, "续传消息来自不同的配置实例", request.Provider)
		}
	}
	return nil
}

// Continuation 校验原提供商并保留完整消息顺序。
func (response *ModelResponse) Continuation(provider string) (Message, error) {
	if response.Provider != provider {
		return Message{}, NewError(CategoryConfigInvalid, "工具续传必须使用原提供商实例", provider)
	}
	protocol := FirstNonEmpty(response.protocol, provider)
	for _, part := range response.ContentParts {
		if part.Type != PartReasoning {
			continue
		}
		if (protocol == "anthropic" || protocol == "gemini") && (part.Signature == nil || strings.TrimSpace(*part.Signature) == "") {
			return Message{}, NewError(CategoryConfigInvalid, "思考片段缺少续传签名", provider)
		}
		if (protocol == "responses" || protocol == "openai") && strings.TrimSpace(part.ID) == "" {
			return Message{}, NewError(CategoryConfigInvalid, "思考片段缺少续传标识", provider)
		}
	}
	return Message{origin: response.origin, Role: RoleAssistant, Content: append([]ContentPart(nil), response.ContentParts...)}, nil
}

// BuildModelResponse 按内容片段汇总 text 与 toolCalls，组装完整响应。
func BuildModelResponse(provider string, model *string, responseID *string, contentParts []ContentPart, finishReason FinishReason, vendorFinishReason *string, usage Usage, traceID string, requestID *string) *ModelResponse {
	text := ""
	toolCalls := []ToolCall{}
	parts := contentParts

	if parts == nil {
		parts = []ContentPart{}
	}

	for _, part := range parts {
		if part.Type == PartText {
			text += part.Text
			continue
		}

		if part.Type == PartToolCall {
			source := part.IDSource
			if source == "" {
				source = "vendor"
			}
			toolCalls = append(toolCalls, ToolCall{
				IDSource:  source,
				ID:        part.ID,
				Name:      part.Name,
				Arguments: part.Arguments,
			})
		}
	}

	return &ModelResponse{
		Provider:           provider,
		Model:              model,
		ID:                 responseID,
		ContentParts:       parts,
		Text:               text,
		ToolCalls:          toolCalls,
		FinishReason:       finishReason,
		VendorFinishReason: vendorFinishReason,
		Execution: &ExecutionInfo{
			Dispatch:           "sent",
			FailureConfirmed:   BoolPtr(false),
			VendorFinishReason: vendorFinishReason,
			Truncated:          BoolPtr(finishReason == FinishLength),
			Filtered:           BoolPtr(finishReason == FinishContentFilter),
			Usage:              usage,
		},
		Usage:     usage,
		TraceID:   traceID,
		RequestID: requestID,
	}
}

// SumCounts 两个可空计数求和，任一为 nil 时返回 nil。
func SumCounts(first *int64, second *int64) *int64 {
	if first == nil || second == nil {
		return nil
	}

	return Int64Ptr(*first + *second)
}
