// 读取模型分页并保留每个型号的能力声明
// 创建日期：2026-12-31
// 修改日期：2026-12-31

package discovery

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/CharlesHYF/common-llm/golang/config"
	"github.com/CharlesHYF/common-llm/golang/core"
)

func text(row map[string]any, key string) string {
	value, _ := row[key].(string)
	return strings.TrimSpace(value)
}

func limit(value any) *int64 {
	count, ok := value.(float64)
	if !ok || count <= 0 || float64(int64(count)) != count {
		return nil
	}
	tokens := int64(count)
	return &tokens
}

func readModel(row map[string]any, kind string) core.ModelInfo {
	id := text(row, "id")
	if kind == "gemini" {
		id = strings.TrimPrefix(text(row, "name"), "models/")
	} else if kind == "codex" {
		id = core.FirstNonEmpty(text(row, "model"), id)
	}

	model := core.ModelInfo{
		Lifecycle:          core.NonEmptyStringPtr(text(row, "lifecycle")),
		Version:            core.NonEmptyStringPtr(text(row, "version")),
		Capabilities:       map[string]bool{},
		ID:                 id,
		DisplayName:        core.FirstNonEmpty(text(row, "displayName"), text(row, "display_name"), id),
		Description:        core.NonEmptyStringPtr(text(row, "description")),
		IsDefault:          row["isDefault"] == true,
		DefaultEffort:      core.NonEmptyStringPtr(text(row, "defaultReasoningEffort")),
		MaxInputTokens:     limit(row["inputTokenLimit"]),
		MaxOutputTokens:    limit(row["outputTokenLimit"]),
		EffortDescriptions: map[string]string{},
	}

	if model.MaxInputTokens == nil {
		model.MaxInputTokens = limit(row["max_input_tokens"])
	}
	if model.MaxOutputTokens == nil {
		model.MaxOutputTokens = limit(row["max_tokens"])
	}
	if methods, ok := row["supportedGenerationMethods"].([]any); ok && kind == "gemini" {
		for _, value := range methods {
			if name, ok := value.(string); ok {
				model.Methods = append(model.Methods, name)
			}
		}
	}

	if levels, ok := row["supportedReasoningEfforts"].([]any); ok {
		model.DeclaredEfforts = []string{}
		for _, value := range levels {
			level, _ := value.(map[string]any)
			name, _ := value.(string)
			name = core.FirstNonEmpty(text(level, "reasoningEffort"), strings.TrimSpace(name))
			if name == "" {
				model.DeclaredEfforts = nil
				break
			}
			if !slices.Contains(model.DeclaredEfforts, name) {
				model.DeclaredEfforts = append(model.DeclaredEfforts, name)
			}
			if detail := text(level, "description"); detail != "" {
				model.EffortDescriptions[name] = detail
			}
		}
	}

	features, _ := row["capabilities"].(map[string]any)
	for name, feature := range features {
		detail, _ := feature.(map[string]any)
		if supported, ok := detail["supported"].(bool); ok {
			model.Capabilities[name] = supported
		}
	}
	if effort, ok := features["effort"].(map[string]any); ok && kind == "anthropic" {
		if effort["supported"] == false {
			model.DeclaredEfforts = []string{}
		} else {
			for _, level := range []string{"low", "medium", "high", "xhigh", "max"} {
				choice, _ := effort[level].(map[string]any)
				if supported, ok := choice["supported"].(bool); ok {
					if model.DeclaredEfforts == nil {
						model.DeclaredEfforts = []string{}
					}
					if supported && !slices.Contains(model.DeclaredEfforts, level) {
						model.DeclaredEfforts = append(model.DeclaredEfforts, level)
					}
				}
			}
		}
	}
	if len(model.Methods) > 0 {
		model.Capabilities["embeddings"] = slices.Contains(model.Methods, "embedContent") || slices.Contains(model.Methods, "batchEmbedContents")
	}
	if tiers, ok := row["serviceTiers"].([]any); ok {
		for _, value := range tiers {
			tier, _ := value.(map[string]any)
			name, _ := value.(string)
			name = core.FirstNonEmpty(text(tier, "id"), name)
			if name != "" && !slices.Contains(model.ServiceTiers, name) {
				model.ServiceTiers = append(model.ServiceTiers, name)
			}
		}

		fast := slices.Contains(model.ServiceTiers, "priority") || slices.Contains(model.ServiceTiers, "fast")
		model.SupportsFastMode = &fast
	}

	return model
}

