// 描述模型目录的来源、版本、别名和厂商声明的能力
// 创建日期：2026-12-31
// 修改日期：2026-12-31

package core

import (
	"math"
	"slices"
	"strings"
	"time"
)

// CatalogOptions 限定目录来源、起始游标、单页数量与查询范围。
type CatalogOptions struct {
	Source           string
	Cursor           string
	Limit            int
	MaxPages         int
	IncludeHidden    bool
	TimeoutSeconds   float64
	MaxResponseBytes int
}

func ResolveCatalogOptions(kind, provider string, values []CatalogOptions) (CatalogOptions, error) {
	var options CatalogOptions
	if len(values) > 0 {
		options = values[0]
	}
	if options.MaxPages == 0 {
		options.MaxPages = 64
	}
	source := "models"
	if kind == "cli" {
		source = "list_models"
		if provider == AgentCodex {
			source = "model/list"
		}
	}
	if options.MaxResponseBytes < 0 || options.MaxResponseBytes > 4194304 || (kind != "api" && options.MaxResponseBytes != 0) {
		return options, NewError(CategoryConfigInvalid, "目录响应字节上限无效", provider)
	}

	if len(values) > 1 || (options.Source != "" && source != options.Source) || options.Limit < 0 || options.Limit > 1000 || options.MaxPages < 1 || options.MaxPages > 64 ||
		(options.Cursor != "" && strings.TrimSpace(options.Cursor) == "") || math.IsNaN(options.TimeoutSeconds) || options.TimeoutSeconds < 0 || options.TimeoutSeconds > 86400 ||
		(source == "list_models" && (options.Cursor != "" || options.Limit != 0 || options.IncludeHidden)) {
		return options, NewError(CategoryConfigInvalid, "目录来源或分页选项无效", provider)
	}
	return options, nil
}

// ModelOrigin 用独立标识关联当前客户端，不保存客户端配置。
type ModelOrigin struct {
	marker byte
}

// ModelIdentity 为支持目录查询的客户端提供本地标识。
type ModelIdentity struct {
	origin ModelOrigin
}

func (identity *ModelIdentity) ModelOrigin() *ModelOrigin {
	return &identity.origin
}

// ModelInfo 具体版本及其别名，未声明档位为 nil，明确不支持为空列表。
type ModelInfo struct {
	origin              *ModelOrigin
	allowedEfforts      []string
	Provider            string            `json:"provider"`
	SourceType          string            `json:"sourceType"`
	Source              string            `json:"source"`
	RequestedModel      string            `json:"requestedModel"`
	ResolvedID          string            `json:"resolvedId"`
	IsPinned            *bool             `json:"isPinned"`
	Lifecycle           *string           `json:"lifecycle"`
	Version             *string           `json:"version"`
	Capabilities        map[string]bool   `json:"capabilities"`
	DefaultEffort       *string           `json:"defaultEffort"`
	SelectableEfforts   []string          `json:"selectableEfforts"`
	EffortDescriptions  map[string]string `json:"effortDescriptions"`
	Methods             []string          `json:"methods"`
	ServiceTiers        []string          `json:"serviceTiers"`
	ContextWindowTokens *int64            `json:"contextWindowTokens,omitempty"`
	MaxInputTokens      *int64            `json:"maxInputTokens"`
	MaxOutputTokens     *int64            `json:"maxOutputTokens"`
	ID                  string            `json:"id"`
	DisplayName         string            `json:"displayName"`
	Description         *string           `json:"description"`
	Aliases             []string          `json:"aliases"`
	IsDefault           bool              `json:"isDefault"`
	DeclaredEfforts     []string          `json:"declaredEfforts"`
	SupportsFastMode    *bool             `json:"supportsFastMode"`
	SupportsAutoMode    *bool             `json:"supportsAutoMode"`
}

// ModelCatalog 一次查询得到的目录与应用中的设置。
type ModelCatalog struct {
	ObservedAt    int64 `json:"-"`
	origin        *ModelOrigin
	NextCursor    *string     `json:"nextCursor"`
	DiscardedRows int         `json:"discardedRows,omitempty"`
	Warnings      []string    `json:"warnings"`
	Provider      string      `json:"provider"`
	SourceType    string      `json:"sourceType"`
	Source        string      `json:"source"`
	Scope         string      `json:"scope"`
	Status        string      `json:"status"`
	Models        []ModelInfo `json:"models"`
	CurrentModel  *string     `json:"currentModel"`
	CurrentEffort *string     `json:"currentEffort"`
	Ultracode     *bool       `json:"ultracode"`
}

// GetModel 按具体版本或别名匹配，缺失时保留调用方的选择。
func (catalog *ModelCatalog) GetModel(name string) *ModelInfo {
	for index, model := range catalog.Models {
		if model.ID == name || slices.Contains(model.Aliases, name) || (name == "default" && model.IsDefault) {
			return &catalog.Models[index]
		}
	}
	return nil
}

