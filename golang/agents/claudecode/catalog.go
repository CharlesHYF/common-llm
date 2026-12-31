// 通过 Claude Code 控制请求读取模型目录与应用中的设置
// 创建日期：2026-12-31
// 修改日期：2026-12-31

package claudecode

import (
	"context"
	"encoding/json"
	"io"
	"os"
	"os/exec"
	"regexp"
	"slices"
	"strings"
	"time"

	"github.com/CharlesHYF/common-llm/golang/config"
	"github.com/CharlesHYF/common-llm/golang/core"
	"github.com/CharlesHYF/common-llm/golang/internal/agentruntime"
	"github.com/CharlesHYF/common-llm/golang/internal/discovery"
)

var catalogModelID = regexp.MustCompile(`^claude-([a-z]+)-([0-9]+)(?:-([0-9]{1,3}))?(?:-[0-9]{8})?(\[.+\])?$`)

const catalogInput = `{"type":"control_request","request_id":"list_models","request":{"subtype":"list_models"}}
{"type":"control_request","request_id":"get_settings","request":{"subtype":"get_settings"}}
{"type":"control_request","request_id":"initialize","request":{"subtype":"initialize"}}
`

type catalogReply struct {
	Type     string `json:"type"`
	Response struct {
		ID      string         `json:"request_id"`
		Failure string         `json:"error"`
		Subtype string         `json:"subtype"`
		Body    map[string]any `json:"response"`
	} `json:"response"`
}

