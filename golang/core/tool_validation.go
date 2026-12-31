// 校验工具调用参数与厂商终止原因
// 创建日期：2026-12-31
// 修改日期：2026-12-31

package core

import (
	"encoding/json"
	"io"
	"strings"
)

func readToolValue(decoder *json.Decoder, depth int, objectOnly bool) bool {
	token, err := decoder.Token()
	if err != nil || depth > 512 || objectOnly && token != json.Delim('{') {
		return false
	}

	if token != json.Delim('{') && token != json.Delim('[') {
		return true
	}

	keys := map[string]bool{}
	for decoder.More() {
		if token == json.Delim('{') {
			field, err := decoder.Token()
			key, ok := field.(string)
			if err != nil || !ok || keys[key] {
				return false
			}
			keys[key] = true
		}

		if !readToolValue(decoder, depth+1, false) {
			return false
		}
	}
	_, err = decoder.Token()
	return err == nil
}

func IsValidToolArguments(arguments string) bool {
	if len(arguments) > 1048576 {
		return false
	}
	decoder := json.NewDecoder(strings.NewReader(arguments))
	if !readToolValue(decoder, 0, true) {
		return false
	}
	_, err := decoder.Token()
	return err == io.EOF
}

func (response *ModelResponse) invalidToolCall(message string) *Error {
	failure := NewError(CategoryProviderError, message, response.Provider)
	failure.Info.RequestID = response.RequestID
	if response.Execution != nil {
		execution := *response.Execution
		execution.FailureConfirmed = nil
		failure.Info.Execution = &execution
	}

	return failure
}

func (response *ModelResponse) ValidateToolCalls() *Error {
	if response.FinishReason == FinishLength || response.FinishReason == FinishContentFilter {
		parts := []ContentPart{}
		for _, part := range response.ContentParts {
			if part.Type != PartToolCall {
				parts = append(parts, part)
			}
		}
		response.ContentParts = parts
		response.ToolCalls = []ToolCall{}
		return nil
	}

	if (response.FinishReason == FinishToolCalls) != (len(response.ToolCalls) > 0) || len(response.ToolCalls) > 1024 {
		return response.invalidToolCall("工具调用数量或终止状态无效")
	}
	identifiers := map[string]bool{}
	for _, call := range response.ToolCalls {
		if IsBlankToolField(call.ID) || IsBlankToolField(call.Name) || identifiers[call.ID] || !IsValidToolArguments(call.Arguments) {
			return response.invalidToolCall("工具调用标识、名称或参数无效")
		}
		identifiers[call.ID] = true
	}
	return nil
}
