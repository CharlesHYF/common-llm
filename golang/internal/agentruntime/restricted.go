// 在独立目录运行受限单轮任务，核对 CLI 权限、终态和图片来源
// 创建日期：2026-12-31
// 修改日期：2026-12-31

package agentruntime

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"io"
	"iter"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/CharlesHYF/common-llm/golang/config"
	"github.com/CharlesHYF/common-llm/golang/core"
)

var (
	permissionCodes  = []string{"oauth_org_not_allowed", "account_on_hold", "verification_required"}
	otherClaudeCodes = []string{"overloaded", "invalid_request", "server_error", "max_output_tokens"}
	authCodes        = []string{"invalid_api_key", "authentication_error", "authentication_failed", "cloud_credential_error", "unauthorized", "authenticationFailed"}
	billingCodes     = []string{"insufficient_balance", "credit_balance_exhausted", "billing_error"}
	quotaCodes       = []string{"insufficient_quota", "organization_spend_limit_exceeded", "organization_usage_limit_exceeded", "project_spend_limit_exceeded", "api_key_spend_limit_exceeded"}
	usageCodes       = []string{"usageLimitExceeded", "usage_limit_reached"}
	rateCodes        = []string{"rate_limit_exceeded", "rate_limit_error", "rateLimitExceeded", "rate_limit"}
)

type restrictedRun struct {
	ctx          context.Context
	quota        *core.QuotaWatch
	settings     config.AgentConfig
	request      *core.AgentRequest
	builder      *core.AgentEventBuilder
	events       *EventQueue
	lines        *bufio.Scanner
	input        *json.Encoder
	home         string
	output       string
	text         string
	usage        *core.AgentUsage
	artifacts    []core.AgentArtifact
	turnParams   map[string]any
	isKeyLogin   bool
	claudeError  string
	claudeStatus int
	names        []string
	calls        []core.ToolCall
}

func (run *restrictedRun) invalid() *core.Error {
	return core.NewError(core.CategoryCLIProtocolError, "受限 CLI 响应不完整", run.settings.Name)
}

func (run *restrictedRun) denied() *core.Error {
	return core.NewError(core.CategorySandboxDenied, "CLI 未满足受限执行要求", run.settings.Name)
}

func (run *restrictedRun) validate() error {
	request := run.request
	settings := run.settings
	conflict := core.NewError(core.CategoryConfigInvalid, "受限模式与请求或配置冲突", settings.Name)
	if err := ValidateAgentRequest(request, settings.Name); err != nil {
		return err
	}
	if (request.ExecutionMode != "ephemeral" && request.ExecutionMode != "ephemeral_image") || (request.Scope != "" && request.Scope != "isolated" && request.Scope != "current_account") || request.SessionID != "" || request.PermissionMode != "" || (request.SandboxMode != "" && request.SandboxMode != "read-only") || request.WorkingDirectory != "" || len(request.AllowedTools)+len(request.EnvAllowlist)+len(request.NativeOptions)+len(settings.NativeOptions)+len(settings.AllowedTools)+len(settings.EnvAllowlist) > 0 {
		return conflict
	}

	if err := run.buildTurn(); err != nil {
		return err
	}

	reasoning := request.Reasoning
	if reasoning != nil && ((reasoning.Ultracode != nil && *reasoning.Ultracode) || reasoning.BudgetTokens != nil || reasoning.IncludeContent || reasoning.SummaryMode != "") {
		return core.NewError(core.CategorySDKUnsupportedFeature, "受限模式仅支持速度和思考档位", settings.Name)
	}

	tier, err := reasoning.ResolveTier(settings.Name, request.ModelInfo, settings.Name)
	if err != nil {
		return err
	}
	if reasoning != nil && settings.Name == core.AgentClaudeCode && reasoning.Fast != nil {
		tier = "standard"
		if *reasoning.Fast {
			tier = "fast"
		}
	}
	run.builder.Execution.RequestedServiceTier = core.NonEmptyStringPtr(tier)
	if request.ExecutionMode == "ephemeral_image" {
		folder := request.OutputDirectory
		info, statErr := os.Lstat(folder)
		if settings.Name != core.AgentCodex || !filepath.IsAbs(folder) || statErr != nil || !info.IsDir() {
			return conflict
		}
		run.output, err = filepath.EvalSymlinks(folder)
		if err != nil {
			return conflict
		}
	} else if request.OutputDirectory != "" {
		return conflict
	}
	return nil
}

