// 文本向量化适配器共用的模型与超时解析
// 创建日期：2026-11-30
// 修改日期：2026-11-30

package providerkit

import (
	"time"

	"github.com/CharlesHYF/common-llm/golang/config"
	"github.com/CharlesHYF/common-llm/golang/core"
)

// ResolveEmbeddingModel 请求 model 优先，其次配置 default_embedding_model，两者都没有报 CONFIG_INVALID。
func ResolveEmbeddingModel(request *core.EmbeddingRequest, providerConfig config.ProviderConfig) (string, error) {
	model := core.FirstNonEmpty(request.Model, providerConfig.DefaultEmbeddingModel)

	if model == "" {
		return "", core.NewError(core.CategoryConfigInvalid, "未指定 embedding 模型：请求 model 与配置 default_embedding_model 均为空", providerConfig.Name)
	}

	return model, nil
}

// EmbeddingTimeout 请求 timeoutSeconds 优先，其次配置 timeout_seconds。
func EmbeddingTimeout(request *core.EmbeddingRequest, providerConfig config.ProviderConfig) time.Duration {
	if request.TimeoutSeconds != nil {
		return secondsToDuration(*request.TimeoutSeconds)
	}

	return secondsToDuration(providerConfig.TimeoutSeconds)
}
