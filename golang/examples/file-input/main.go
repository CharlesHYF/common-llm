// 示例：以 base64 文件片段发送本地 PDF 并要求模型概括内容
// 创建日期：2026-12-01
// 修改日期：2026-12-01

package main

import (
	"context"
	"encoding/base64"
	"fmt"
	"os"
	"path/filepath"

	commonllm "github.com/CharlesHYF/common-llm/golang"
	"github.com/CharlesHYF/common-llm/golang/core"
)

func main() {
	ctx := context.Background()

	if len(os.Args) < 2 {
		fmt.Fprintln(os.Stderr, "用法：go run ./examples/file-input <PDF 路径> [Provider 实例名，默认 openai]")
		os.Exit(1)
	}

	pdfPath := os.Args[1]
	provider := "openai"
	if len(os.Args) > 2 {
		provider = os.Args[2]
	}

	pdfBytes, err := os.ReadFile(pdfPath)
	if err != nil {
		fmt.Fprintln(os.Stderr, "读取文件失败：", err)
		os.Exit(1)
	}

	client, err := commonllm.Create(ctx, commonllm.Options{})
	if err != nil {
		fmt.Fprintln(os.Stderr, "加载配置失败：", err)
		os.Exit(1)
	}
	defer client.Close()

	// OpenAI 要求 base64 来源的文件必须带 filename，这里取本地文件名
	filePart := core.FileBase64Part(base64.StdEncoding.EncodeToString(pdfBytes), "application/pdf", filepath.Base(pdfPath))

	response, err := client.Generate(ctx, &core.ModelRequest{
		Provider: provider,
		Messages: []core.Message{
			{
				Role: core.RoleUser,
				Content: []core.ContentPart{
					filePart,
					core.TextPart("用一句话概括这个文件的内容"),
				},
			},
		},
	})
	if err != nil {
		fmt.Fprintln(os.Stderr, "调用失败：", err)
		os.Exit(1)
	}

	fmt.Println(response.Text)
}
