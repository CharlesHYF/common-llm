// 从公开额度事件读取账户和模型族的限制窗口
// 创建日期：2026-12-31
// 修改日期：2026-12-31

package core

import (
	"encoding/json"
	"reflect"
	"slices"
	"strings"
	"sync"
	"time"
)

type QuotaWindow struct {
	LimitID     *string  `json:"limitId"`
	Name        string   `json:"name"`
	Minutes     int      `json:"minutes"`
	Scope       string   `json:"scope"`
	Status      string   `json:"status"`
	UsedPercent *float64 `json:"usedPercent"`
	ResetAt     *int64   `json:"resetAt"`
}

type Availability struct {
	Status      string `json:"status"`
	AvailableAt *int64 `json:"availableAt"`
}

type QuotaSnapshot struct {
	Unlimited      *bool         `json:"unlimited"`
	Provider       string        `json:"provider"`
	SourceType     string        `json:"sourceType"`
	Status         string        `json:"status"`
	ObservedAt     int64         `json:"observedAt"`
	Windows        []QuotaWindow `json:"windows"`
	Balance        *string       `json:"balance"`
	BalanceUnit    *string       `json:"balanceUnit"`
	OverageStatus  *string       `json:"overageStatus"`
	IsUsingOverage *bool         `json:"isUsingOverage"`
	Error          *string       `json:"error"`
}

func NewQuotaSnapshot(provider, kind string) QuotaSnapshot {
	return QuotaSnapshot{
		Provider:   provider,
		SourceType: kind,
		Status:     "unknown",
		ObservedAt: time.Now().Unix(),
		Windows:    []QuotaWindow{},
	}
}

func (snapshot QuotaSnapshot) GetAvailability(model string) Availability {
	result := Availability{Status: "unknown"}
	families := strings.Split(strings.ReplaceAll(strings.ToLower(model), ".", "-"), "-")
	for _, window := range snapshot.Windows {
		if strings.HasPrefix(window.Scope, "model:") {
			if strings.TrimPrefix(window.Scope, "model:") != model {
				continue
			}
		} else if window.Scope != "account" && !slices.Contains(families, window.Scope) {
			continue
		}
		if window.ResetAt != nil && *window.ResetAt <= time.Now().Unix() {
			continue
		}
		if window.Status == "blocked" {
			if result.Status != "blocked" {
				result.AvailableAt = window.ResetAt
			} else if result.AvailableAt == nil || window.ResetAt == nil {
				result.AvailableAt = nil
			} else {
				result.AvailableAt = Int64Ptr(max(*result.AvailableAt, *window.ResetAt))
			}
			result.Status = "blocked"
		} else if result.Status != "blocked" && window.Status == "warning" {
			result.Status = "warning"
		} else if result.Status == "unknown" && window.Status == "available" {
			result.Status = "available"
		}
	}
	return result
}

type quotaRow struct {
	Status      string   `json:"status"`
	Minutes     int      `json:"windowDurationMins"`
	Utilization *float64 `json:"utilization"`
	UsedPercent *float64 `json:"usedPercent"`
	ResetAt     int64    `json:"resetsAt"`
}

func (row quotaRow) resetTime() *int64 {
	if row.ResetAt <= 0 {
		return nil
	}
	if row.ResetAt > 100000000000 {
		return Int64Ptr(row.ResetAt / 1000)
	}
	return Int64Ptr(row.ResetAt)
}

type quotaReport struct {
	LimitID string `json:"limitId"`
	Model   string `json:"normalModelSlug"`
	quotaRow
	Name           string              `json:"rateLimitType"`
	Windows        map[string]quotaRow `json:"unifiedWindows"`
	OverageStatus  *string             `json:"overageStatus"`
	IsUsingOverage *bool               `json:"isUsingOverage"`
	Credits        struct {
		Unlimited *bool   `json:"unlimited"`
		Balance   *string `json:"balance"`
	} `json:"credits"`
	Primary   *quotaRow `json:"primary"`
	Secondary *quotaRow `json:"secondary"`
}

func (snapshot *QuotaSnapshot) readClaude(report quotaReport) {
	if report.OverageStatus != nil {
		snapshot.OverageStatus = report.OverageStatus
	}
	if report.IsUsingOverage != nil {
		snapshot.IsUsingOverage = report.IsUsingOverage
	}
	if report.Windows == nil {
		report.Windows = map[string]quotaRow{}
	}
	if report.Name != "" {
		nested := report.Windows[report.Name]
		if report.Utilization == nil {
			report.Utilization = nested.Utilization
		}
		if report.Status == "" {
			report.Status = nested.Status
		}
		if report.ResetAt == 0 {
			report.ResetAt = nested.ResetAt
		}
		report.Windows[report.Name] = report.quotaRow
	}
	statuses := map[string]string{
		"allowed":         "available",
		"allowed_warning": "warning",
		"rejected":        "blocked",
	}
	for _, name := range []string{"five_hour", "seven_day", "seven_day_opus", "seven_day_sonnet", "seven_day_overage_included", "overage"} {
		row, ok := report.Windows[name]
		if !ok {
			continue
		}
		if name == "overage" {
			snapshot.OverageStatus = StringPtr(row.Status)
			continue
		}

		window := QuotaWindow{
			Name:    name,
			Minutes: 10080,
			Scope:   "account",
			Status:  FirstNonEmpty(statuses[row.Status], "unknown"),
			ResetAt: row.resetTime(),
		}
		if name == "five_hour" {
			window.Minutes = 300
		}
		if name == "seven_day_opus" || name == "seven_day_sonnet" {
			window.Scope = strings.TrimPrefix(name, "seven_day_")
		}
		if row.Utilization != nil {
			window.UsedPercent = Float64Ptr(*row.Utilization * 100)
		}
		index := slices.IndexFunc(snapshot.Windows, func(entry QuotaWindow) bool { return entry.Name == name })
		if index < 0 {
			snapshot.Windows = append(snapshot.Windows, window)
		} else {
			snapshot.Windows[index] = window
		}
	}
}

