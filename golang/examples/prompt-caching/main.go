// 示例：在较长的 system 文本上设置缓存断点并连续请求两次，对比缓存命中的输入 token
// 创建日期：2026-12-01
// 修改日期：2026-12-01

package main

import (
	"context"
	"fmt"
	"os"
	"strings"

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

	// Anthropic 对少于约 1024 token 的前缀不缓存，因此重复拼接固定说明直到超过该长度
	var builder strings.Builder
	for index := 1; index <= 60; index++ {
		builder.WriteString(fmt.Sprintf("第 %d 条规则：你是城市天气助手，回答时先给出天气概况，再给出温度区间、降水概率与出行建议，语言简洁，不编造数据。\n", index))
	}

	systemPart := core.TextPart(builder.String())
	systemPart.CacheControl = &core.CacheControl{
		Type: core.CacheControlEphemeral,
	}

	request := &core.ModelRequest{
		Provider: provider,
		Messages: []core.Message{
			{
				Role:    core.RoleSystem,
				Content: []core.ContentPart{systemPart},
			},
			core.TextMessage(core.RoleUser, "上海今天天气如何"),
		},
	}

	// 第一次请求写入缓存，第二次请求的 cachedInputTokens 应大于 0，表示命中缓存
	for round := 1; round <= 2; round++ {
		response, err := client.Generate(ctx, request)
		if err != nil {
			fmt.Fprintln(os.Stderr, "调用失败：", err)
			os.Exit(1)
		}

		fmt.Println("第", round, "次 inputTokens:", formatCount(response.Usage.InputTokens), "cachedInputTokens:", formatCount(response.Usage.CachedInputTokens))
	}
}

// formatCount 转换可空计数为文本，厂商未返回时输出 nil
func formatCount(count *int64) string {
	if count == nil {
		return "nil"
	}

	return fmt.Sprint(*count)
}
