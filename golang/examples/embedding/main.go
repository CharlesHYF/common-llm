// 示例：对两条中文文本发起文本向量化并打印向量维度与用量
// 创建日期：2026-12-01
// 修改日期：2026-12-01

package main

import (
	"context"
	"fmt"
	"os"

	commonllm "github.com/CharlesHYF/common-llm/golang"
	"github.com/CharlesHYF/common-llm/golang/core"
)

func main() {
	ctx := context.Background()

	// 读取命令行第一个参数作为 Provider 实例名，未传时使用 openai
	provider := "openai"
	if len(os.Args) > 1 {
		provider = os.Args[1]
	}

	client, err := commonllm.Create(ctx, commonllm.Options{})
	if err != nil {
		fmt.Fprintln(os.Stderr, "加载配置失败：", err)
		os.Exit(1)
	}
	defer client.Close()

	response, err := client.Embed(ctx, &core.EmbeddingRequest{
		Provider: provider,
		Inputs: []string{
			"上海今天多云转晴",
			"明天北京有小雨",
		},
	})
	if err != nil {
		fmt.Fprintln(os.Stderr, "向量化失败：", err)
		os.Exit(1)
	}

	for _, embedding := range response.Embeddings {
		fmt.Println("index:", embedding.Index, "维度：", len(embedding.Vector))
	}

	fmt.Println("model:", response.Model)
	fmt.Println("inputTokens:", formatCount(response.Usage.InputTokens))
}

// formatCount 转换可空计数为文本，厂商未返回时输出 nil
func formatCount(count *int64) string {
	if count == nil {
		return "nil"
	}

	return fmt.Sprint(*count)
}
