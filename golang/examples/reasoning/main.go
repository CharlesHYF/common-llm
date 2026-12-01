// 示例：开启思考参数并按顺序打印思考内容与正文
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

	// 读取命令行第一个参数作为 Provider 实例名，未传时使用 anthropic
	provider := "anthropic"
	if len(os.Args) > 1 {
		provider = os.Args[1]
	}

	client, err := commonllm.Create(ctx, commonllm.Options{})
	if err != nil {
		fmt.Fprintln(os.Stderr, "加载配置失败：", err)
		os.Exit(1)
	}
	defer client.Close()

	response, err := client.Generate(ctx, &core.ModelRequest{
		Provider: provider,
		Messages: []core.Message{
			core.TextMessage(core.RoleUser, "一个笼子里有鸡和兔共 35 只，脚共 94 只，鸡和兔各有多少只"),
		},
		Reasoning: &core.Reasoning{
			Effort:         core.ReasoningEffortMedium,
			IncludeContent: true,
		},
	})
	if err != nil {
		fmt.Fprintln(os.Stderr, "调用失败：", err)
		os.Exit(1)
	}

	for _, part := range response.ContentParts {
		if part.Type == core.PartReasoning {
			// 厂商未返回思考文本时 ReasoningText 为 nil，跳过打印
			if part.ReasoningText == nil {
				continue
			}

			fmt.Println("[思考]", *part.ReasoningText)
			continue
		}

		if part.Type == core.PartText {
			fmt.Println(part.Text)
		}
	}

	fmt.Println("reasoningTokens:", formatCount(response.Usage.ReasoningTokens))
}

// formatCount 转换可空计数为文本，厂商未返回时输出 nil
func formatCount(count *int64) string {
	if count == nil {
		return "nil"
	}

	return fmt.Sprint(*count)
}
