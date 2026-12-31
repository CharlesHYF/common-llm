// 使用临时 Codex App Server 查询模型和账号信息
// 创建日期：2026-12-31
// 修改日期：2026-12-31

package codex

import (
	"context"
	"encoding/json"
	"os"
	"time"

	"github.com/CharlesHYF/common-llm/golang/config"
	"github.com/CharlesHYF/common-llm/golang/core"
	"github.com/CharlesHYF/common-llm/golang/internal/agentruntime"
	"github.com/CharlesHYF/common-llm/golang/internal/discovery"
)

type catalogCall func(string, map[string]any) (map[string]any, error)

func withProbe(ctx context.Context, settings config.AgentConfig, scope string, query func(catalogCall) error) error {
	executable, err := agentruntime.ResolveExecutable(settings.ExecutablePath, core.AgentCodex)
	if err != nil {
		return err
	}
	directory, err := os.MkdirTemp("", "common-llm-")
	if err != nil {
		return core.NewError(core.CategoryCLIProcessFailed, "无法创建模型查询临时目录", core.AgentCodex)
	}
	defer os.RemoveAll(directory)
	env := []string{"PATH=" + os.Getenv("PATH")}
	if scope == "current_account" {
		env = append(env, "USER="+os.Getenv("USER"), "HOME="+os.Getenv("HOME"))
		if home := core.FirstNonEmpty(settings.HomeDirectory, os.Getenv("CODEX_HOME")); home != "" {
			env = append(env, "CODEX_HOME="+home)
		}
	} else {
		env = append(env, "HOME="+directory, "CODEX_HOME="+directory)
	}

	ctx, cancel := context.WithTimeout(ctx, time.Duration(min(settings.TimeoutSeconds, 15)*float64(time.Second)))
	defer cancel()
	process, err := agentruntime.StartProcess(agentruntime.ProcessOptions{
		ExecutablePath: executable,
		Args:           []string{commandAppServer, flagListen, listenStdio},
		Dir:            directory,
		Env:            env,
		KillGrace:      agentruntime.SecondsToDuration(settings.KillGraceSeconds),
		MaxLineBytes:   settings.MaxLineBytes,
		MaxOutputBytes: settings.MaxOutputBytes,
		MaxStderrBytes: settings.MaxStderrBytes,
		Provider:       core.AgentCodex,
	})
	if err != nil {
		return err
	}
	defer func() {
		process.CloseStdin()
		process.Terminate()
		agentruntime.DrainLines(process.Lines())
		process.Wait()
	}()

	connection := newRPCConnection(process)
	call := func(method string, params map[string]any) (map[string]any, error) {
		id, err := connection.sendRequest(method, params)
		if err != nil {
			return nil, err
		}
		for {
			select {
			case <-ctx.Done():
				return nil, agentruntime.WaitForContext(ctx, core.AgentCodex)
			case line, ok := <-process.Lines():
				if !ok {
					return nil, core.NewError(core.CategoryCLIProtocolError, "Codex 控制请求未完成", core.AgentCodex)
				}
				if line.Err != nil {
					return nil, line.Err
				}
				message, err := parseRPCLine(line.Line)
				if err != nil || !message.isResponse() || !matchesRequestID(message.ID, id) {
					continue
				}
				var result map[string]any
				if message.Error != nil || json.Unmarshal(message.Result, &result) != nil || result == nil {
					return nil, core.NewError(core.CategoryCLIProtocolError, "Codex 控制请求失败", core.AgentCodex)
				}
				return result, nil
			}
		}
	}
	if _, err := call(methodInitialize, buildInitializeParams()); err != nil {
		return err
	}
	if err := connection.sendNotification("initialized"); err != nil {
		return err
	}
	return query(call)
}

// ListModels 读取可见模型和厂商声明，禁止创建会话。
func ListModels(ctx context.Context, settings config.AgentConfig, scope string, values ...core.CatalogOptions) (*core.ModelCatalog, error) {
	options, validation := core.ResolveCatalogOptions("cli", "codex", values)
	if validation != nil {
		return nil, validation
	}
	var catalog *core.ModelCatalog
	failure := withProbe(ctx, settings, scope, func(call catalogCall) error {
		var err error
		catalog, err = discovery.ReadPages("codex", "codex", scope, "", options, func(cursor string) (map[string]any, error) {
			params := map[string]any{"includeHidden": options.IncludeHidden}
			if options.Limit > 0 {
				params["limit"] = options.Limit
			}
			if cursor != "" {
				params["cursor"] = cursor
			}
			return call("model/list", params)
		})
		return err
	})
	return catalog, failure
}

// ReadLimits 只读取当前账号的窗口和积分，不创建会话。
func ReadLimits(ctx context.Context, settings config.AgentConfig) (map[string]any, error) {
	var limits map[string]any
	err := withProbe(ctx, settings, "current_account", func(call catalogCall) error {
		var failure error
		limits, failure = call("account/rateLimits/read", map[string]any{})
		return failure
	})
	return limits, err
}
