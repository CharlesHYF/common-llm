// 在独立目录核验本机登录文件、程序版本和登录状态
// 创建日期：2026-12-31
// 修改日期：2026-12-31

package agentruntime

import (
	"context"
	"encoding/json"
	"io"
	"os"
	"path/filepath"
	"reflect"
	"runtime"
	"strings"
	"time"

	"github.com/CharlesHYF/common-llm/golang/config"
	"github.com/CharlesHYF/common-llm/golang/core"
)

func isolatedEnvironment(home string) []string {
	return []string{
		"HOME=" + home,
		"CODEX_HOME=" + home,
		"TMPDIR=" + home,
		"PATH=/usr/bin:/bin:/usr/local/bin:/opt/homebrew/bin",
		"CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1",
		"CLAUDE_CODE_DISABLE_AUTO_MEMORY=1",
	}
}

func verifyProgram(ctx context.Context, settings config.AgentConfig, home string, environment []string) (string, error) {
	path := settings.ExecutablePath
	opposite, minimum := "codex", "2.1.325"
	if settings.Name == core.AgentCodex {
		opposite, minimum = "claude", "0.169.0"
	}

	if !filepath.IsAbs(path) || filepath.Base(path) == opposite {
		return "", core.NewError(core.CategoryConfigInvalid, "请限定对应 CLI 的绝对路径", settings.Name)
	}

	program, err := filepath.EvalSymlinks(path)
	if err != nil {
		return "", core.NewError(core.CategoryCLINotFound, "指定的 CLI 不可执行", settings.Name)
	}

	output, err := runProbeProcess(ctx, program, []string{"--version"}, environment, settings.Name, home)
	if err != nil {
		return "", err
	}
	version := ParseVersion(output.stdout)
	raw := strings.TrimSpace(output.stdout)
	isValid := raw == version || (settings.Name == core.AgentCodex && raw == "codex-cli "+version) || (settings.Name == core.AgentClaudeCode && raw == version+" (Claude Code)")
	if output.exitCode != 0 || version == "" || !isValid || CompareVersions(version, minimum) < 0 {
		return "", core.NewError(core.CategoryCLIVersionUnsupported, "无法核验指定 CLI 的版本", settings.Name)
	}
	return program, nil
}

func stageIdentity(settings config.AgentConfig, home string, env *[]string) (core.LoginStatus, error) {
	isCodex := settings.Name == core.AgentCodex
	dirName, envName, filename, section, accessName := ".claude", "CLAUDE_CONFIG_DIR", ".credentials.json", "claudeAiOauth", "accessToken"
	if isCodex {
		dirName, envName, filename, section, accessName = ".codex", "CODEX_HOME", "auth.json", "tokens", "access_token"
	}

	status := core.LoginStatus{Status: "unauthenticated"}
	root := core.FirstNonEmpty(settings.HomeDirectory, os.Getenv(envName))
	isDefault := root == ""
	if isDefault {
		base, err := os.UserHomeDir()
		if err != nil {
			return status, nil
		}
		root = filepath.Join(base, dirName)
	}

	denied := core.NewError(core.CategorySandboxDenied, "本机登录文件权限或来源不符合要求", settings.Name)
	folder, err := os.Lstat(root)
	if !filepath.IsAbs(root) || (err == nil && !folder.IsDir()) {
		return status, denied
	}
	path := filepath.Join(root, filename)
	info, err := os.Lstat(path)
	if err != nil {
		if os.IsNotExist(err) && !isCodex && runtime.GOOS == "darwin" && isDefault {
			status.Status = "unknown"
		}
		return status, nil
	}

	if !info.Mode().IsRegular() || info.Mode().Perm()&0077 != 0 || info.Size() > 1048576 {
		return status, denied
	}
	metadata := reflect.Indirect(reflect.ValueOf(info.Sys()))
	if metadata.Kind() != reflect.Struct {
		return status, denied
	}
	owner, links := metadata.FieldByName("Uid"), metadata.FieldByName("Nlink")
	if !owner.CanUint() || !links.CanUint() || owner.Uint() != uint64(os.Getuid()) || links.Uint() != 1 {
		return status, denied
	}

	file, err := os.Open(path)
	if err != nil {
		return status, denied
	}
	defer file.Close()
	current, err := file.Stat()
	if err != nil || !os.SameFile(info, current) {
		return status, denied
	}
	payload, err := io.ReadAll(io.LimitReader(file, 1048577))
	var identity map[string]any
	if err != nil || json.Unmarshal(payload, &identity) != nil {
		return status, nil
	}
	tokens, _ := identity[section].(map[string]any)
	for _, value := range []any{tokens["expiresAt"], tokens["expires_at"], identity["expires_at"]} {
		if value == nil {
			continue
		}
		expiry, ok := value.(float64)
		if !ok || float64(int64(expiry)) != expiry {
			return status, nil
		}
		if expiry >= 1e11 {
			expiry /= 1000
		}
		status.ExpiresAt = core.Int64Ptr(int64(expiry))
		if *status.ExpiresAt <= time.Now().Unix() {
			status.Status = "expired"
			return status, nil
		}
		break
	}

	access, _ := tokens[accessName].(string)
	key, _ := identity["OPENAI_API_KEY"].(string)
	selected := map[string]any{}
	if isCodex && strings.TrimSpace(key) != "" && access == "" {
		selected["OPENAI_API_KEY"] = key
	} else if strings.TrimSpace(access) != "" {
		if !isCodex {
			*env = append(*env, "CLAUDE_CODE_OAUTH_TOKEN="+access)
			status.Status = "unknown"
			return status, nil
		}

		allowed := map[string]string{"access_token": access}
		for _, name := range []string{"id_token", "account_id"} {
			if value, ok := tokens[name].(string); ok {
				allowed[name] = value
			}
		}

		selected["auth_mode"] = "chatgpt"
		selected["tokens"] = allowed
	} else {
		return status, nil
	}

	content, err := json.Marshal(selected)
	if err != nil {
		return status, denied
	}
	target, err := os.OpenFile(filepath.Join(home, "auth.json"), os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return status, denied
	}
	_, err = target.Write(content)
	if target.Close() != nil || err != nil {
		return status, denied
	}
	status.Status = "unknown"
	return status, nil
}

