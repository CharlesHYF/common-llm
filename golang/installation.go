// 只读查找本机 Claude Code 和 Codex 的启动程序与安装版本
// 创建日期：2026-12-31
// 修改日期：2026-12-31

package commonllm

import (
	"encoding/json"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"runtime"
	"sort"
	"strconv"
	"strings"
)

type CliInstallation struct {
	Agent      string `json:"agent"`
	Executable string `json:"executable"`
	Source     string `json:"source"`
	Version    string `json:"version,omitempty"`
}

var installationVersion = regexp.MustCompile(`^v?(\d{1,9})\.(\d{1,9})\.(\d{1,9})(?:[-+][\w.-]+)?$`)

func readInstallationFile(path string) string {
	info, err := os.Stat(path)
	if err != nil || !info.Mode().IsRegular() || info.Size() > 65536 {
		return ""
	}
	file, err := os.Open(path)
	if err != nil {
		return ""
	}
	defer file.Close()
	content, err := io.ReadAll(io.LimitReader(file, 65537))
	if err != nil || len(content) > 65536 {
		return ""
	}
	return strings.TrimSpace(string(content))
}

func listVersions(root, preferred string) []string {
	directory, err := os.Open(root)
	if err != nil {
		return nil
	}
	defer directory.Close()
	entries, _ := directory.Readdirnames(1024)
	var names []string
	scores := make(map[string][4]int)
	for _, name := range entries {
		match := installationVersion.FindStringSubmatch(name)
		if match == nil {
			continue
		}
		var score [4]int
		if preferred != "" && strings.HasPrefix(strings.TrimPrefix(name, "v")+".", strings.TrimPrefix(preferred, "v")+".") {
			score[0] = 1
		}
		for i := 1; i <= 3; i++ {
			score[i], _ = strconv.Atoi(match[i])
		}
		scores[name] = score
		names = append(names, name)
	}
	sort.Slice(names, func(i, j int) bool {
		left, right := scores[names[i]], scores[names[j]]
		for index := range left {
			if left[index] != right[index] {
				return left[index] > right[index]
			}
		}
		return names[i] > names[j]
	})
	return names
}

func getProgram(path string) string {
	if !filepath.IsAbs(path) {
		return ""
	}
	real, err := filepath.EvalSymlinks(path)
	if err != nil || runtime.GOOS == "windows" && !strings.EqualFold(filepath.Ext(real), ".exe") {
		return ""
	}
	info, err := os.Stat(real)
	if err != nil || !info.Mode().IsRegular() {
		return ""
	}
	if _, err := exec.LookPath(real); err != nil {
		return ""
	}
	return real
}

func inspectInstallation(agent, path, source string) *CliInstallation {
	executable := getProgram(path)
	if executable == "" {
		return nil
	}
	result := &CliInstallation{Agent: agent, Executable: executable, Source: source}
	directory := filepath.Dir(executable)
	root := filepath.Dir(directory)
	if agent == "claude_code" && filepath.Base(root) == "claude" && filepath.Base(directory) == "versions" && installationVersion.MatchString(filepath.Base(executable)) {
		result.Version = filepath.Base(executable)
	}
	if agent != "codex" || filepath.Base(executable) != "codex.js" {
		return result
	}
	var manifest struct {
		Name    string
		Version string
	}
	if json.Unmarshal([]byte(readInstallationFile(filepath.Join(root, "package.json"))), &manifest) != nil || manifest.Name != "@openai/codex" || !installationVersion.MatchString(manifest.Version) {
		return nil
	}
	target := map[string]string{"darwin": "apple-darwin", "linux": "unknown-linux-musl", "windows": "pc-windows-msvc"}[runtime.GOOS]
	arch := map[string]string{"amd64": "x64", "arm64": "arm64"}[runtime.GOARCH]
	if target == "" || arch == "" {
		return nil
	}
	triple := map[string]string{"x64": "x86_64", "arm64": "aarch64"}[arch] + "-" + target
	module := "codex-" + runtime.GOOS + "-" + arch
	for _, base := range []string{filepath.Join(root, "node_modules/@openai", module), filepath.Join(filepath.Dir(root), module), root} {
		for _, folder := range []string{"bin", "codex"} {
			binary := getProgram(filepath.Join(base, "vendor", triple, folder, "codex"))
			if binary != "" {
				result.Executable = binary
				result.Version = manifest.Version
				return result
			}
		}
	}
	return nil
}