func (run *restrictedRun) buildArgs(program string, env []string) ([]string, error) {
	if run.settings.Name == core.AgentCodex {
		policy := "[analytics]\nenabled = false\n[features]\napps = false\nplugins = false\ntool_suggest = false\nimage_generation = " + strconv.FormatBool(run.output != "") + "\n"
		if run.settings.AuthMode == config.AuthModeAPIKey {
			policy = "cli_auth_credentials_store = \"file\"\n" + policy
		}
		if os.WriteFile(filepath.Join(run.home, "config.toml"), []byte(policy), 0600) != nil {
			return nil, run.denied()
		}
		return []string{"app-server"}, nil
	}

	probe, err := runProbeProcess(run.ctx, program, []string{"--help"}, env, run.settings.Name, run.home)
	if err != nil {
		return nil, err
	}
	for _, option := range []string{"--tools", "--no-session-persistence", "--strict-mcp-config", "--permission-mode"} {
		if probe.exitCode != 0 || !slices.Contains(strings.Fields(probe.stdout), option) {
			return nil, core.NewError(core.CategorySDKUnsupportedFeature, "CLI 未声明受限执行参数", run.settings.Name)
		}
	}
	args := []string{"--print", "--verbose", "--input-format", "stream-json", "--output-format", "stream-json", "--no-session-persistence", "--tools", "", "--strict-mcp-config", "--mcp-config", `{"mcpServers":{}}`, "--setting-sources", "", "--disable-slash-commands", "--permission-mode", "dontAsk"}
	if run.request.Model != "" {
		args = append(args, "--model", run.request.Model)
	}
	if reasoning := run.request.Reasoning; reasoning != nil {
		if reasoning.Fast != nil {
			args = append(args, "--settings", `{"fastMode":`+strconv.FormatBool(*reasoning.Fast)+"}")
		}
		if reasoning.Effort != "" {
			args = append(args, "--effort", string(reasoning.Effort))
		}
	}
	return args, nil
}

func (run *restrictedRun) execute() error {
	folder, err := os.MkdirTemp("", "common-llm-")
	if err != nil {
		return run.denied()
	}
	defer os.RemoveAll(folder)
	run.home, err = filepath.EvalSymlinks(folder)
	if err != nil {
		return run.denied()
	}
	env := isolatedEnvironment(run.home)
	program, err := verifyProgram(run.ctx, run.settings, run.home, env)
	if err != nil {
		return err
	}
	if run.request.Scope == "current_account" {
		status, loginErr := checkIdentity(run.ctx, run.settings, program, run.home, &env)
		if loginErr != nil {
			return loginErr
		}
		if status.Status != "authenticated" {
			return core.NewError(core.CategoryAuthFailed, "指定 CLI 没有可用的本机登录", run.settings.Name)
		}
	} else {
		env = append(env, "CLAUDE_CONFIG_DIR="+run.home)
		if run.settings.AuthMode == config.AuthModeAPIKey && run.settings.Name == core.AgentClaudeCode {
			env = append(env, "ANTHROPIC_API_KEY="+run.settings.APIKey)
		}
	}

	args, err := run.buildArgs(program, env)
	if err != nil {
		return err
	}
	process := exec.CommandContext(run.ctx, program, args...)
	process.Env, process.Dir = env, run.home
	process.WaitDelay = time.Second
	input, err := process.StdinPipe()
	if err != nil {
		return run.invalid()
	}
	defer input.Close()
	output, err := process.StdoutPipe()
	if err != nil {
		return run.invalid()
	}
	defer output.Close()
	if process.Start() != nil {
		return run.invalid()
	}
	defer func() {
		_ = process.Process.Kill()
		_ = process.Wait()
	}()
	run.input = json.NewEncoder(input)
	run.lines = bufio.NewScanner(io.LimitReader(output, run.settings.MaxOutputBytes))
	run.lines.Buffer(make([]byte, min(4096, run.settings.MaxLineBytes)), int(run.settings.MaxLineBytes))
	started := run.builder.NewEvent(core.AgentEventStarted)
	started.Model = core.NonEmptyStringPtr(run.request.Model)
	started.WorkingDirectory = run.home
	run.events.Push(started)
	if run.settings.Name == core.AgentClaudeCode {
		return run.claude()
	}
	return run.codex()
}

