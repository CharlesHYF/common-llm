// OpenAI 文本向量化：经官方 openai-go SDK 的 Embeddings.New 调用 embeddings 接口
// 创建日期：2026-11-30
// 修改日期：2026-12-17

package openai

import (
	"context"
	"net/http"
	"strconv"
	"sync/atomic"

	sdk "github.com/openai/openai-go/v3"
	"github.com/openai/openai-go/v3/option"

	"github.com/CharlesHYF/common-llm/golang/core"
	"github.com/CharlesHYF/common-llm/golang/internal/providerkit"
)

// embeddingMappedKeys embeddings 请求中由适配器映射的字段，providerOptions 不得重名
var embeddingMappedKeys = []string{
	"model",
	"input",
	"dimensions",
	"encoding_format",
}

// EmbeddingClient OpenAI 文本向量化客户端，复用 Client 的 SDK 客户端与错误映射，实现 core.EmbeddingClient。
type EmbeddingClient struct {
	isClosed atomic.Bool
	client   *Client
}

// Embeddings 返回共用同一 SDK 客户端的文本向量化客户端，两种 api 都调用 embeddings 接口。
func (c *Client) Embeddings() *EmbeddingClient {
	return &EmbeddingClient{client: c}
}

// Supports 只对 embeddings 返回 true。
func (c *EmbeddingClient) Supports(feature string) bool {
	return feature == core.FeatureEmbeddings
}

// NativeClient 返回官方 SDK 客户端 openai.Client。
func (c *EmbeddingClient) NativeClient() any {
	return c.client.native
}

// Close 拒绝后续请求。
func (c *EmbeddingClient) Close() error {
	c.isClosed.Store(true)
	return nil
}

// Embed 校验请求并调用 embeddings 接口，显式发送 encoding_format = float，data 按 index 排回 inputs 顺序。
func (c *EmbeddingClient) Embed(ctx context.Context, request *core.EmbeddingRequest) (*core.EmbeddingResponse, error) {
	if c.isClosed.Load() {
		return nil, core.NewError(core.CategoryConfigInvalid, "客户端已关闭", c.client.config.Name)
	}

	provider := c.client.config.Name

	if err := core.ValidateEmbeddingRequest(request, provider); err != nil {
		return nil, err
	}

	model, err := providerkit.ResolveEmbeddingModel(request, c.client.config)
	if err != nil {
		return nil, err
	}

	conflicts := core.FindConflictingKeys(request.ProviderOptions, embeddingMappedKeys)
	if len(conflicts) > 0 {
		return nil, core.NewOptionConflictError(conflicts, provider)
	}

	if request.TaskType != "" {
		return nil, core.NewError(core.CategorySDKUnsupportedFeature, "OpenAI embeddings 不支持 taskType", provider)
	}

	params := sdk.EmbeddingNewParams{
		Model:          model,
		Input:          sdk.EmbeddingNewParamsInputUnion{OfArrayOfStrings: request.Inputs},
		EncodingFormat: sdk.EmbeddingNewParamsEncodingFormatFloat,
	}

	if request.Dimensions != nil {
		params.Dimensions = sdk.Int(int64(*request.Dimensions))
	}

	if len(request.ProviderOptions) > 0 {
		params.SetExtraFields(request.ProviderOptions)
	}

	traceID := core.ResolveTraceID(request.TraceID, c.client.ids)
	callLogger := providerkit.NewCallLogger(c.client.logger, provider, model, traceID)
	var httpResult *http.Response
	result, err := c.client.native.Embeddings.New(ctx, params, option.WithRequestTimeout(providerkit.EmbeddingTimeout(request, c.client.config)), option.WithResponseInto(&httpResult))

	if err != nil {
		commonErr := c.client.mapError(ctx, err)
		callLogger.LogFailure(ctx, commonErr)
		return nil, commonErr
	}

	embeddings, err := orderEmbeddings(result.Data, len(request.Inputs), provider)
	if err != nil {
		commonErr := core.AsError(err, provider)
		callLogger.LogFailure(ctx, commonErr)
		return nil, commonErr
	}

	response := &core.EmbeddingResponse{
		Provider:   provider,
		Model:      core.FirstNonEmpty(result.Model, model),
		Embeddings: embeddings,
		Usage:      core.EmbeddingUsage{InputTokens: core.Int64Ptr(result.Usage.PromptTokens)},
		TraceID:    traceID,
		RequestID:  readRequestID(httpResult),
	}

	callLogger.LogSuccess(ctx, core.Usage{InputTokens: response.Usage.InputTokens})
	return response, nil
}

// orderEmbeddings 按 data[].index 排回 inputs 顺序，下标缺失、重复、越界或未覆盖全部输入时报 PROVIDER_ERROR
func orderEmbeddings(items []sdk.Embedding, inputCount int, provider string) ([]core.Embedding, error) {
	vectors := make([][]float64, inputCount)
	isFilled := make([]bool, inputCount)

	for _, item := range items {
		if !item.JSON.Index.Valid() {
			return nil, core.NewEmbeddingCountError("data 中存在缺少 index 的项", provider)
		}

		index := int(item.Index)
		if index < 0 || index >= inputCount {
			return nil, core.NewEmbeddingCountError("index 越界："+strconv.Itoa(index), provider)
		}

		if isFilled[index] {
			return nil, core.NewEmbeddingCountError("index 重复："+strconv.Itoa(index), provider)
		}

		vectors[index] = item.Embedding
		isFilled[index] = true
	}

	embeddings := []core.Embedding{}

	for index, vector := range vectors {
		if !isFilled[index] {
			return nil, core.NewEmbeddingCountError("缺少 index "+strconv.Itoa(index)+" 的向量", provider)
		}

		embeddings = append(embeddings, core.Embedding{
			Index:  index,
			Vector: vector,
		})
	}

	return embeddings, nil
}
