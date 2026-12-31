// 模型与 Agent 请求的公共校验与 providerOptions 合并
// 创建日期：2026-11-16
// 修改日期：2026-12-31

package core

import (
	"fmt"
	"sort"
	"strings"
	"unicode"
)

// ValidateModelRequest 校验模型请求的必填字段与片段组合是否合法。
func ValidateModelRequest(request *ModelRequest, provider string) error {
	if request == nil {
		return NewError(CategoryConfigInvalid, "ModelRequest 不能为空", provider)
	}

	if len(request.Messages) == 0 {
		return NewError(CategoryConfigInvalid, "messages 至少需要 1 条", provider)
	}

	var capabilities map[string]bool
	if request.ModelInfo != nil {
		capabilities = request.ModelInfo.Capabilities
	}

	if canUseTools, known := capabilities["tools"]; known && !canUseTools && len(request.Tools) > 0 {
		return NewError(CategorySDKUnsupportedFeature, "所选模型不支持工具调用", provider)
	}

	pending := map[string]bool{}
	for messageIndex, message := range request.Messages {
		if len(pending) > 0 && message.Role != RoleTool {
			return NewError(CategoryConfigInvalid, "工具调用缺少结果", provider)
		}
		for _, part := range message.Content {
			if canReadImages, known := capabilities["vision"]; known && !canReadImages && part.Type == PartImage {
				return NewError(CategorySDKUnsupportedFeature, "所选模型不支持图片输入", provider)
			}

			if canReadFiles, known := capabilities["file_input"]; known && !canReadFiles && part.Type == PartFile {
				return NewError(CategorySDKUnsupportedFeature, "所选模型不支持文件输入", provider)
			}

			if part.Type == PartToolResult {
				if message.Role != RoleTool || !pending[part.ToolCallID] {
					return NewError(CategoryConfigInvalid, "工具调用与结果不匹配", provider)
				}
				delete(pending, part.ToolCallID)
				continue
			}

			if part.Type != PartToolCall {
				continue
			}

			// 未收到结果的工具调用标识重复时无法关联结果
			if IsBlankToolField(part.ID) || IsBlankToolField(part.Name) || pending[part.ID] {
				return NewError(CategoryConfigInvalid, "工具调用标识或名称为空，或标识重复", provider)
			}

			if message.Role != RoleAssistant || !IsValidToolArguments(part.Arguments) {
				return NewError(CategoryConfigInvalid, "工具调用角色或参数无效", provider)
			}
			pending[part.ID] = true
		}

		if err := validateMessage(message, messageIndex, provider); err != nil {
			return err
		}
	}

	if len(pending) > 0 {
		return NewError(CategoryConfigInvalid, "工具调用缺少结果", provider)
	}

	for toolIndex, tool := range request.Tools {
		if strings.TrimSpace(tool.Name) == "" {
			return NewError(CategoryConfigInvalid, "tools 中存在空的 name", provider)
		}

		if err := validateCacheControl(tool.CacheControl, fmt.Sprintf("tools[%d]", toolIndex), provider); err != nil {
			return err
		}
	}

	if request.ToolChoice != nil {
		if err := validateToolChoice(request.ToolChoice, provider); err != nil {
			return err
		}
	}

	if request.ResponseFormat != nil {
		if err := validateResponseFormat(request.ResponseFormat, provider); err != nil {
			return err
		}
	}

	if request.TimeoutSeconds != nil && *request.TimeoutSeconds <= 0 {
		return NewError(CategoryConfigInvalid, "timeoutSeconds 必须大于 0", provider)
	}

	if request.Reasoning != nil {
		if err := validateReasoning(request.Reasoning, provider); err != nil {
			return err
		}
	}

	return nil
}

// ValidateProtocolReasoning 校验只能通过指定协议发送的思考选项。
func ValidateProtocolReasoning(reasoning *Reasoning, provider, protocol string) error {
	if reasoning == nil {
		return nil
	}
	if reasoning.Ultracode != nil || reasoning.SummaryMode == "none" || (reasoning.SummaryMode != "" && protocol != "responses") {
		return NewError(CategoryConfigInvalid, "该协议不支持请求的思考选项", provider)
	}

	switch reasoning.Effort {
	case ReasoningEffortPersistent, ReasoningEffortUltra:
		return NewError(CategoryConfigInvalid, "该协议不支持请求的思考档位", provider)
	case ReasoningEffortXHigh, ReasoningEffortMax:
		if protocol == "gemini" {
			return NewError(CategoryConfigInvalid, "该协议不支持请求的思考档位", provider)
		}
	}
	return nil
}

