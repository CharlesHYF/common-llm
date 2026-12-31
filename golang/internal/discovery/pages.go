// 读取模型分页并保留每个型号的能力声明
// 创建日期：2026-12-31
// 修改日期：2026-12-31

package discovery

import (
	"cmp"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode"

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

func ReadContextWindow(row map[string]any) *int64 {
	var value *int64
	for _, key := range []string{"context_window", "contextWindow", "contextWindowTokens", "max_context_window"} {
		if raw, exists := row[key]; exists {
			value = limit(raw)
			break
		}
	}
	if value == nil || *value > 9007199254740991 {
		return nil
	}
	for _, key := range []string{"effective_context_window_percent", "effectiveContextWindowPercent"} {
		if raw, exists := row[key]; exists {
			percent := limit(raw)
			if percent == nil || *percent > 100 {
				return nil
			}
			*value = *value * *percent / 100
			if *value == 0 {
				return nil
			}
			break
		}
	}
	return value
}

func intersect(first, second []string) []string {
	if first == nil {
		return second
	}
	if second == nil {
		return first
	}
	levels := []string{"none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra", "persistent"}
	result := []string{}
	for _, value := range first {
		if slices.Contains(second, value) && !slices.Contains(result, value) {
			result = append(result, value)
		}
	}
	rank := func(value string) int {
		index := slices.Index(levels, value)
		if index < 0 {
			return len(levels)
		}
		return index
	}
	slices.SortFunc(result, func(left, right string) int {
		return cmp.Or(cmp.Compare(rank(left), rank(right)), strings.Compare(left, right))
	})
	return result
}

func minimum(first, second *int64) *int64 {
	if first == nil || second != nil && *second < *first {
		return second
	}
	return first
}

// MergeClaudeLimits 合并具体型号及别名中的档位、窗口与开关。
func MergeClaudeLimits(model *core.ModelInfo, other core.ModelInfo) {
	model.DeclaredEfforts = intersect(model.DeclaredEfforts, other.DeclaredEfforts)
	model.ContextWindowTokens = minimum(model.ContextWindowTokens, other.ContextWindowTokens)
	if model.SupportsFastMode == nil || other.SupportsFastMode != nil && !*other.SupportsFastMode {
		model.SupportsFastMode = other.SupportsFastMode
	}

	if model.SupportsAutoMode == nil || other.SupportsAutoMode != nil && !*other.SupportsAutoMode {
		model.SupportsAutoMode = other.SupportsAutoMode
	}
}

func mergeDeclarations(model *core.ModelInfo, other core.ModelInfo) {
	for key, value := range other.Capabilities {
		current, exists := model.Capabilities[key]
		model.Capabilities[key] = value && (!exists || current)
	}
	model.DeclaredEfforts = intersect(model.DeclaredEfforts, other.DeclaredEfforts)
	if model.DefaultEffort != nil && (other.DefaultEffort == nil || *other.DefaultEffort != *model.DefaultEffort || model.DeclaredEfforts != nil && !slices.Contains(model.DeclaredEfforts, *model.DefaultEffort)) {
		model.DefaultEffort = nil
	}
	if other.SupportsFastMode != nil {
		if model.SupportsFastMode == nil {
			model.SupportsFastMode = other.SupportsFastMode
			model.ServiceTiers = other.ServiceTiers
		} else {
			if len(model.ServiceTiers) == 0 && *model.SupportsFastMode {
				model.ServiceTiers = other.ServiceTiers
			} else if len(other.ServiceTiers) != 0 || !*other.SupportsFastMode {
				model.ServiceTiers = intersect(model.ServiceTiers, other.ServiceTiers)
			}

			hasFastTier := len(model.ServiceTiers) == 0 && len(other.ServiceTiers) == 0 || slices.Contains(model.ServiceTiers, "fast") || slices.Contains(model.ServiceTiers, "priority")
			*model.SupportsFastMode = *model.SupportsFastMode && *other.SupportsFastMode && hasFastTier
		}
	}
	if _, known := model.Capabilities["fast"]; known && model.SupportsFastMode != nil && !*model.SupportsFastMode {
		model.Capabilities["fast"] = false
	}

	model.MaxInputTokens = minimum(model.MaxInputTokens, other.MaxInputTokens)
	model.MaxOutputTokens = minimum(model.MaxOutputTokens, other.MaxOutputTokens)
	model.ContextWindowTokens = minimum(model.ContextWindowTokens, other.ContextWindowTokens)
}

func hasInvalidDeclaration(row map[string]any) bool {
	flags, ok := row["capabilities"].(map[string]any)
	if _, exists := row["capabilities"]; exists && !ok {
		return true
	}
	for _, key := range []string{"tools", "reasoning", "vision", "file_input", "fast"} {
		if value, exists := row["supports_"+key]; exists {
			if _, ok := value.(bool); !ok {
				return true
			}
		}
		if value, exists := flags[key]; exists {
			if nested, ok := value.(map[string]any); ok {
				value = nested["supported"]
			}
			if _, ok := value.(bool); !ok {
				return true
			}
		}
	}
	if value, exists := row["reasoning_efforts"]; exists {
		levels, ok := value.([]any)
		if !ok {
			return true
		}
		for _, raw := range levels {
			if level, ok := raw.(string); !ok || strings.TrimSpace(level) == "" {
				return true
			}
		}
	}
	return false
}

func readModel(row map[string]any, kind string) core.ModelInfo {
	id := text(row, "id")
	if kind == "gemini" {
		id = strings.TrimPrefix(text(row, "name"), "models/")
	} else if kind == "codex" {
		id = core.FirstNonEmpty(text(row, "model"), id)
	}

	field := "id"
	if kind == "gemini" {
		field = "name"
	} else if kind == "codex" && text(row, "model") != "" {
		field = "model"
	}
	identity, _ := row[field].(string)
	if identity != strings.TrimSpace(identity) || id != strings.TrimSpace(id) || strings.IndexFunc(identity, func(char rune) bool { return unicode.IsControl(char) || unicode.Is(unicode.Cf, char) }) >= 0 {
		return core.ModelInfo{}
	}
	model := core.ModelInfo{
		ContextWindowTokens: ReadContextWindow(row),
		Lifecycle:           core.NonEmptyStringPtr(text(row, "lifecycle")),
		Version:             core.NonEmptyStringPtr(text(row, "version")),
		Capabilities:        map[string]bool{},
		ID:                  id,
		DisplayName:         core.FirstNonEmpty(text(row, "displayName"), text(row, "display_name"), id),
		Description:         core.NonEmptyStringPtr(text(row, "description")),
		IsDefault:           row["isDefault"] == true,
		DefaultEffort:       core.NonEmptyStringPtr(text(row, "defaultReasoningEffort")),
		MaxInputTokens:      limit(row["inputTokenLimit"]),
		MaxOutputTokens:     limit(row["outputTokenLimit"]),
		EffortDescriptions:  map[string]string{},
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
	if modalities, ok := row["inputModalities"].([]any); kind == "codex" && ok {
		enabled, declared := model.Capabilities["vision"]
		model.Capabilities["vision"] = slices.Contains(modalities, any("image")) && (!declared || enabled)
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

	for _, key := range []string{"tools", "reasoning", "vision", "file_input", "fast"} {
		for _, raw := range []any{row["supports_"+key], features[key]} {
			if value, ok := raw.(bool); ok {
				current, exists := model.Capabilities[key]
				model.Capabilities[key] = value && (!exists || current)
			}
		}
	}
	for _, key := range []string{"supportsFastMode", "supports_fast_mode"} {
		if enabled, ok := row[key].(bool); ok {
			current, known := model.Capabilities["fast"]
			model.Capabilities["fast"] = enabled && (!known || current)
		}
	}

	if enabled, ok := model.Capabilities["fast"]; ok {
		allowed := enabled && (model.SupportsFastMode == nil || *model.SupportsFastMode)
		model.SupportsFastMode = &allowed
		model.Capabilities["fast"] = allowed
	}

	if alternate, ok := row["reasoning_efforts"].([]any); ok {
		levels := []string{}
		for _, raw := range alternate {
			level, _ := raw.(string)
			level = strings.TrimSpace(level)
			if level != "" && !slices.Contains(levels, level) {
				levels = append(levels, level)
			}
		}
		model.DeclaredEfforts = intersect(model.DeclaredEfforts, levels)
	}
	if value, ok := model.Capabilities["reasoning"]; ok && !value {
		model.DeclaredEfforts = []string{}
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
	ids := map[string]int{}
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
				catalog.DiscardedRows++
				continue
			}

			if kind != "codex" && hasInvalidDeclaration(row) && !slices.Contains(catalog.Warnings, "invalid_capabilities") {
				catalog.Warnings = append(catalog.Warnings, "invalid_capabilities")
			}

			if len(model.Methods) > 0 && !slices.Contains(model.Methods, "generateContent") && !slices.Contains(model.Methods, "streamGenerateContent") {
				continue
			}
			if index, exists := ids[model.ID]; exists {
				mergeDeclarations(&catalog.Models[index], model)
			} else {
				ids[model.ID] = len(catalog.Models)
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
		maxBytes := cmp.Or(options.MaxResponseBytes, 4*1024*1024)
		body, err := io.ReadAll(io.LimitReader(response.Body, int64(maxBytes)+1))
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
			return nil, core.NewError(category, "模型目录请求失败", settings.Name).WithStatusCode(response.StatusCode).WithRetriable(retry).WithVendorCode(readIdentifier(vendor, settings.APIKey)).WithRequestID(readIdentifier(requestID, settings.APIKey)).WithRetryAfter(response)
		}
		if err != nil || len(body) > maxBytes || json.Unmarshal(body, &page) != nil {
			return nil, core.NewError(core.CategoryProviderError, "无效的模型目录响应", settings.Name)
		}
		return page, nil
	})
}

var identifierPattern = regexp.MustCompile(`^[A-Za-z0-9._:-]{1,128}$`)

func readIdentifier(value, key string) string {
	if !identifierPattern.MatchString(value) || (key != "" && strings.Contains(value, key)) {
		return ""
	}

	return value
}