// ListModels 仅在显式选择 current_account 时读取用户配置。
func ListModels(ctx context.Context, settings config.AgentConfig, scope string) (*core.ModelCatalog, error) {
	executable, err := agentruntime.ResolveExecutable(settings.ExecutablePath, core.AgentClaudeCode)
	if err != nil {
		return nil, err
	}

	directory, err := os.MkdirTemp("", "common-llm-")
	if err != nil {
		return nil, core.NewError(core.CategoryCLIProcessFailed, "无法创建模型查询临时目录", core.AgentClaudeCode)
	}

	defer os.RemoveAll(directory)
	env := []string{"PATH=" + os.Getenv("PATH")}
	if scope == "current_account" {
		for _, key := range []string{"HOME", "USER", "CLAUDE_CONFIG_DIR"} {
			if value := os.Getenv(key); value != "" {
				env = append(env, key+"="+value)
			}
		}
	} else {
		env = append(env, "HOME="+directory, "CLAUDE_CONFIG_DIR="+directory)
	}

	ctx, cancel := context.WithTimeout(ctx, time.Duration(min(settings.TimeoutSeconds, 15)*float64(time.Second)))
	defer cancel()
	if ctx.Err() != nil {
		return nil, catalogContextError(ctx)
	}

	process, err := agentruntime.StartProcess(agentruntime.ProcessOptions{
		ExecutablePath: executable,
		Args: []string{
			"-p", "--verbose", "--no-session-persistence", "--strict-mcp-config",
			"--input-format", "stream-json", "--output-format", "stream-json",
			"--setting-sources", "user", "--settings", `{"disableAllHooks":true}`,
		},
		Dir:            directory,
		Env:            env,
		MaxLineBytes:   settings.MaxLineBytes,
		MaxOutputBytes: settings.MaxOutputBytes,
		MaxStderrBytes: settings.MaxStderrBytes,
		KillGrace:      time.Duration(settings.KillGraceSeconds * float64(time.Second)),
		Provider:       core.AgentClaudeCode,
	})
	if err != nil {
		return nil, err
	}

	defer func() {
		process.Terminate()
		for range process.Lines() {
		}

		process.Wait()
	}()

	if err := process.WriteAndCloseStdin([]byte(catalogInput)); err != nil {
		return nil, core.NewError(core.CategoryCLIProcessFailed, "无法发送 Claude Code 目录请求", core.AgentClaudeCode)
	}

	legacy := false
	replies := make(map[string]map[string]any)
	lines := process.Lines()
	for lines != nil {
		select {
		case <-ctx.Done():
			return nil, catalogContextError(ctx)
		case line, ok := <-lines:
			if !ok {
				lines = nil
				continue
			}

			if line.Err != nil {
				return nil, line.Err
			}

			var reply catalogReply
			if json.Unmarshal(line.Line, &reply) != nil || reply.Type != "control_response" {
				continue
			}
			if reply.Response.ID == "list_models" && reply.Response.Subtype == "error" {
				reason := strings.ToLower(reply.Response.Failure)
				legacy = strings.Contains(reason, "unknown") || strings.Contains(reason, "unsupported") || strings.Contains(reason, "not supported")
			}
			if reply.Response.Subtype != "success" || reply.Response.Body == nil {
				continue
			}

			switch reply.Response.ID {
			case "list_models", "initialize", "get_settings":
				replies[reply.Response.ID] = reply.Response.Body
			}
		}
	}

	select {
	case <-ctx.Done():
		return nil, catalogContextError(ctx)
	case <-process.Done():
		if process.Wait() != 0 {
			return nil, core.NewError(core.CategoryCLIProcessFailed, "Claude Code 目录查询失败", core.AgentClaudeCode)
		}
	}

	if legacy && replies["list_models"] == nil {
		applied, _ := replies["get_settings"]["applied"].(map[string]any)
		configured := catalogText(applied["model"])
		if configured != "" && configured != "default" {
			return &core.ModelCatalog{
				Provider:     core.AgentClaudeCode,
				SourceType:   "cli",
				Source:       "get_settings",
				Status:       "partial",
				Scope:        scope,
				CurrentModel: &configured,
				Models:       []core.ModelInfo{{ID: configured, DisplayName: configured}},
				Warnings:     []string{"configured_only"},
			}, nil
		}

		command := exec.CommandContext(ctx, executable, "-p", "--help")
		command.Dir = directory
		command.Env = env
		stdout, err := command.StdoutPipe()
		if err != nil || command.Start() != nil {
			return nil, core.NewError(core.CategoryCLIProcessFailed, "无法读取 Claude Code 帮助", core.AgentClaudeCode)
		}

		output, err := io.ReadAll(io.LimitReader(stdout, settings.MaxOutputBytes+1))
		_ = stdout.Close()
		if command.Wait() != nil {
			return nil, core.NewError(core.CategoryCLIProcessFailed, "Claude Code 帮助查询失败", core.AgentClaudeCode)
		}
		if err == nil && int64(len(output)) <= settings.MaxOutputBytes {
			examples := []core.ModelInfo{}
			seen := map[string]bool{}
			pattern := regexp.MustCompile(`['"]([a-zA-Z0-9_.:-]+)['"]`)
			for _, line := range strings.Split(string(output), "\\n") {
				if !strings.HasPrefix(strings.TrimSpace(line), "--model ") {
					continue
				}
				for _, match := range pattern.FindAllStringSubmatch(line, -1) {
					if !seen[match[1]] {
						seen[match[1]] = true
						examples = append(examples, core.ModelInfo{ID: match[1], DisplayName: match[1]})
					}
				}
			}
			if len(examples) > 0 {
				return &core.ModelCatalog{
					Provider:   core.AgentClaudeCode,
					SourceType: "cli",
					Source:     "help",
					Scope:      scope,
					Status:     "partial",
					Models:     examples,
					Warnings:   []string{"examples_only"},
				}, nil
			}
		}
	}
	return parseCatalog(replies, scope)
}

func catalogContextError(ctx context.Context) error {
	if ctx.Err() == context.DeadlineExceeded {
		return core.NewError(core.CategoryTimeout, "Claude Code 目录查询超时", core.AgentClaudeCode)
	}

	return core.NewError(core.CategoryCancelled, "Claude Code 目录查询已取消", core.AgentClaudeCode)
}

