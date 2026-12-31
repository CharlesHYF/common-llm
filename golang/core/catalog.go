// 描述模型目录的来源、版本、别名和厂商声明的能力
// 创建日期：2026-12-31
// 修改日期：2026-12-31

package core

// ModelInfo 具体版本及其别名，未声明档位为 nil，明确不支持为空列表。
type ModelInfo struct {
	ID               string   `json:"id"`
	DisplayName      string   `json:"displayName"`
	Description      *string  `json:"description"`
	Aliases          []string `json:"aliases"`
	IsDefault        bool     `json:"isDefault"`
	DeclaredEfforts  []string `json:"declaredEfforts"`
	SupportsFastMode *bool    `json:"supportsFastMode"`
	SupportsAutoMode *bool    `json:"supportsAutoMode"`
}

// ModelCatalog 一次查询得到的目录与应用中的设置。
type ModelCatalog struct {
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