func (run *restrictedRun) read() (map[string]any, error) {
	var packet map[string]any
	if !run.lines.Scan() || json.Unmarshal(run.lines.Bytes(), &packet) != nil || packet == nil {
		return nil, run.invalid()
	}
	if event, _ := packet["params"].(map[string]any); packet["method"] == "remoteControl/status/changed" && event["status"] != "disabled" {
		return nil, run.denied()
	}

	if run.isKeyLogin {
		params, _ := packet["params"].(map[string]any)
		if packet["method"] == "account/login/completed" && (params["success"] != true || params["error"] != nil) {
			return nil, core.NewError(core.CategoryAuthFailed, "Codex API 密钥登录失败", run.settings.Name)
		}
		if mode, hasMode := params["authMode"]; packet["method"] == "account/updated" && hasMode && mode != "apikey" && mode != "apiKey" {
			return nil, core.NewError(core.CategoryAuthFailed, "Codex 登录方式与指定密钥不一致", run.settings.Name)
		}
	}

	if packet["type"] == "rate_limit_event" || packet["method"] == "account/rateLimits/updated" {
		if _, err := run.quota.Observe(packet, run.request.Model); err != nil {
			return nil, run.invalid()
		}
	}

	return packet, nil
}

func (run *restrictedRun) send(packet map[string]any, isTask bool) error {
	if run.ctx.Err() != nil {
		return run.invalid()
	}
	if isTask {
		run.builder.Execution.Dispatch = "unknown"
	}
	if run.input.Encode(packet) != nil {
		return run.invalid()
	}
	if isTask {
		run.builder.Execution.Dispatch = "sent"
	}
	return nil
}

func (run *restrictedRun) call(index int, method string, params map[string]any) (map[string]any, error) {
	if err := run.send(map[string]any{"id": index, "method": method, "params": params}, method == "turn/start"); err != nil {
		return nil, err
	}
	for {
		packet, err := run.read()
		if err != nil {
			return nil, err
		}
		if packet["method"] != nil && packet["id"] != nil {
			return nil, run.denied()
		}
		if id, hasID := packet["id"]; hasID {
			// 受限调用串行等待单个回复，其他编号可能是重复或错配的回执。
			if id != float64(index) {
				return nil, run.invalid()
			}

			_, failed := packet["error"].(map[string]any)
			if method == "account/login/start" && failed {
				failure := run.failure(packet)
				if failure.Info.Category == core.CategoryProviderError {
					return nil, core.NewError(core.CategoryAuthFailed, "Codex 未接受 API 密钥登录", run.settings.Name)
				}
				return nil, failure
			}
			if method == "turn/start" && failed {
				return nil, run.finish("error", false, packet)
			}

			result, ok := packet["result"].(map[string]any)
			if !ok || packet["error"] != nil {
				return nil, run.invalid()
			}
			return result, nil
		}
	}
}

func readCount(row map[string]any, key string) *int64 {
	value, ok := row[key].(float64)
	if !ok || value < 0 || value != float64(int64(value)) {
		return nil
	}
	return core.Int64Ptr(int64(value))
}