func checkIdentity(ctx context.Context, settings config.AgentConfig, program, home string, env *[]string) (core.LoginStatus, error) {
	if settings.AuthMode != config.AuthModeCLIExistingSession || settings.APIKey != "" {
		return core.LoginStatus{}, core.NewError(core.CategoryConfigInvalid, "本机身份与其他认证方式互斥", settings.Name)
	}

	if runtime.GOOS == "windows" {
		return core.LoginStatus{Status: "unsupported"}, nil
	}
	status, err := stageIdentity(settings, home, env)
	if err != nil || status.Status != "unknown" {
		return status, err
	}
	args := []string{"--setting-sources", "", "auth", "status", "--json"}
	if settings.Name == core.AgentCodex {
		args = []string{"login", "status"}
	}
	output, err := runProbeProcess(ctx, program, args, *env, settings.Name, home)
	if err != nil {
		return status, err
	}
	if output.isTimedOut {
		return status, core.NewError(core.CategoryTimeout, "检查登录状态超时", settings.Name)
	}
	if settings.Name == core.AgentCodex {
		text := strings.ToLower(strings.TrimSpace(output.stdout + output.stderr))
		if output.exitCode == 0 && strings.HasPrefix(text, "logged in") {
			status.Status = "authenticated"
		} else if strings.HasPrefix(text, "not logged in") {
			status.Status = "unauthenticated"
		}
	} else {
		var reply struct {
			LoggedIn *bool `json:"loggedIn"`
		}
		if json.Unmarshal([]byte(output.stdout), &reply) == nil && reply.LoggedIn != nil {
			status.Status = "unauthenticated"
			if output.exitCode == 0 && *reply.LoggedIn {
				status.Status = "authenticated"
			}
		}
	}
	return status, nil
}

// LoginStatus 限定当前账号来源，隔离模式不访问用户凭据。
func LoginStatus(ctx context.Context, settings config.AgentConfig, scope string) (core.LoginStatus, error) {
	unknown := core.LoginStatus{Status: "unknown"}
	if scope == "isolated" {
		return unknown, nil
	}
	if scope != "current_account" {
		return unknown, core.NewError(core.CategoryConfigInvalid, "请指定登录检查作用域", settings.Name)
	}
	ctx, cancel := context.WithTimeout(ctx, min(15*time.Second, time.Duration(settings.TimeoutSeconds*float64(time.Second))))
	defer cancel()
	home, err := os.MkdirTemp("", "common-llm-")
	if err != nil {
		return unknown, core.NewError(core.CategorySandboxDenied, "无法创建独立目录", settings.Name)
	}
	defer os.RemoveAll(home)
	env := isolatedEnvironment(home)
	program, err := verifyProgram(ctx, settings, home, env)
	if err != nil {
		return unknown, err
	}
	return checkIdentity(ctx, settings, program, home, &env)
}