// validateReasoning 校验思考参数的取值与字段组合，在 Provider 映射之前执行
func validateReasoning(reasoning *Reasoning, provider string) error {
	switch reasoning.Effort {
	case "", ReasoningEffortNone, ReasoningEffortMinimal, ReasoningEffortLow, ReasoningEffortMedium, ReasoningEffortHigh, ReasoningEffortXHigh, ReasoningEffortMax, ReasoningEffortUltra, ReasoningEffortPersistent:
	default:
		return NewError(CategoryConfigInvalid, "reasoning.effort 取值非法："+string(reasoning.Effort), provider)
	}

	switch reasoning.SummaryMode {
	case "":
	case "none", "auto", "concise", "detailed":
		if reasoning.Effort == ReasoningEffortNone {
			return NewError(CategoryConfigInvalid, "关闭思考时不能设置摘要", provider)
		}
	default:
		return NewError(CategoryConfigInvalid, "摘要参数无效", provider)
	}

	if reasoning.Effort != "" && reasoning.BudgetTokens != nil {
		return NewError(CategoryConfigInvalid, "reasoning.effort 与 reasoning.budgetTokens 不能同时传入", provider)
	}

	if reasoning.Effort == ReasoningEffortNone && reasoning.IncludeContent {
		return NewError(CategoryConfigInvalid, "reasoning.effort 为 none 时 includeContent 不能为 true", provider)
	}

	if reasoning.BudgetTokens != nil && *reasoning.BudgetTokens <= 0 {
		return NewError(CategoryConfigInvalid, "reasoning.budgetTokens 必须大于 0", provider)
	}

	return nil
}

// validateMessage 校验单条消息的角色与片段
func validateMessage(message Message, messageIndex int, provider string) error {
	switch message.Role {
	case RoleSystem, RoleUser, RoleAssistant, RoleTool:
	default:
		return NewError(CategoryConfigInvalid, fmt.Sprintf("messages[%d].role 取值非法：%s", messageIndex, message.Role), provider)
	}

	if len(message.Content) == 0 {
		return NewError(CategoryConfigInvalid, fmt.Sprintf("messages[%d].content 至少需要 1 个片段", messageIndex), provider)
	}

	for _, part := range message.Content {
		if err := validateContentPart(message.Role, part, messageIndex, provider); err != nil {
			return err
		}

		if err := validatePartCacheControl(part, messageIndex, provider); err != nil {
			return err
		}

		// 空文本的 system 片段会被跳过，不能承载缓存断点
		if message.Role == RoleSystem && part.Type == PartText && part.Text == "" && part.CacheControl != nil {
			return NewError(CategoryConfigInvalid, fmt.Sprintf("messages[%d] 的空文本 system 片段不能设置 cacheControl", messageIndex), provider)
		}
	}

	return nil
}

// validatePartCacheControl reasoning 片段不定义 cacheControl，出现时报 CONFIG_INVALID，其余片段校验取值
func validatePartCacheControl(part ContentPart, messageIndex int, provider string) error {
	location := fmt.Sprintf("messages[%d] 的 %s 片段", messageIndex, part.Type)

	switch part.Type {
	case PartText, PartImage, PartFile, PartToolCall, PartToolResult:
		return validateCacheControl(part.CacheControl, location, provider)
	default:
		if part.CacheControl != nil {
			return NewError(CategoryConfigInvalid, location+"不支持 cacheControl", provider)
		}

		return nil
	}
}

// validateCacheControl 校验缓存断点的 type 与 ttl，nil 表示不设断点
func validateCacheControl(cacheControl *CacheControl, location string, provider string) error {
	if cacheControl == nil {
		return nil
	}

	if cacheControl.Type != CacheControlEphemeral {
		return NewError(CategoryConfigInvalid, location+"的 cacheControl.type 取值非法："+string(cacheControl.Type), provider)
	}

	switch cacheControl.TTL {
	case "", CacheTTL5m, CacheTTL1h:
		return nil
	default:
		return NewError(CategoryConfigInvalid, location+"的 cacheControl.ttl 取值非法："+string(cacheControl.TTL), provider)
	}
}

// HasCacheControl 判断请求的内容片段或工具定义中是否设置了缓存断点。
func HasCacheControl(request *ModelRequest) bool {
	for _, message := range request.Messages {
		for _, part := range message.Content {
			if part.CacheControl != nil {
				return true
			}
		}
	}

	for _, tool := range request.Tools {
		if tool.CacheControl != nil {
			return true
		}
	}

	return false
}

// validateContentPart 校验片段类型与所在消息角色是否匹配
func validateContentPart(role MessageRole, part ContentPart, messageIndex int, provider string) error {
	switch part.Type {
	case PartText:
		return nil
	case PartImage:
		hasURL := part.URL != ""
		hasBase64 := part.Base64 != ""

		if hasURL == hasBase64 {
			return NewError(CategoryConfigInvalid, fmt.Sprintf("messages[%d] 的 image 片段必须且只能提供 url 或 base64 之一", messageIndex), provider)
		}

		if hasBase64 && part.MimeType == "" {
			return NewError(CategoryConfigInvalid, fmt.Sprintf("messages[%d] 的 base64 图片缺少 mimeType", messageIndex), provider)
		}

		return nil
	case PartFile:
		return validateFilePart(role, part, messageIndex, provider)
	case PartToolCall:
		if role != RoleAssistant {
			return NewError(CategoryConfigInvalid, fmt.Sprintf("messages[%d] 的 tool_call 片段只能出现在 assistant 消息中", messageIndex), provider)
		}

		return nil
	case PartToolResult:
		if role != RoleTool {
			return NewError(CategoryConfigInvalid, fmt.Sprintf("messages[%d] 的 tool_result 片段只能出现在 tool 消息中", messageIndex), provider)
		}

		return nil
	case PartReasoning:
		if role != RoleAssistant {
			return NewError(CategoryConfigInvalid, fmt.Sprintf("messages[%d] 的 reasoning 片段只能出现在 assistant 消息中", messageIndex), provider)
		}

		return nil
	default:
		return NewError(CategoryConfigInvalid, fmt.Sprintf("messages[%d] 存在未知片段类型：%s", messageIndex, part.Type), provider)
	}
}