func (run *restrictedRun) recordUsage(counts core.AgentUsage) {
	run.usage = &counts
	event := run.builder.NewEvent(core.AgentEventUsage)
	event.Usage = run.usage
	run.events.Push(event)
}

func readClaudeStatus(packet map[string]any) int {
	status := readCount(packet, "api_error_status")
	if status == nil || *status < 400 || *status > 599 {
		return 0
	}
	return int(*status)
}

func isSpecificError(code string) bool {
	return slices.Contains(authCodes, code) || slices.Contains(billingCodes, code) ||
		slices.Contains(quotaCodes, code) || slices.Contains(usageCodes, code) ||
		slices.Contains(permissionCodes, code) || code == "model_not_found"
}

func parseClaudeError(code, message, previous string) string {
	text := strings.ToLower(message)
	switch {
	case isSpecificError(code):
		return code
	case core.IsLoginError(text), strings.Contains(text, "invalid api key"), strings.Contains(text, "invalid x-api-key"):
		return "authentication_failed"
	case strings.Contains(text, "credit balance is too low"), strings.Contains(text, "insufficient balance"):
		return "insufficient_balance"
	case isSpecificError(previous):
		return previous
	case strings.Contains(text, "hit your limit"), strings.Contains(text, "hit your usage limit"),
		strings.Contains(text, "hit your session limit"), strings.Contains(text, "hit your weekly limit"), strings.Contains(text, "usage limit reached"):
		return "usage_limit_reached"
	case slices.Contains(rateCodes, code), slices.Contains(otherClaudeCodes, code):
		return code
	}
	return previous
}

func (run *restrictedRun) failure(packet map[string]any) *core.Error {
	detail, hasDetail := packet["error"].(map[string]any)
	if !hasDetail {
		detail = packet
	}

	code, _ := detail["codexErrorInfo"].(string)
	if values, ok := detail["codexErrorInfo"].(map[string]any); ok && len(values) == 1 {
		for name := range values {
			code = name
		}
	}

	if code == "" {
		code, _ = detail["code"].(string)
	}

	if code == "" {
		code, _ = detail["error"].(string)
	}

	model := run.request.Model
	snapshot := run.quota.Snapshot()
	availability := snapshot.GetAvailability(model)
	message, _ := detail["message"].(string)
	if message == "" {
		if messages, ok := packet["errors"].([]any); ok && len(messages) > 0 {
			raw, _ := json.Marshal(messages)
			message = string(raw)
		} else if message, _ = packet["errors"].(string); message == "" {
			message, _ = packet["result"].(string)
		}
	}
	status := 0
	if run.settings.Name == core.AgentClaudeCode {
		status = readClaudeStatus(packet)
		if status == 0 {
			status = run.claudeStatus
		}
		if code == "" && hasDetail {
			code, _ = detail["type"].(string)
		}
		code = parseClaudeError(code, message, run.claudeError)
	}
	category := core.CategoryProviderError
	description := "CLI 明确返回任务失败"
	hasWindow := false
	switch {
	case slices.Contains(authCodes, code), detail["code"] == float64(401), status == 401, core.IsLoginError(message):
		category = core.CategoryAuthFailed
		description = "CLI 登录失效或 API 密钥无效"
	case slices.Contains(billingCodes, code), status == 402:
		category = core.CategoryQuotaExceeded
		description = "CLI 账户余额不足或账单受限"
	case slices.Contains(quotaCodes, code):
		category = core.CategoryQuotaExceeded
		description = "CLI 账户额度或预算耗尽"
	case slices.Contains(permissionCodes, code), status == 403:
		category = core.CategoryPermissionDenied
		description = "CLI 账户无权执行本次请求"
	case code == "model_not_found", status == 404:
		category = core.CategoryModelUnavailable
		description = "CLI 请求的模型不可用"
	case availability.Status == "blocked", slices.Contains(usageCodes, code):
		category = core.CategoryQuotaExceeded
		description = "CLI 使用额度已达上限"
		hasWindow = availability.Status == "blocked"
	case slices.Contains(rateCodes, code), detail["code"] == float64(429), status == 429:
		category = core.CategoryRateLimited
		description = "CLI 请求受到限流"
	}

	failure := core.NewError(category, description, run.settings.Name)
	if isSpecificError(code) || slices.Contains(rateCodes, code) || slices.Contains(otherClaudeCodes, code) {
		failure.WithVendorCode(code)
	}
	if status != 0 {
		failure.WithStatusCode(status)
	}

	failure.Info.Retriable = false
	if hasWindow {
		failure.Info.AvailableAt = availability.AvailableAt
		for _, window := range snapshot.Windows {
			if window.Status == "blocked" && reflect.DeepEqual(window.ResetAt, availability.AvailableAt) && (window.Scope == "account" || window.Scope == "model:"+model ||
				slices.Contains(strings.Split(strings.ReplaceAll(strings.ToLower(model), ".", "-"), "-"), window.Scope)) {
				failure.Info.Limit = core.StringPtr(window.Name)
				break
			}
		}
	}

	return failure
}