func (snapshot *QuotaSnapshot) readCodex(report quotaReport, hasCredits bool) {
	limitID := FirstNonEmpty(report.LimitID, "codex")
	scope := "account"
	if report.Model != "" {
		scope = "model:" + report.Model
	} else if limitID != "codex" {
		scope = "model:" + limitID
	}
	snapshot.Windows = slices.DeleteFunc(snapshot.Windows, func(window QuotaWindow) bool { return window.LimitID != nil && *window.LimitID == limitID })
	if hasCredits {
		snapshot.Unlimited = report.Credits.Unlimited
		snapshot.Balance, snapshot.BalanceUnit = nil, nil
		if report.Credits.Balance != nil && (snapshot.Unlimited == nil || !*snapshot.Unlimited) {
			snapshot.Balance = report.Credits.Balance
			snapshot.BalanceUnit = StringPtr("credits")
		}
	}
	for index, row := range []*quotaRow{report.Primary, report.Secondary} {
		if row == nil || row.Minutes <= 0 || row.UsedPercent == nil {
			continue
		}
		window := QuotaWindow{
			Name:        []string{"primary", "secondary"}[index],
			Minutes:     row.Minutes,
			Scope:       scope,
			LimitID:     StringPtr(limitID),
			Status:      "available",
			ResetAt:     row.resetTime(),
			UsedPercent: row.UsedPercent,
		}
		switch row.Minutes {
		case 300:
			window.Name = "five_hour"
		case 10080:
			window.Name = "seven_day"
		}
		if *row.UsedPercent >= 100 {
			window.Status = "blocked"
		}
		snapshot.Windows = append(snapshot.Windows, window)
	}
}

type QuotaWatch struct {
	mutex        sync.Mutex
	current      QuotaSnapshot
	isCurrent    func() bool
	availability Availability
}

func NewQuotaWatch(provider string, isCurrent func() bool) *QuotaWatch {
	return &QuotaWatch{
		current:      NewQuotaSnapshot(provider, "cli"),
		isCurrent:    isCurrent,
		availability: Availability{Status: "unknown"},
	}
}

func (watch *QuotaWatch) Snapshot() QuotaSnapshot {
	watch.mutex.Lock()
	defer watch.mutex.Unlock()
	if !watch.isCurrent() {
		return NewQuotaSnapshot(watch.current.Provider, "cli")
	}
	var result QuotaSnapshot
	encoded, _ := json.Marshal(watch.current)
	_ = json.Unmarshal(encoded, &result)
	return result
}

func (watch *QuotaWatch) Observe(payload map[string]any, model string) ([]string, error) {
	watch.mutex.Lock()
	defer watch.mutex.Unlock()
	if !watch.isCurrent() {
		return nil, NewError(CategoryConfigInvalid, "额度查询配置已失效", watch.current.Provider)
	}

	candidate := watch.current
	candidate.Windows = slices.Clone(candidate.Windows)
	if params, ok := payload["params"].(map[string]any); ok {
		payload = params
	}
	if candidate.Provider == AgentCodex {
		limits, ok := payload["rateLimits"].(map[string]any)
		if !ok {
			return nil, nil
		}
		payload = limits
	} else if info, ok := payload["rate_limit_info"].(map[string]any); ok {
		payload = info
	}

	var report quotaReport
	encoded, err := json.Marshal(payload)
	if err != nil || json.Unmarshal(encoded, &report) != nil {
		return nil, NewError(CategoryCLIProtocolError, "额度事件格式无效", candidate.Provider)
	}
	if candidate.Provider == AgentCodex {
		_, hasCredits := payload["credits"]
		candidate.readCodex(report, hasCredits)
	} else {
		candidate.readClaude(report)
	}
	candidate.Status = "unknown"
	if candidate.Unlimited != nil || len(candidate.Windows) > 0 || candidate.Balance != nil || candidate.OverageStatus != nil {
		candidate.Status = "known"
	}
	current := candidate.GetAvailability(model)
	events := []string{}
	if !reflect.DeepEqual(candidate, watch.current) {
		events = append(events, "quota_updated")
		switch {
		case current.Status == "warning" && watch.availability.Status != current.Status:
			events = append(events, "quota_warning")
		case current.Status == "blocked" && watch.availability.Status != current.Status:
			events = append(events, "quota_exhausted")
		}
		candidate.ObservedAt = time.Now().Unix()
		watch.current = candidate
	}
	if !reflect.DeepEqual(current, watch.availability) {
		events = append(events, "availability_changed")
		watch.availability = current
	}
	return events, nil
}
