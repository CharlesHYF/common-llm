// 记录本轮请求的派发、计量、终止原因及服务等级回执
// 创建日期：2026-12-31
// 修改日期：2026-12-31

package core

import "encoding/json"

// ExecutionInfo 按实际证据记录单次调用结果，未知的确认状态和速度保持为空。
type ExecutionInfo struct {
	Dispatch             string  `json:"dispatch"`
	FailureConfirmed     *bool   `json:"failureConfirmed"`
	VendorFinishReason   *string `json:"vendorFinishReason"`
	Truncated            *bool   `json:"truncated"`
	Filtered             *bool   `json:"filtered"`
	Usage                any     `json:"usage"`
	RequestedServiceTier *string `json:"requestedServiceTier"`
	EffectiveServiceTier *string `json:"effectiveServiceTier"`
	EffectiveFast        *bool   `json:"effectiveFast"`
	HasOutput            bool    `json:"-"`
}

// RecordTier 仅根据服务端实际回执判断速度。
func (info *ExecutionInfo) RecordTier(value string) {
	switch value {
	case "fast", "priority":
		info.EffectiveFast = BoolPtr(true)
	case "default", "standard", "flex":
		info.EffectiveFast = BoolPtr(false)
	case "auto", "scale":
		info.EffectiveFast = nil
	default:
		return
	}

	info.EffectiveServiceTier = StringPtr(value)
}

// MarshalJSON 导出计量详情时保留缓存写入量，原有响应的序列化不变。
func (info ExecutionInfo) MarshalJSON() ([]byte, error) {
	type executionFields ExecutionInfo
	fields := executionFields(info)
	switch usage := info.Usage.(type) {
	case Usage:
		fields.Usage = struct {
			Usage
			CacheWrite *int64 `json:"cacheWriteTokens"`
		}{usage, usage.CacheWriteTokens}
	case *AgentUsage:
		if usage != nil {
			fields.Usage = struct {
				*AgentUsage
				CacheWrite *int64 `json:"cacheWriteTokens"`
			}{usage, usage.CacheWriteTokens}
		}
	}

	return json.Marshal(fields)
}