func (run *restrictedRun) finish(reason string, success bool, packet map[string]any) error {
	run.builder.Execution.VendorFinishReason = core.NonEmptyStringPtr(reason)
	if !success {
		run.builder.Execution.FailureConfirmed = core.BoolPtr(true)
		return run.failure(packet)
	}
	return nil
}

func hasRestrictedTools(packet map[string]any) bool {
	for _, key := range []string{"tools", "dynamicTools", "mcp_servers"} {
		raw := packet[key]
		if entries, ok := raw.([]any); raw != nil && (!ok || len(entries) != 0) {
			return true
		}
	}

	return false
}

func hasConflictingConfig(packet, options map[string]any) bool {
	if hasRestrictedTools(packet) {
		return true
	}

	if packet["config"] == nil {
		return false
	}

	config, ok := packet["config"].(map[string]any)
	if !ok {
		return true
	}

	for key, expected := range options {
		section := config
		for {
			if actual, found := section[key]; found && !reflect.DeepEqual(actual, expected) {
				return true
			}

			group, name, nested := strings.Cut(key, ".")
			raw, found := section[group]
			if !nested || !found {
				break
			}

			section, ok = raw.(map[string]any)
			if !ok {
				return true
			}

			key = name
		}
	}

	return false
}

func (run *restrictedRun) claude() error {
	if err := run.send(map[string]any{"type": "control_request", "request_id": "init", "request": map[string]any{"subtype": "initialize"}}, false); err != nil {
		return err
	}
	for {
		reply, err := run.read()
		if err != nil {
			return err
		}
		if hasRestrictedTools(reply) {
			return run.denied()
		}

		if reply["type"] == "system" {
			continue
		}
		response, _ := reply["response"].(map[string]any)
		limits, _ := response["response"].(map[string]any)
		if hasRestrictedTools(limits) || reply["type"] != "control_response" || response["request_id"] != "init" || response["subtype"] != "success" {
			return run.denied()
		}
		break
	}
	var content any = run.request.Prompt
	if len(run.request.Images) > 0 {
		content = run.turnParams["input"]
	}
	if err := run.send(map[string]any{
		"type":               "user",
		"session_id":         "",
		"parent_tool_use_id": nil,
		"message": map[string]any{
			"role":    "user",
			"content": content,
		},
	}, true); err != nil {
		return err
	}
	for {
		reply, err := run.read()
		if err != nil {
			return err
		}
		if reply["type"] == "control_request" || hasRestrictedTools(reply) {
			return run.denied()
		}
		if reply["type"] == "assistant" {
			code, _ := reply["error"].(string)
			// 同一回复的多个内容块可能只有一块携带失败原因。
			run.claudeError = parseClaudeError(code, "", run.claudeError)
			if status := readClaudeStatus(reply); status != 0 {
				run.claudeStatus = status
			}
			continue
		}
		if reply["type"] != "result" {
			continue
		}
		if row, ok := reply["usage"].(map[string]any); ok {
			usage := core.AgentUsage{
				InputTokens:       readCount(row, "input_tokens"),
				OutputTokens:      readCount(row, "output_tokens"),
				CacheWriteTokens:  readCount(row, "cache_creation_input_tokens"),
				CachedInputTokens: readCount(row, "cache_read_input_tokens"),
			}
			if usage.InputTokens != nil {
				for _, entry := range []*int64{usage.CacheWriteTokens, usage.CachedInputTokens} {
					if entry != nil {
						*usage.InputTokens += *entry
					}
				}
				if usage.OutputTokens != nil {
					usage.TotalTokens = core.Int64Ptr(*usage.InputTokens + *usage.OutputTokens)
				}
			}
			speed, _ := row["speed"].(string)
			run.builder.Execution.RecordTier(speed)
			run.recordUsage(usage)
		}
		reason, _ := reply["subtype"].(string)
		if reason == "success" && reply["is_error"] == false {
			run.text, _ = reply["result"].(string)
			return run.finish(reason, true, reply)
		}
		if reply["is_error"] != true || (reason != "success" && !strings.HasPrefix(reason, "error_")) {
			return run.invalid()
		}

		return run.finish(reason, false, reply)
	}
}