// DiscoverCLI 查找有效的安装，指定路径不允许改选程序
func DiscoverCLI(agent string, executablePath ...string) *CliInstallation {
	if agent != "claude_code" && agent != "codex" || len(executablePath) > 1 {
		return nil
	}
	if len(executablePath) == 1 {
		return inspectInstallation(agent, executablePath[0], "explicit")
	}
	name := "claude"
	if agent == "codex" {
		name = "codex"
	}
	if runtime.GOOS == "windows" {
		name += ".exe"
	}
	for _, dir := range filepath.SplitList(os.Getenv("PATH")) {
		if filepath.IsAbs(dir) {
			if result := inspectInstallation(agent, filepath.Join(dir, name), "path"); result != nil {
				return result
			}
		}
	}
	home, _ := os.UserHomeDir()
	nvm := os.Getenv("NVM_DIR")
	if nvm == "" {
		nvm = filepath.Join(home, ".nvm")
	}
	root := filepath.Join(nvm, "versions/node")
	var managers []string
	for _, version := range listVersions(root, readInstallationFile(filepath.Join(nvm, "alias/default"))) {
		managers = append(managers, filepath.Join(root, version, "bin"))
	}
	for _, base := range []string{".local/share/fnm", "Library/Application Support/fnm", ".fnm"} {
		root = filepath.Join(home, base, "node-versions")
		for _, version := range listVersions(root, "") {
			managers = append(managers, filepath.Join(root, version, "installation/bin"))
		}
	}
	for _, dir := range []string{".volta/bin", ".asdf/shims", ".local/share/mise/shims"} {
		managers = append(managers, filepath.Join(home, dir))
	}
	var users, system, desktop []string
	for _, dir := range []string{".local/bin", "bin", ".npm-global/bin", ".npm/bin", "Library/pnpm", ".local/share/pnpm", ".yarn/bin", ".bun/bin"} {
		users = append(users, filepath.Join(home, dir))
	}
	if runtime.GOOS == "windows" {
		for _, dir := range []string{"AppData/Local/Programs/OpenAI/Codex/bin", "AppData/Local/Microsoft/WindowsApps", "AppData/Roaming/npm", "scoop/shims", "AppData/Local/pnpm"} {
			users = append(users, filepath.Join(home, dir))
		}
		for _, app := range []string{"Codex", "ChatGPT"} {
			desktop = append(desktop, filepath.Join(home, "AppData/Local/Programs", app, "resources/codex-cli/bin"))
		}
	} else {
		if runtime.GOOS == "darwin" {
			system = append(system, "/opt/homebrew/bin")
			if agent == "codex" {
				for _, suffix := range []string{"codex-cli/bin", ""} {
					for _, dir := range []string{filepath.Join(home, "Applications"), "/Applications"} {
						for _, app := range []string{"ChatGPT.app", "Codex.app"} {
							desktop = append(desktop, filepath.Join(dir, app, "Contents/Resources", suffix))
						}
					}
				}
			}
		}
		system = append(system, "/usr/local/bin", "/usr/bin", "/bin")
		if runtime.GOOS == "linux" {
			system = append(system, "/home/linuxbrew/.linuxbrew/bin", "/snap/bin")
		}
	}
	for _, group := range []struct {
		source string
		dirs   []string
	}{{"version_manager", managers}, {"user", users}, {"system", system}, {"desktop", desktop}} {
		for _, dir := range group.dirs {
			if result := inspectInstallation(agent, filepath.Join(dir, name), group.source); result != nil {
				return result
			}
		}
	}
	return nil
}