func parseCatalog(replies map[string]map[string]any, scope string) (*core.ModelCatalog, error) {
	applied, hasSettings := replies["get_settings"]["applied"].(map[string]any)
	result := &core.ModelCatalog{
		Provider:      core.AgentClaudeCode,
		SourceType:    "cli",
		Source:        "list_models",
		Scope:         scope,
		Status:        "complete",
		CurrentModel:  core.NonEmptyStringPtr(catalogText(applied["model"])),
		CurrentEffort: core.NonEmptyStringPtr(catalogText(applied["effort"])),
		Ultracode:     catalogFlag(applied["ultracode"]),
	}

	if !hasSettings || replies["initialize"] == nil {
		result.Status = "partial"
	}

	rows, _ := replies["list_models"]["models"].([]any)
	indexes := make(map[string]int)
	defaultID := ""
	for _, entry := range rows {
		row, _ := entry.(map[string]any)
		value := catalogText(row["value"])
		if value == "" {
			result.Status = "partial"
			continue
		}

		if row["disabled"] == true {
			continue
		}

		resolved := catalogText(row["resolvedModel"])
		if value == "default" {
			defaultID = resolved
			continue
		}

		id := core.FirstNonEmpty(resolved, value)
		if start := strings.LastIndex(value, "["); start >= 0 && strings.HasSuffix(value, "]") && !strings.Contains(id, "[") {
			id += value[start:]
		}

		index, exists := indexes[id]
		if !exists {
			index = len(result.Models)
			indexes[id] = index
			result.Models = append(result.Models, core.ModelInfo{
				ID:      id,
				Aliases: []string{},
			})
		}

		model := &result.Models[index]
		if !exists || id == value {
			model.DisplayName = catalogDisplayName(id, catalogText(row["displayName"]))
			model.Description = core.NonEmptyStringPtr(catalogText(row["description"]))
		}

		discovery.MergeClaudeLimits(model, core.ModelInfo{
			DeclaredEfforts:     catalogEfforts(row),
			ContextWindowTokens: discovery.ReadContextWindow(row),
			SupportsFastMode:    catalogFlag(row["supportsFastMode"]),
			SupportsAutoMode:    catalogFlag(row["supportsAutoMode"]),
		})

		if value != id && !slices.Contains(model.Aliases, value) {
			model.Aliases = append(model.Aliases, value)
		}
	}

	if len(result.Models) == 0 {
		return nil, core.NewError(core.CategoryCLIProtocolError, "Claude Code 未返回有效的模型目录", core.AgentClaudeCode)
	}

	for index, model := range result.Models {
		if model.ID == defaultID || slices.Contains(model.Aliases, defaultID) {
			result.Models[index].IsDefault = true
			break
		}
	}

	return result, nil
}

func catalogDisplayName(id, label string) string {
	matches := catalogModelID.FindStringSubmatch(id)
	if matches == nil || (label != "" && !strings.EqualFold(label, matches[1]) && !strings.EqualFold(label, id)) {
		return core.FirstNonEmpty(label, id)
	}

	version := matches[2]
	if matches[3] != "" {
		version += "." + matches[3]
	}

	family := matches[1]
	return strings.ToUpper(family[:1]) + family[1:] + " " + version + matches[4]
}

func catalogEfforts(row map[string]any) []string {
	if row["supportsEffort"] == false {
		return []string{}
	}

	levels, ok := row["supportedEffortLevels"].([]any)
	if !ok || row["supportsEffort"] != true {
		return nil
	}

	efforts := []string{}
	for _, level := range levels {
		value := catalogText(level)
		if value == "" {
			return nil
		}

		if !slices.Contains(efforts, value) {
			efforts = append(efforts, value)
		}
	}

	return efforts
}

func catalogText(value any) string {
	text, _ := value.(string)
	return strings.TrimSpace(text)
}

func catalogFlag(value any) *bool {
	flag, ok := value.(bool)
	if !ok {
		return nil
	}

	return &flag
}