// ReadPages 仅使用返回的游标续页，重复或缺失时保留已有结果。
func ReadPages(provider, kind, scope, current string, options core.CatalogOptions, read func(string) (map[string]any, error)) (*core.ModelCatalog, error) {
	catalog := &core.ModelCatalog{
		Provider:     provider,
		SourceType:   "api",
		Source:       "models",
		Scope:        scope,
		CurrentModel: core.NonEmptyStringPtr(current),
		Models:       []core.ModelInfo{},
		Status:       "complete",
	}
	listKey, cursorKey := "data", "last_id"
	if kind == "codex" {
		catalog.SourceType = "cli"
		catalog.Source = "model/list"
		cursorKey = "nextCursor"
	} else if kind == "gemini" {
		listKey, cursorKey = "models", "nextPageToken"
	}

	seen := map[string]bool{}
	ids := map[string]bool{}
	cursor := options.Cursor
	if cursor != "" {
		seen[cursor] = true
	}
	for count := 1; ; count++ {
		page, err := read(cursor)
		rows, ok := page[listKey].([]any)
		if err != nil || !ok {
			if count > 1 {
				catalog.Warnings = append(catalog.Warnings, "page_failed")
				catalog.NextCursor = &cursor
				break
			}

			if err != nil {
				return nil, err
			}
			if kind == "codex" {
				return nil, core.NewError(core.CategoryCLIProtocolError, "无效的模型目录响应", provider)
			}
			return nil, core.NewError(core.CategoryProviderError, "无效的模型目录响应", provider)
		}

		for _, value := range rows {
			row, _ := value.(map[string]any)
			if (row["hidden"] == true && !options.IncludeHidden) || row["lifecycle"] == "retired" {
				continue
			}
			model := readModel(row, kind)
			if model.ID == "" {
				if !slices.Contains(catalog.Warnings, "invalid_model") {
					catalog.Warnings = append(catalog.Warnings, "invalid_model")
				}
				continue
			}

			if len(model.Methods) > 0 && !slices.Contains(model.Methods, "generateContent") && !slices.Contains(model.Methods, "streamGenerateContent") {
				continue
			}
			if !ids[model.ID] {
				ids[model.ID] = true
				catalog.Models = append(catalog.Models, model)
			}
		}

		if cursorKey == "last_id" && page["has_more"] != true {
			break
		}
		if cursorKey != "last_id" && (page[cursorKey] == nil || page[cursorKey] == "") {
			break
		}
		cursor = text(page, cursorKey)
		switch {
		case cursor == "":
			catalog.Warnings = append(catalog.Warnings, "missing_cursor")
		case seen[cursor]:
			catalog.Warnings = append(catalog.Warnings, "repeated_cursor")
		case count >= options.MaxPages:
			catalog.NextCursor = &cursor
			catalog.Warnings = append(catalog.Warnings, "page_limit")
		default:
			seen[cursor] = true
			continue
		}
		break
	}

	if len(catalog.Warnings) > 0 {
		catalog.Status = "partial"
	}
	return catalog, nil
}

// ListAPIModels 查询配置地址，不跟随重定向。
func ListAPIModels(ctx context.Context, settings config.ProviderConfig, scope string, options core.CatalogOptions) (*core.ModelCatalog, error) {
	base := strings.TrimRight(settings.BaseURL, "/")
	kind := settings.Type
	if base == "" {
		base = map[string]string{
			"openai":    "https://api.openai.com/v1",
			"anthropic": "https://api.anthropic.com/v1",
			"gemini":    "https://generativelanguage.googleapis.com/v1beta",
		}[kind]
	} else if kind != "openai" && !strings.HasSuffix(base, "/v1") && !strings.HasSuffix(base, "/v1beta") {
		if kind == "anthropic" {
			base += "/v1"
		} else {
			base += "/v1beta"
		}
	}

	ctx, cancel := context.WithTimeout(ctx, time.Duration(settings.TimeoutSeconds*float64(time.Second)))
	defer cancel()
	client := http.Client{CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	return ReadPages(settings.Name, kind, scope, settings.DefaultModel, options, func(cursor string) (map[string]any, error) {
		request, err := http.NewRequestWithContext(ctx, http.MethodGet, base+"/models", nil)
		if err != nil {
			return nil, core.NewError(core.CategoryConfigInvalid, "模型目录地址无效", settings.Name)
		}
		param := "after"
		switch kind {
		case "anthropic":
			request.Header.Set("x-api-key", settings.APIKey)
			request.Header.Set("anthropic-version", "2023-06-01")
			param = "after_id"
		case "gemini":
			request.Header.Set("x-goog-api-key", settings.APIKey)
			param = "pageToken"
		default:
			request.Header.Set("Authorization", "Bearer "+settings.APIKey)
		}
		query := url.Values{}
		if cursor != "" {
			query.Set(param, cursor)
		}
		if options.Limit > 0 {
			key := "limit"
			if kind == "gemini" {
				key = "pageSize"
			}
			query.Set(key, strconv.Itoa(options.Limit))
		}
		request.URL.RawQuery = query.Encode()

		response, err := client.Do(request)
		if err != nil {
			if ctx.Err() != nil {
				return nil, core.ClassifyTransportError(ctx, ctx.Err(), settings.Name)
			}
			return nil, core.NewError(core.CategoryNetworkError, "模型目录请求失败", settings.Name)
		}

		defer response.Body.Close()
		const maxBytes = 4 * 1024 * 1024
		body, err := io.ReadAll(io.LimitReader(response.Body, maxBytes+1))
		var page map[string]any
		if response.StatusCode != http.StatusOK {
			if len(body) <= maxBytes && err == nil && json.Unmarshal(body, &page) == nil {
				if nested, ok := page["error"].(map[string]any); ok {
					page = nested
				}
			} else {
				page = nil
			}
			code, _ := page["code"].(string)
			kind, _ := page["type"].(string)
			status, _ := page["status"].(string)
			message, _ := page["message"].(string)
			vendor := core.FirstNonEmpty(code, kind, status)
			isQuota := core.IsQuotaError(response.StatusCode, code, kind, message) || (response.StatusCode == http.StatusPaymentRequired && vendor == "billing_error")
			category, retry := core.ClassifyHTTPStatus(response.StatusCode, isQuota, false)
			requestID := core.FirstNonEmpty(response.Header.Get("x-request-id"), response.Header.Get("request-id"))
			return nil, core.NewError(category, "模型目录请求失败", settings.Name).WithStatusCode(response.StatusCode).WithRetriable(retry).WithVendorCode(vendor).WithRequestID(requestID).WithRetryAfter(response)
		}
		if err != nil || len(body) > maxBytes || json.Unmarshal(body, &page) != nil {
			return nil, core.NewError(core.CategoryProviderError, "无效的模型目录响应", settings.Name)
		}
		return page, nil
	})
}