func (run *restrictedRun) codex() error {
	if _, err := run.call(1, "initialize", map[string]any{"clientInfo": map[string]any{"name": "common-llm", "version": core.Version}}); err != nil {
		return err
	}
	if err := run.send(map[string]any{"method": "initialized"}, false); err != nil {
		return err
	}
	if run.request.Scope == "current_account" {
		account, err := run.call(2, "account/read", map[string]any{"refreshToken": false})
		if err != nil {
			return err
		}
		if account["requiresOpenaiAuth"] == true && account["account"] == nil {
			return core.NewError(core.CategoryAuthFailed, "CLI 未登录", run.settings.Name)
		}
	} else if run.settings.AuthMode == config.AuthModeAPIKey {
		run.isKeyLogin = true
		login, err := run.call(2, "account/login/start", map[string]any{
			"type":   "apiKey",
			"apiKey": run.settings.APIKey,
		})
		if err != nil {
			return err
		}
		if login["type"] != "apiKey" {
			return run.invalid()
		}
	}
	options := map[string]any{
		"features.image_generation":                     run.output != "",
		"tools.experimental_request_user_input.enabled": false,
		"tools.update_plan.enabled":                     false,
		"web_search":                                    "disabled",
		"mcp_servers":                                   map[string]any{},
	}
	for _, key := range []string{"shell_tool", "unified_exec", "goals", "multi_agent", "multi_agent_v2", "view_image", "apps", "plugins", "tool_suggest", "apply_patch_freeform", "js_repl", "web_search_request", "request_rule", "memories"} {
		options["features."+key] = false
	}
	start, err := run.call(3, "thread/start", map[string]any{
		"model":          core.NonEmptyStringPtr(run.request.Model),
		"ephemeral":      true,
		"sandbox":        "read-only",
		"approvalPolicy": "never",
		"config":         options,
	})
	if err != nil {
		return err
	}
	thread, _ := start["thread"].(map[string]any)
	threadID, _ := thread["id"].(string)
	sandbox, _ := start["sandbox"].(map[string]any)
	if threadID == "" || thread["ephemeral"] != true || sandbox["type"] != "readOnly" || sandbox["networkAccess"] != false || (start["approvalPolicy"] != "never" && start["approvalPolicy"] != "on-request") {
		return run.denied()
	}
	if hasConflictingConfig(start, options) || hasConflictingConfig(thread, options) {
		return run.denied()
	}

	if turns, ok := thread["turns"].([]any); thread["turns"] != nil && (!ok || len(turns) != 0) {
		return run.denied()
	}

	actual, _ := start["model"].(string)
	if requested := run.request.Model; requested != "" && actual != requested && (run.request.ModelInfo == nil || actual != run.request.ModelInfo.ID) {
		return run.denied()
	}

	params := run.turnParams
	params["threadId"] = threadID
	if tier := run.builder.Execution.RequestedServiceTier; tier != nil {
		params["serviceTierForTurn"] = *tier
	}
	if reasoning := run.request.Reasoning; reasoning != nil && reasoning.Effort != "" {
		params["effort"] = reasoning.Effort
	}
	reply, err := run.call(4, "turn/start", params)
	if err != nil {
		return err
	}
	turn, _ := reply["turn"].(map[string]any)
	turnID, _ := turn["id"].(string)
	if turnID == "" {
		return run.invalid()
	}
	return run.readTurn(threadID, turnID)
}