// validateFilePart 校验 file 片段的所在角色、来源个数与 mimeType，在 Provider 映射之前执行
func validateFilePart(role MessageRole, part ContentPart, messageIndex int, provider string) error {
	if role != RoleUser {
		return NewError(CategoryConfigInvalid, fmt.Sprintf("messages[%d] 的 file 片段只能出现在 user 消息中", messageIndex), provider)
	}

	sourceCount := 0

	for _, source := range []string{part.Base64, part.URL, part.FileID} {
		if source != "" {
			sourceCount++
		}
	}

	if sourceCount != 1 {
		return NewError(CategoryConfigInvalid, fmt.Sprintf("messages[%d] 的 file 片段必须且只能提供 base64、url 或 fileId 之一", messageIndex), provider)
	}

	if part.MimeType == "" {
		return NewError(CategoryConfigInvalid, fmt.Sprintf("messages[%d] 的 file 片段缺少 mimeType", messageIndex), provider)
	}

	return nil
}

// validateToolChoice 校验工具选择策略
func validateToolChoice(choice *ToolChoice, provider string) error {
	switch choice.Type {
	case ToolChoiceAuto, ToolChoiceNone, ToolChoiceRequired:
		return nil
	case ToolChoiceTool:
		if choice.Name == "" {
			return NewError(CategoryConfigInvalid, "toolChoice.type 为 tool 时 name 必填", provider)
		}

		return nil
	default:
		return NewError(CategoryConfigInvalid, "toolChoice.type 取值非法："+string(choice.Type), provider)
	}
}

// validateResponseFormat 校验输出格式
func validateResponseFormat(format *ResponseFormat, provider string) error {
	switch format.Type {
	case ResponseFormatText:
		return nil
	case ResponseFormatJSONSchema:
		if format.Name == "" || format.Schema == nil {
			return NewError(CategoryConfigInvalid, "responseFormat.type 为 json_schema 时 name 与 schema 必填", provider)
		}

		return nil
	default:
		return NewError(CategoryConfigInvalid, "responseFormat.type 取值非法："+string(format.Type), provider)
	}
}

// MergeProviderOptions 合并配置级 native_options 与请求级 providerOptions，请求级优先。
func MergeProviderOptions(configOptions map[string]any, requestOptions map[string]any) map[string]any {
	merged := map[string]any{}

	for key, value := range configOptions {
		merged[key] = value
	}

	for key, value := range requestOptions {
		merged[key] = value
	}

	return merged
}

// FindConflictingKeys 返回与已映射字段重名的键，按字母序排列。
func FindConflictingKeys(options map[string]any, mappedKeys []string) []string {
	conflicts := []string{}

	for _, mappedKey := range mappedKeys {
		if _, exists := options[mappedKey]; exists {
			conflicts = append(conflicts, mappedKey)
		}
	}

	sort.Strings(conflicts)
	return conflicts
}

// NewOptionConflictError 组装 providerOptions 键冲突错误。
func NewOptionConflictError(conflicts []string, provider string) *Error {
	return NewError(CategoryConfigInvalid, "providerOptions 与已映射字段重名："+strings.Join(conflicts, ", "), provider)
}

// NewUnsupportedReasoningError 组装 Provider 不支持某个思考参数的错误。
func NewUnsupportedReasoningError(field string, provider string) *Error {
	return NewError(CategorySDKUnsupportedFeature, "当前 Provider 不支持 reasoning 参数："+field, provider)
}

// NewUnsupportedFileError 组装 Provider 不支持某种文件来源或 mimeType 的错误。
func NewUnsupportedFileError(detail string, provider string) *Error {
	return NewError(CategorySDKUnsupportedFeature, "当前 Provider 不支持该文件输入："+detail, provider)
}

// NewUnsupportedCacheControlError 组装 Provider 不支持缓存断点的错误。
func NewUnsupportedCacheControlError(detail string, provider string) *Error {
	return NewError(CategorySDKUnsupportedFeature, "当前 Provider 不支持 cacheControl："+detail, provider)
}

// FirstNonEmpty 返回第一个非空字符串。
func FirstNonEmpty(values ...string) string {
	for _, value := range values {
		if value != "" {
			return value
		}
	}

	return ""
}

// IsBlankToolField 统一使用 Unicode 空白字符和字节顺序标记判空，不修改原始标识。
func IsBlankToolField(value string) bool {
	for _, character := range value {
		if !unicode.IsSpace(character) && character != '\ufeff' {
			return false
		}
	}

	return true
}
