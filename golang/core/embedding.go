// 文本向量化的请求、响应与 EmbeddingClient 接口
// 创建日期：2026-11-30
// 修改日期：2026-11-30

package core

import (
	"context"
	"slices"
	"strconv"
	"strings"
)

// FeatureEmbeddings 文本向量化能力名称
const FeatureEmbeddings = "embeddings"

// EmbeddingTaskType 向量的用途，只有 Gemini 支持。
type EmbeddingTaskType string

const (
	EmbeddingTaskRetrievalQuery     EmbeddingTaskType = "retrieval_query"
	EmbeddingTaskRetrievalDocument  EmbeddingTaskType = "retrieval_document"
	EmbeddingTaskSemanticSimilarity EmbeddingTaskType = "semantic_similarity"
	EmbeddingTaskClassification     EmbeddingTaskType = "classification"
	EmbeddingTaskClustering         EmbeddingTaskType = "clustering"
)

// embeddingTaskTypes 契约允许的 taskType 取值
var embeddingTaskTypes = []EmbeddingTaskType{
	EmbeddingTaskRetrievalQuery,

	EmbeddingTaskRetrievalDocument,

	EmbeddingTaskSemanticSimilarity,

	EmbeddingTaskClassification,

	EmbeddingTaskClustering,
}

// UpperTaskType 返回 taskType 的大写形式，用于 Gemini 的 TaskType 枚举。
func (t EmbeddingTaskType) UpperTaskType() string {
	return strings.ToUpper(string(t))
}

// EmbeddingRequest 统一的文本向量化请求。
type EmbeddingRequest struct {
	Provider        string            `json:"provider"`
	Model           string            `json:"model,omitempty"`
	Inputs          []string          `json:"inputs"`
	Dimensions      *int              `json:"dimensions,omitempty"`
	TaskType        EmbeddingTaskType `json:"taskType,omitempty"`
	ProviderOptions map[string]any    `json:"providerOptions,omitempty"`
	TimeoutSeconds  *float64          `json:"timeoutSeconds,omitempty"`
	TraceID         string            `json:"traceId,omitempty"`
}

// Embedding 一条输入对应的向量，Index 为该输入在 inputs 中的下标。
type Embedding struct {
	Index  int       `json:"index"`
	Vector []float64 `json:"vector"`
}

// EmbeddingUsage 向量化用量，取不到时 InputTokens 为 nil。
type EmbeddingUsage struct {
	InputTokens *int64 `json:"inputTokens"`
}

// EmbeddingResponse 统一的文本向量化响应，Embeddings 按 inputs 顺序排列。
type EmbeddingResponse struct {
	Provider   string         `json:"provider"`
	Model      string         `json:"model"`
	Embeddings []Embedding    `json:"embeddings"`
	Usage      EmbeddingUsage `json:"usage"`
	TraceID    string         `json:"traceId"`
	RequestID  *string        `json:"requestId"`
}

// EmbeddingClient 单个 Provider 实例的文本向量化客户端。
type EmbeddingClient interface {
	// Embed 发起向量化调用，失败返回 *Error。
	Embed(ctx context.Context, request *EmbeddingRequest) (*EmbeddingResponse, error)
	// Supports 只对 embeddings 返回 true。
	Supports(feature string) bool
	// NativeClient 返回底层官方 SDK 客户端。
	NativeClient() any
	// Close 释放客户端资源。
	Close() error
}

// ValidateEmbeddingRequest 校验与 Provider 无关的字段：inputs 非空且不含空字符串，dimensions 与 timeoutSeconds 为正数，taskType 为契约取值。
func ValidateEmbeddingRequest(request *EmbeddingRequest, provider string) error {
	if request == nil {
		return NewError(CategoryConfigInvalid, "EmbeddingRequest 不能为空", provider)
	}

	if len(request.Inputs) == 0 {
		return NewError(CategoryConfigInvalid, "inputs 至少需要 1 条", provider)
	}

	// 只拦截长度为 0 的字符串，只含空白的字符串原样发送
	for index, input := range request.Inputs {
		if input == "" {
			return NewError(CategoryConfigInvalid, "inputs["+strconv.Itoa(index)+"] 不能为空字符串", provider)
		}
	}

	if request.Dimensions != nil && *request.Dimensions < 1 {
		return NewError(CategoryConfigInvalid, "dimensions 不能小于 1", provider)
	}

	if request.TimeoutSeconds != nil && *request.TimeoutSeconds <= 0 {
		return NewError(CategoryConfigInvalid, "timeoutSeconds 必须大于 0", provider)
	}

	if request.TaskType != "" && !slices.Contains(embeddingTaskTypes, request.TaskType) {
		return NewError(CategoryConfigInvalid, "taskType 取值非法："+string(request.TaskType), provider)
	}

	return nil
}

// NewEmbeddingCountError 组装厂商返回的向量数量或下标与输入不符的错误，不可重试。
func NewEmbeddingCountError(detail string, provider string) *Error {
	return NewError(CategoryProviderError, "厂商返回的向量与输入不符："+detail, provider)
}
