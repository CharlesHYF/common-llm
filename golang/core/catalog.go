// 描述模型目录的来源、版本、别名和厂商声明的能力
// 创建日期：2026-12-31
// 修改日期：2026-12-31

package core

import "slices"

// ModelInfo 具体版本及其别名，未声明档位为 nil，明确不支持为空列表。
type ModelInfo struct {
	Provider           string            `json:"provider"`
	SourceType         string            `json:"sourceType"`
	Source             string            `json:"source"`
	RequestedModel     string            `json:"requestedModel"`
	ResolvedID         string            `json:"resolvedId"`
	IsPinned           *bool             `json:"isPinned"`
	Lifecycle          *string           `json:"lifecycle"`
	Version            *string           `json:"version"`
	Capabilities       map[string]bool   `json:"capabilities"`
	DefaultEffort      *string           `json:"defaultEffort"`
	SelectableEfforts  []string          `json:"selectableEfforts"`
	EffortDescriptions map[string]string `json:"effortDescriptions"`
	Methods            []string          `json:"methods"`
	ServiceTiers       []string          `json:"serviceTiers"`
	MaxInputTokens     *int64            `json:"maxInputTokens"`
	MaxOutputTokens    *int64            `json:"maxOutputTokens"`
	ID                 string            `json:"id"`
	DisplayName        string            `json:"displayName"`
	Description        *string           `json:"description"`
	Aliases            []string          `json:"aliases"`
	IsDefault          bool              `json:"isDefault"`
	DeclaredEfforts    []string          `json:"declaredEfforts"`
	SupportsFastMode   *bool             `json:"supportsFastMode"`
	SupportsAutoMode   *bool             `json:"supportsAutoMode"`
}

// ModelCatalog 一次查询得到的目录与应用中的设置。
type ModelCatalog struct {
	NextCursor    *string     `json:"nextCursor"`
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