// GetModelCapabilities 按宿主允许的档位计算交集，保留厂商原始声明。
func (catalog *ModelCatalog) GetModelCapabilities(name string, allowed []string) *ModelInfo {
	model := catalog.GetModel(name)
	if model == nil {
		return nil
	}
	result := *model
	result.RequestedModel = name
	result.allowedEfforts = slices.Clone(allowed)
	if name != result.ID {
		pinned := false
		result.IsPinned = &pinned
	}
	if allowed != nil && model.SelectableEfforts != nil {
		result.SelectableEfforts = []string{}
		for _, level := range model.SelectableEfforts {
			if slices.Contains(allowed, level) {
				result.SelectableEfforts = append(result.SelectableEfforts, level)
			}
		}
	}
	return &result
}

// ResolveEfforts 保留未识别的厂商声明，只公开适配器可发送的档位。
func (catalog *ModelCatalog) ResolveEfforts(protocols ...string) {
	allowed := []string{"low", "medium", "high", "xhigh", "max"}
	if catalog.SourceType == "api" {
		allowed = append(allowed, "none")
		if len(protocols) == 0 || protocols[0] != "anthropic" {
			allowed = append(allowed, "minimal")
		}
		if len(protocols) > 0 && protocols[0] == "gemini" {
			allowed = []string{"none", "minimal", "low", "medium", "high"}
		}
	} else if catalog.Provider == AgentCodex {
		allowed = append(allowed, "none", "minimal", "ultra", "persistent")
	}
	if catalog.Warnings == nil {
		catalog.Warnings = []string{}
	}
	for index := range catalog.Models {
		model := &catalog.Models[index]
		model.Provider, model.SourceType, model.Source = catalog.Provider, catalog.SourceType, catalog.Source
		model.RequestedModel, model.ResolvedID = model.ID, model.ID
		if catalog.Source == "list_models" && len(model.Aliases) > 0 {
			pinned := true
			model.IsPinned = &pinned
		}
		if model.Capabilities == nil {
			model.Capabilities = map[string]bool{}
		}
		if model.Methods == nil {
			model.Methods = []string{}
		}
		if model.Aliases == nil {
			model.Aliases = []string{}
		}
		if model.ServiceTiers == nil {
			model.ServiceTiers = []string{}
		}
		if model.EffortDescriptions == nil {
			model.EffortDescriptions = map[string]string{}
		}
		if model.DeclaredEfforts == nil {
			continue
		}
		model.SelectableEfforts = []string{}
		for _, level := range model.DeclaredEfforts {
			if slices.Contains(allowed, level) {
				model.SelectableEfforts = append(model.SelectableEfforts, level)
			}
		}
	}
}

func (catalog *ModelCatalog) Bind(client any, observedAt int64) {
	owner, ok := client.(interface{ ModelOrigin() *ModelOrigin })
	if !ok {
		return
	}
	if observedAt == 0 {
		observedAt = time.Now().Unix()
	}
	catalog.ObservedAt = observedAt
	catalog.origin = owner.ModelOrigin()
	for index := range catalog.Models {
		catalog.Models[index].origin = catalog.origin
	}
}

func (catalog *ModelCatalog) Matches(client any) bool {
	owner, ok := client.(interface{ ModelOrigin() *ModelOrigin })
	return ok && catalog.origin != nil && catalog.origin == owner.ModelOrigin()
}

func (model *ModelInfo) isFastDisabled() bool {
	enabled, declared := model.Capabilities["fast"]
	return declared && !enabled || model.SupportsFastMode != nil && !*model.SupportsFastMode
}

// ValidateNativeTier 校验配置和请求参数中的快速模式限制。
func (model *ModelInfo) ValidateNativeTier(options map[string]any, provider string) error {
	if model == nil {
		return nil
	}

	for _, values := range []any{options, options["turn"], options["config"], options["settings"], options["extra_args"]} {
		entries, ok := values.(map[string]any)
		if !ok {
			continue
		}

		for _, key := range []string{"service_tier", "serviceTier", "serviceTierForTurn", "fastMode", "fast_mode", "speed"} {
			value, _ := entries[key].(string)
			isTier := value == "fast" || value == "priority"
			if (isTier || value == "true" || entries[key] == true) && (model.isFastDisabled() || (isTier && len(model.ServiceTiers) > 0 && !slices.Contains(model.ServiceTiers, value))) {
				return NewError(CategoryConfigInvalid, "模型不支持原生快速参数", provider)
			}
		}
	}

	return nil
}

func (model *ModelInfo) ValidateSelection(provider, kind, name string, reasoning *Reasoning, origin *ModelOrigin) error {
	if model == nil {
		return nil
	}
	if (model.Provider != "" && model.Provider != provider) || (model.SourceType != "" && model.SourceType != kind) ||
		(model.Source != "" && model.origin == nil) || (model.origin != nil && model.origin != origin) {
		return NewError(CategoryConfigInvalid, "模型能力来源或配置已失效", provider)
	}
	if name != model.ID && !slices.Contains(model.Aliases, name) && !(name == "default" && model.IsDefault) {
		return NewError(CategoryConfigInvalid, "目录模型与请求不一致", provider)
	}
	if reasoning != nil && reasoning.Effort != "" {
		for _, levels := range [][]string{model.DeclaredEfforts, model.SelectableEfforts, model.allowedEfforts} {
			if levels != nil && !slices.Contains(levels, string(reasoning.Effort)) {
				return NewError(CategoryConfigInvalid, "模型不支持请求的思考档位", provider)
			}
		}
	}
	return nil
}