func (run *restrictedRun) readTurn(threadID, turnID string) error {
	var imageID string
	var image map[string]any
	for {
		packet, err := run.read()
		if err != nil {
			return err
		}
		method, _ := packet["method"].(string)
		event, _ := packet["params"].(map[string]any)
		if packet["id"] != nil {
			return run.denied()
		}
		if !slices.Contains([]string{"turn/completed", "thread/tokenUsage/updated", "item/started", "item/completed"}, method) {
			continue
		}
		if event["threadId"] != threadID {
			return run.denied()
		}
		if method == "turn/completed" {
			turn, _ := event["turn"].(map[string]any)
			status, _ := turn["status"].(string)
			if turn["id"] != turnID || status == "" {
				return run.invalid()
			}
			tier, _ := turn["serviceTier"].(string)
			run.builder.Execution.RecordTier(tier)
			if status == "interrupted" {
				run.builder.Execution.VendorFinishReason = core.StringPtr(status)
				return context.Canceled
			}

			if status != "completed" && status != "failed" {
				return run.invalid()
			}

			if status == "completed" && len(run.names) > 0 {
				if err := run.parseProposals(turnID); err != nil {
					return err
				}
			}

			if status == "completed" && run.output != "" {
				if image == nil {
					return run.invalid()
				}
				if err := run.saveImage(threadID, turnID, imageID, image); err != nil {
					return err
				}
			}
			return run.finish(status, status == "completed", turn)
		}
		if event["turnId"] != turnID {
			return run.denied()
		}
		if method == "thread/tokenUsage/updated" {
			usage, _ := event["tokenUsage"].(map[string]any)
			total, _ := usage["total"].(map[string]any)
			run.recordUsage(core.AgentUsage{
				InputTokens:       readCount(total, "inputTokens"),
				OutputTokens:      readCount(total, "outputTokens"),
				CachedInputTokens: readCount(total, "cachedInputTokens"),
				ReasoningTokens:   readCount(total, "reasoningOutputTokens"),
				TotalTokens:       readCount(total, "totalTokens"),
			})
			continue
		}
		block, _ := event["item"].(map[string]any)
		switch block["type"] {
		case "agentMessage":
			if method == "item/completed" {
				run.text, _ = block["text"].(string)
			}
		case "userMessage", "reasoning":
			continue
		case "imageGeneration":
			id, _ := block["id"].(string)
			if run.output == "" || id == "" || image != nil {
				return run.denied()
			}
			if method == "item/started" && imageID == "" {
				imageID = id
			} else if method == "item/completed" && imageID == id && block["status"] == "completed" {
				image = block
			} else {
				return run.invalid()
			}
		default:
			return run.denied()
		}
	}
}

