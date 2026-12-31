// 识别 OpenAI 及兼容服务的额度错误并阻止 SDK 重复请求
// 创建日期：2026-12-31
// 修改日期：2026-12-31

package openai

import (
	"bytes"
	"encoding/json"
	"io"
	"net/http"
	"strconv"

	"github.com/CharlesHYF/common-llm/golang/core"

	"github.com/openai/openai-go/v3/option"
)

// preventQuotaRetry 在 SDK 决定是否重试前读取错误体，保留原始响应供异常映射使用
func preventQuotaRetry(request *http.Request, next option.MiddlewareNext) (*http.Response, error) {
	response, err := next(request)
	if err != nil || (response.StatusCode != http.StatusPaymentRequired && response.StatusCode != http.StatusTooManyRequests) {
		return response, err
	}

	if delay := core.RetryAfter(response.Header.Get("Retry-After")); delay != nil {
		response.Header.Set("Retry-After", strconv.FormatInt(*delay, 10))
		if *delay > 60 {
			response.Header.Set("x-should-retry", "false")
		}
	}

	prefix, readErr := io.ReadAll(io.LimitReader(response.Body, 65537))
	response.Body = struct {
		io.Reader
		io.Closer
	}{
		Reader: io.MultiReader(bytes.NewReader(prefix), response.Body),
		Closer: response.Body,
	}

	// 超过检查范围时保留原响应并停止重发
	if len(prefix) > 65536 {
		response.Header.Set("x-should-retry", "false")
		return response, nil
	}

	var payload struct {
		Error struct {
			Code    string `json:"code"`
			Type    string `json:"type"`
			Message string `json:"message"`
		} `json:"error"`
	}

	if readErr == nil && json.Unmarshal(prefix, &payload) == nil && core.IsQuotaError(response.StatusCode, payload.Error.Code, payload.Error.Type, payload.Error.Message) {
		response.Header.Set("x-should-retry", "false")
	}

	return response, nil
}

// streamFailure 保留流内失败的厂商标识与真实额度状态
func streamFailure(provider, code, message string, requestID *string) *core.Error {
	category := core.CategoryProviderError
	if core.IsQuotaError(200, code, "", message) {
		category = core.CategoryQuotaExceeded
	}
	failure := core.NewError(category, message, provider).WithVendorCode(code)
	if requestID != nil {
		failure.WithRequestID(*requestID)
	}
	return failure
}
