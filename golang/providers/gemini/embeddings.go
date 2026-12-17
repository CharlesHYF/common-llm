// Gemini 文本向量化：经官方 google.golang.org/genai 的 EmbedContent 调用 batchEmbedContents
// 创建日期：2026-11-30
// 修改日期：2026-12-17

package gemini

import (
	"context"
	"strconv"
	"strings"
	"sync/atomic"

	"google.golang.org/genai"

	"github.com/CharlesHYF/common-llm/golang/core"
	"github.com/CharlesHYF/common-llm/golang/internal/providerkit"
)

// embeddingMappedKeys batchEmbedContents 请求体顶层由适配器映射的字段，providerOptions 不得重名
var embeddingMappedKeys = []string{
	"requests",
}

// EmbeddingClient Gemini 文本向量化客户端，复用 Client 的 SDK 客户端与错误映射，实现 core.EmbeddingClient。
type EmbeddingClient struct {
	isClosed atomic.Bool
	client   *Client
}

// Embeddings 返回共用同一 SDK 客户端的文本向量化客户端。
func (c *Client) Embeddings() *EmbeddingClient {
	return &EmbeddingClient{client: c}
}

// Supports 只对 embeddings 返回 true。
func (c *EmbeddingClient) Supports(feature string) bool {
	return feature == core.FeatureEmbeddings
}

// NativeClient 返回官方 SDK 客户端 *genai.Client。
func (c *EmbeddingClient) NativeClient() any {
	return c.client.NativeClient()
}

// Close 拒绝后续请求。
func (c *EmbeddingClient) Close() error {
	c.isClosed.Store(true)
	return nil
}

// Embed 校验请求并调用 EmbedContent，每条 input 构造一个 Content，向量按返回顺序对应 inputs。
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

	// 传入 Content 列表而不是字符串列表，避免相邻文本被合并为同一个 Content
	contents := []*genai.Content{}
	for _, input := range request.Inputs {
		contents = append(contents, genai.NewContentFromText(input, genai.RoleUser))
	}

	timeout := providerkit.EmbeddingTimeout(request, c.client.config)
	embedConfig := &genai.EmbedContentConfig{
		HTTPOptions: &genai.HTTPOptions{Timeout: &timeout},
		TaskType:    request.TaskType.UpperTaskType(),
	}

	if request.Dimensions != nil {
		dimensions := int32(*request.Dimensions)
		embedConfig.OutputDimensionality = &dimensions
	}

	if len(request.ProviderOptions) > 0 {
		embedConfig.HTTPOptions.ExtraBody = request.ProviderOptions
	}

	native, err := c.client.nativeClient(ctx)
	if err != nil {
		return nil, err
	}

	traceID := core.ResolveTraceID(request.TraceID, c.client.ids)
	callLogger := providerkit.NewCallLogger(c.client.logger, provider, model, traceID)
	result, err := native.Models.EmbedContent(ctx, model, contents, embedConfig)

	if err != nil {
		commonErr := c.client.mapError(ctx, err)
		callLogger.LogFailure(ctx, commonErr)
		return nil, commonErr
	}

	embeddings, err := collectEmbeddings(result, len(request.Inputs), provider)
	if err != nil {
		commonErr := core.AsError(err, provider)
		callLogger.LogFailure(ctx, commonErr)
		return nil, commonErr
	}

	response := &core.EmbeddingResponse{
		Provider:   provider,
		Model:      strings.TrimPrefix(model, "models/"),
		Embeddings: embeddings,
		Usage:      core.EmbeddingUsage{},
		TraceID:    traceID,
	}

	callLogger.LogSuccess(ctx, core.Usage{})
	return response, nil
}

// collectEmbeddings 把单精度向量转换为 float64，数量与 inputs 不同或某项缺少 values 时报 PROVIDER_ERROR
func collectEmbeddings(result *genai.EmbedContentResponse, inputCount int, provider string) ([]core.Embedding, error) {
	if result == nil || len(result.Embeddings) != inputCount {
		returnedCount := 0
		if result != nil {
			returnedCount = len(result.Embeddings)
		}

		return nil, core.NewEmbeddingCountError("输入 "+strconv.Itoa(inputCount)+" 条，返回 "+strconv.Itoa(returnedCount)+" 个向量", provider)
	}

	embeddings := []core.Embedding{}

	for index, embedding := range result.Embeddings {
		if embedding == nil || len(embedding.Values) == 0 {
			return nil, core.NewEmbeddingCountError("第 "+strconv.Itoa(index)+" 个向量缺少 values", provider)
		}

		vector := make([]float64, 0, len(embedding.Values))
		for _, value := range embedding.Values {
			vector = append(vector, float64(value))
		}

		embeddings = append(embeddings, core.Embedding{
			Index:  index,
			Vector: vector,
		})
	}

	return embeddings, nil
}
