// 解析恢复时间并按错误证据选择操作，不执行重试或付费
// 创建日期：2026-12-31
// 修改日期：2026-12-31

package core

import (
	"net/http"
	"strconv"
	"strings"
	"time"
)

var recoveryCategories = map[string]string{
	"AUTH_FAILED":             "relogin",
	"AUTH_MISSING":            "relogin",
	"PERMISSION_DENIED":       "contact_admin",
	"RATE_LIMITED":            "retry_later",
	"QUOTA_EXCEEDED":          "check_quota",
	"CONFIG_INVALID":          "check_config",
	"MODEL_UNAVAILABLE":       "choose_model",
	"CLI_NOT_FOUND":           "install_cli",
	"CLI_VERSION_UNSUPPORTED": "update_cli",
	"TIMEOUT":                 "retry_later",
	"NETWORK_ERROR":           "retry_later",
	"CANCELLED":               "none",
}

var recoveryCodes = map[string]string{
	"credit_balance_exhausted":          "check_billing",
	"insufficient_balance":              "check_billing",
	"billing_error":                     "check_billing",
	"organization_spend_limit_exceeded": "check_organization_budget",
	"organization_usage_limit_exceeded": "check_organization_budget",
	"project_spend_limit_exceeded":      "check_project_budget",
	"api_key_spend_limit_exceeded":      "check_key_budget",
	"context_length_exceeded":           "reduce_input",
	"invalid_signature":                 "check_context",
	"content_filter":                    "change_input",
	"usage_limit_reached":               "wait_for_reset",
	"five_hour":                         "wait_for_reset",
	"seven_day":                         "wait_for_reset",
	"seven_day_overage_included":        "wait_for_reset",
	"seven_day_opus":                    "wait_for_reset",
	"seven_day_sonnet":                  "wait_for_reset",
}

type Recovery struct {
	Reason           string `json:"reason"`
	Action           string `json:"action"`
	AvailableAt      *int64 `json:"availableAt"`
	AutoRetryAllowed bool   `json:"autoRetryAllowed"`
}

func RetryAfter(value string) *int64 {
	seconds, err := strconv.ParseUint(strings.TrimSpace(value), 10, 31)
	if err == nil {
		return Int64Ptr(int64(seconds))
	}
	date, err := http.ParseTime(value)
	if err != nil {
		return nil
	}
	return Int64Ptr(max(int64(0), date.Unix()-time.Now().Unix()))
}

func (e *Error) WithRetryAfter(response *http.Response) *Error {
	if response != nil && e.Info.Category == CategoryRateLimited {
		if seconds := RetryAfter(response.Header.Get("Retry-After")); seconds != nil {
			e.Info.AvailableAt = Int64Ptr(time.Now().Unix() + *seconds)
		}
	}
	return e
}

func (info ErrorInfo) GetRecovery(hasOutput ...bool) Recovery {
	reason := strings.ToLower(string(info.Category))
	if info.VendorCode != nil {
		reason = *info.VendorCode
	}
	if info.Limit != nil {
		reason = *info.Limit
	}
	action := FirstNonEmpty(recoveryCodes[strings.ToLower(reason)], recoveryCategories[string(info.Category)], "inspect")
	if info.Category == CategoryQuotaExceeded && info.StatusCode != nil && *info.StatusCode == 402 && action == "check_quota" {
		action = "check_billing"
	}
	return Recovery{
		Reason:           reason,
		Action:           action,
		AvailableAt:      info.AvailableAt,
		AutoRetryAllowed: (len(hasOutput) == 0 || !hasOutput[0]) && (info.Execution == nil || (!info.Execution.HasOutput && info.Execution.Usage == nil)) && info.Retriable && info.Category == CategoryRateLimited && (info.AvailableAt == nil || *info.AvailableAt <= time.Now().Unix()+60),
	}
}

func IsLoginError(message string) bool {
	for _, phrase := range []string{"login expired", "not logged in", "authentication expired", "please run /login", "token expired", "session has expired", "please run codex login"} {
		if strings.Contains(strings.ToLower(message), phrase) {
			return true
		}
	}
	return false
}