func (run *restrictedRun) saveImage(threadID, turnID, imageID string, image map[string]any) error {
	const maximum = 10 * 1024 * 1024
	source, _ := image["savedPath"].(string)
	folder := filepath.Join(run.home, "generated_images", threadID)
	resolved, _ := filepath.EvalSymlinks(folder)
	output, _ := filepath.EvalSymlinks(run.output)
	if !regexp.MustCompile(`^[\w-]+$`).MatchString(threadID) || filepath.Clean(source) != source || filepath.Dir(source) != folder || filepath.Ext(source) != ".png" || resolved != folder || output != run.output {
		return run.denied()
	}
	info, err := os.Lstat(source)
	if err != nil || !info.Mode().IsRegular() || info.Size() <= 8 || info.Size() > maximum {
		return run.denied()
	}
	meta := reflect.Indirect(reflect.ValueOf(info.Sys()))
	if meta.Kind() != reflect.Struct {
		return run.denied()
	}
	links := meta.FieldByName("Nlink")
	if !links.CanUint() || links.Uint() != 1 {
		return run.denied()
	}
	file, err := os.Open(source)
	if err != nil {
		return run.denied()
	}
	defer file.Close()
	current, err := file.Stat()
	if err != nil || !os.SameFile(info, current) {
		return run.denied()
	}
	content, err := io.ReadAll(io.LimitReader(file, maximum+1))
	if err != nil || int64(len(content)) != info.Size() || !bytes.HasPrefix(content, []byte("\x89PNG\r\n\x1a\n")) {
		return run.denied()
	}
	target, err := os.CreateTemp(output, "*.png")
	if err != nil {
		return run.denied()
	}
	_, err = target.Write(content)
	if target.Close() != nil || err != nil {
		_ = os.Remove(target.Name())
		return run.denied()
	}
	run.artifacts = []core.AgentArtifact{{
		ThreadID:  threadID,
		TurnID:    turnID,
		ItemID:    imageID,
		MediaType: "image/png",
		Path:      target.Name(),
	}}
	return nil
}

// RunRestricted 复用普通任务的并发限制、取消登记和终态事件。
func RunRestricted(ctx context.Context, settings config.AgentConfig, request *core.AgentRequest, builder *core.AgentEventBuilder, limiter *RunLimiter, registry *RunRegistry, origin *core.ModelOrigin) iter.Seq[core.AgentEvent] {
	run := &restrictedRun{
		quota:    core.NewQuotaWatch(settings.Name, func() bool { return true }),
		settings: settings,
		request:  request,
		builder:  builder,
		events:   NewEventQueue(settings.MaxBufferedEvents),
	}
	if err := run.validate(); err != nil {
		return FailedBeforeStart(builder, err, settings.Name)
	}
	if err := request.ValidateAgentReasoning(settings.NativeOptions, origin); err != nil {
		return FailedBeforeStart(builder, err, settings.Name)
	}
	if err := limiter.TryAcquire(settings.Name); err != nil {
		return FailedBeforeStart(builder, err, settings.Name)
	}
	runCtx, cancel := context.WithTimeout(ctx, ResolveRunTimeout(request, settings))
	run.ctx = runCtx
	if !registry.Register(builder.RunID(), cancel) {
		cancel()
		limiter.Release()
		return FailedBeforeStart(builder, core.NewError(core.CategoryConfigInvalid, "客户端关闭后不能执行任务", settings.Name), settings.Name)
	}

	go func() {
		defer cancel()
		defer registry.Unregister(builder.RunID())
		defer limiter.Release()
		defer run.events.Close()
		err := run.execute()
		if runCtx.Err() != nil || err == context.Canceled {
			for _, artifact := range run.artifacts {
				_ = os.Remove(artifact.Path)
			}
			if runCtx.Err() == context.Canceled || err == context.Canceled {
				run.events.Push(TerminalCancelled(builder, "", run.usage, nil, settings.Name))
				return
			}
			err = core.NewError(core.CategoryTimeout, "受限任务超时", settings.Name)
		}
		if err != nil {
			run.events.Push(TerminalFailed(builder, core.AsError(err, settings.Name), "", run.usage, nil))
			return
		}
		terminal := TerminalCompleted(builder, run.text, run.usage, nil)
		terminal.Result.Artifacts = run.artifacts
		terminal.Result.ToolCalls = run.calls
		run.events.Push(terminal)
	}()
	return IterateEvents(run.events, cancel)
}
