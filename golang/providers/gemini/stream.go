// 规范 Gemini 事件边界，在 SDK 解码前校验调用标识与数值精度
// 创建日期：2026-12-17
// 修改日期：2026-12-17

package gemini

import (
	"bufio"
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"math"
	"net/http"
	"strings"

	"github.com/CharlesHYF/common-llm/golang/core"
)

var errInvalidCall = errors.New("Gemini 返回了无法安全关联的工具调用或参数")

// SDK 将缺省用量和显式零都解码为零，按请求保存最后一帧实际提供的字段。
type usageKey struct{}

type usageFields struct {
	counts map[string]any
}

type streamTransport struct {
	http.RoundTripper
}

func (transport streamTransport) RoundTrip(request *http.Request) (*http.Response, error) {
	response, err := transport.RoundTripper.RoundTrip(request)
	if err != nil {
		return nil, err
	}

	if response.StatusCode < 200 || response.StatusCode >= 300 {
		return response, nil
	}

	mediaType, _, _ := strings.Cut(response.Header.Get("Content-Type"), ";")
	isStream := strings.HasSuffix(request.URL.Path, ":streamGenerateContent") && strings.EqualFold(strings.TrimSpace(mediaType), "text/event-stream")
	if !isStream && !strings.HasSuffix(request.URL.Path, ":generateContent") {
		return response, nil
	}

	usage, _ := request.Context().Value(usageKey{}).(*usageFields)
	response.Body = &streamBody{
		Closer:   response.Body,
		reader:   bufio.NewReader(response.Body),
		isStream: isStream,
		parser:   responseParser{ids: make(map[string]bool), usage: usage},
	}
	response.Header.Del("Content-Length")
	response.ContentLength = -1
	return response, nil
}

type streamBody struct {
	io.Closer
	reader   *bufio.Reader
	pending  []byte
	skipLF   bool
	isStream bool
	isDone   bool
	parser   responseParser
}

func (body *streamBody) Read(buffer []byte) (int, error) {
	if len(buffer) == 0 {
		return 0, nil
	}

	for len(body.pending) == 0 {
		if body.isDone {
			if body.parser.pending != nil {
				return 0, errInvalidCall
			}

			return 0, io.EOF
		}

		var payload []byte
		var err error
		if body.isStream {
			payload, err = body.readEvent()
		} else {
			body.isDone = true
			payload, err = io.ReadAll(body.reader)
		}

		if err != nil {
			return 0, err
		}

		if len(payload) == 0 {
			continue
		}

		normalized, err := body.parser.normalize(payload, body.isStream)
		if err != nil {
			return 0, err
		}

		if body.isStream {
			body.pending = append([]byte("data: "), normalized...)
			body.pending = append(body.pending, '\n', '\n')
		} else {
			body.pending = normalized
		}
	}

	count := copy(buffer, body.pending)
	body.pending = body.pending[count:]
	return count, nil
}

// 读取 CR、LF 或 CRLF 结尾的行，单独的 CR 不等待下一个事件到达。
func (body *streamBody) readLine() (string, error) {
	var line strings.Builder
	for {
		current, err := body.reader.ReadByte()
		if err != nil {
			return line.String(), err
		}

		if body.skipLF {
			body.skipLF = false
			if current == '\n' {
				continue
			}
		}

		if current == '\r' || current == '\n' {
			body.skipLF = current == '\r'
			return line.String(), nil
		}

		line.WriteByte(current)
	}
}

func (body *streamBody) readEvent() ([]byte, error) {
	var lines []string
	for {
		line, err := body.readLine()
		if err != nil && err != io.EOF {
			return nil, err
		}

		line = strings.TrimPrefix(line, "\ufeff")
		if payload, found := strings.CutPrefix(line, "data:"); found {
			lines = append(lines, strings.TrimPrefix(payload, " "))
		}

		if err == io.EOF {
			body.isDone = true
		}

		if line == "" || body.isDone {
			break
		}
	}

	return bytes.TrimSpace([]byte(strings.Join(lines, "\n"))), nil
}

type responseParser struct {
	usage         *usageFields
	selected      *int
	alternatives  map[int]*responseParser
	ids           map[string]bool
	pending       map[string]any
	signature     string
	continuedPath string
}

func (parser *responseParser) normalize(payload []byte, isStream bool) ([]byte, error) {
	var root map[string]any
	decoder := json.NewDecoder(bytes.NewReader(payload))
	decoder.UseNumber()
	// 由 SDK 识别传输中断造成的 JSON 截断，保留可重试错误。
	if !json.Valid(payload) {
		return payload, nil
	}

	if err := decoder.Decode(&root); err != nil || root == nil {
		return nil, errInvalidCall
	}

	if !normalizeMetadata(root, "candidates", "responseId", "modelVersion", "usageMetadata", "promptFeedback") {
		return nil, errInvalidCall
	}

	if counts, ok := root["usageMetadata"].(map[string]any); ok && parser.usage != nil {
		parser.usage.counts = counts
	}

	candidates, valid := root["candidates"].([]any)
	if root["candidates"] != nil && !valid {
		return nil, errInvalidCall
	}

	// 首帧选定候选后按编号恢复状态，防止候选换序时合并其他调用的参数。
	selectedPosition := -1
	seen := make(map[int]bool)
	for position, raw := range candidates {
		candidate, valid := raw.(map[string]any)
		if !valid || !normalizeMetadata(candidate, "index", "content", "finishReason", "finishMessage", "tokenCount", "safetyRatings", "citationMetadata", "groundingMetadata", "avgLogprobs") {
			return nil, errInvalidCall
		}

		index := position
		if value, exists := candidate["index"].(int); exists {
			index = value
		}

		if seen[index] {
			return nil, errInvalidCall
		}

		seen[index] = true
		if parser.selected == nil {
			parser.selected = &index
		}

		current := parser
		if index == *parser.selected {
			selectedPosition = position
		} else {
			if parser.alternatives == nil {
				parser.alternatives = make(map[int]*responseParser)
			}

			current = parser.alternatives[index]
			if current == nil {
				current = &responseParser{ids: make(map[string]bool)}
				parser.alternatives[index] = current
			}
		}

		if err := current.normalizeCandidate(candidate, isStream); err != nil {
			return nil, err
		}
	}

	if selectedPosition > 0 {
		candidates[0], candidates[selectedPosition] = candidates[selectedPosition], candidates[0]
	} else if selectedPosition < 0 && len(candidates) != 0 {
		root["candidates"] = []any{}
	}

	return json.Marshal(root)
}

func (parser *responseParser) normalizeCandidate(candidate map[string]any, isStream bool) error {
	content, isObject := candidate["content"].(map[string]any)
	if !normalizeFields(content, "role", "parts") || !validateStrings(content, "role") {
		return errInvalidCall
	}

	parts, isArray := content["parts"].([]any)
	if (candidate["content"] != nil && !isObject) || (content["parts"] != nil && !isArray) {
		return errInvalidCall
	}

	complete := parts[:0]
	for _, raw := range parts {
		if raw == nil {
			continue
		}

		part, valid := raw.(map[string]any)
		if !valid {
			return errInvalidCall
		}

		hasContent, err := normalizePart(part)
		if err != nil {
			return errInvalidCall
		}

		if part["functionCall"] != nil {
			if err := parser.completePart(part); err != nil {
				return err
			}

			if parser.pending != nil {
				continue
			}
		}

		if hasContent {
			complete = append(complete, part)
		}
	}

	if parser.pending != nil && (!isStream || candidate["finishReason"] != nil) {
		return errInvalidCall
	}

	if isArray {
		content["parts"] = complete
	}

	return nil
}

// 仅转换协议字段，参数对象中的用户键保持原文。
func normalizeFields(fields map[string]any, names ...string) bool {
	for key, value := range fields {
		for _, name := range names {
			if key == name {
				break
			}

			if strings.EqualFold(key, name) {
				return false
			}

			if strings.Contains(key, "_") && strings.EqualFold(strings.ReplaceAll(key, "_", ""), name) {
				var alias strings.Builder
				for _, character := range name {
					if character >= 'A' && character <= 'Z' {
						alias.WriteByte('_')
						character += 'a' - 'A'
					}

					alias.WriteRune(character)
				}

				if key != alias.String() || (value != nil && fields[name] != nil) {
					return false
				}

				if value != nil || fields[name] == nil {
					fields[name] = value
				}

				delete(fields, key)
				break
			}
		}
	}

	return true
}

func validateStrings(value any, names ...string) bool {
	fields, _ := value.(map[string]any)
	if !normalizeFields(fields, names...) {
		return false
	}

	for _, name := range names {
		if _, valid := fields[name].(string); fields[name] != nil && !valid {
			return false
		}
	}

	return true
}

// 在 SDK 转换前校验已知字段，保留工具参数和扩展对象中的用户键。
func normalizeMetadata(fields map[string]any, names ...string) bool {
	if !normalizeFields(fields, names...) {
		return false
	}

	for _, name := range names {
		value := fields[name]
		if value == nil {
			delete(fields, name)
			continue
		}

		switch name {
		case "candidates":
			continue
		case "index", "tokenCount", "startIndex", "endIndex", "promptTokenCount", "candidatesTokenCount", "totalTokenCount", "cachedContentTokenCount", "thoughtsTokenCount", "toolUsePromptTokenCount":
			number, valid := value.(json.Number)
			if !valid {
				return false
			}
			parsed, err := number.Float64()
			if err != nil || parsed < 0 || parsed > math.MaxInt32 || math.Trunc(parsed) != parsed {
				return false
			}
			fields[name] = int(parsed)
		case "avgLogprobs", "probabilityScore", "severityScore", "fps":
			number, valid := value.(json.Number)
			if !valid {
				return false
			}

			parsed, err := number.Float64()
			if err != nil || math.Abs(parsed) > math.MaxFloat32 {
				return false
			}

		case "willContinue", "blocked":
			if _, ok := value.(bool); !ok {
				return false
			}
		case "content", "citationMetadata", "groundingMetadata", "promptFeedback", "usageMetadata", "response", "videoMetadata", "partMetadata", "mediaResolution":
			child, ok := value.(map[string]any)
			if !ok {
				return false
			}
			switch name {
			case "usageMetadata":
				if !normalizeMetadata(child, "promptTokenCount", "candidatesTokenCount", "totalTokenCount", "cachedContentTokenCount", "thoughtsTokenCount", "toolUsePromptTokenCount", "trafficType", "promptTokensDetails", "cacheTokensDetails", "candidatesTokensDetails", "toolUsePromptTokensDetails") {
					return false
				}
			case "groundingMetadata":
				if !normalizeMetadata(child, "groundingChunks", "groundingSupports", "sourceFlaggingUris") {
					return false
				}

			case "promptFeedback":
				if !normalizeMetadata(child, "blockReason", "blockReasonMessage", "safetyRatings") {
					return false
				}
			case "citationMetadata":
				if !normalizeMetadata(child, "citationSources") {
					return false
				}
			case "videoMetadata":
				if !normalizeMetadata(child, "startOffset", "endOffset", "fps") {
					return false
				}
			case "mediaResolution":
				if !normalizeMetadata(child, "level") {
					return false
				}
			}
		case "safetyRatings", "citationSources", "parts", "groundingChunks", "groundingSupports", "sourceFlaggingUris", "promptTokensDetails", "cacheTokensDetails", "candidatesTokensDetails", "toolUsePromptTokensDetails":
			entries, ok := value.([]any)
			if !ok {
				return false
			}
			for _, entry := range entries {
				child, ok := entry.(map[string]any)
				if !ok {
					return false
				}
				if strings.HasSuffix(name, "TokensDetails") && !normalizeMetadata(child, "modality", "tokenCount") {
					return false
				}

				if name == "citationSources" && !normalizeMetadata(child, "uri", "license", "startIndex", "endIndex") {
					return false
				}
				if name == "safetyRatings" && !normalizeMetadata(child, "category", "probability", "severity", "blocked", "severityScore", "probabilityScore", "overwrittenThreshold") {
					return false
				}
			}
		default:
			if _, ok := value.(string); !ok {
				return false
			}
		}
	}
	return true
}

func normalizeBase64(fields map[string]any, key string) bool {
	signature, valid := fields[key].(string)
	if !valid {
		return false
	}

	normalized := strings.NewReplacer("-", "+", "_", "/", "\r", "", "\n", "").Replace(signature)
	if !strings.Contains(normalized, "=") {
		normalized += strings.Repeat("=", (4-len(normalized)%4)%4)
	}

	decoded, err := base64.StdEncoding.Strict().DecodeString(normalized)
	if err != nil {
		return false
	}

	if len(decoded) == 0 {
		delete(fields, key)
	} else {
		fields[key] = base64.StdEncoding.EncodeToString(decoded)
	}

	return true
}

func normalizePart(part map[string]any) (bool, error) {
	if !normalizeFields(part, "text", "thought", "thoughtSignature", "functionCall", "functionResponse", "inlineData", "fileData", "executableCode", "codeExecutionResult") {
		return false, errInvalidCall
	}

	for key, value := range part {
		if value == nil {
			delete(part, key)
		}
	}

	if _, valid := part["text"].(string); part["text"] != nil && !valid {
		return false, errInvalidCall
	}

	if _, valid := part["thought"].(bool); part["thought"] != nil && !valid {
		return false, errInvalidCall
	}

	response, _ := part["functionResponse"].(map[string]any)
	if !normalizeMetadata(part, "videoMetadata", "partMetadata", "mediaResolution") || !normalizeMetadata(response, "willContinue", "scheduling", "response", "parts") || !validateStrings(part["inlineData"], "mimeType", "data") ||
		!validateStrings(part["fileData"], "mimeType", "fileUri") ||
		!validateStrings(part["functionResponse"], "name", "id") ||
		!validateStrings(part["executableCode"], "language", "code") ||
		!validateStrings(part["codeExecutionResult"], "outcome", "output") {
		return false, errInvalidCall
	}

	if inline, valid := part["inlineData"].(map[string]any); valid && inline["data"] != nil {
		if !normalizeBase64(inline, "data") {
			return false, errInvalidCall
		}
	}

	if part["thoughtSignature"] != nil && !normalizeBase64(part, "thoughtSignature") {
		return false, errInvalidCall
	}

	hasContent := part["text"] != nil
	for _, key := range []string{"functionCall", "functionResponse", "inlineData", "fileData", "executableCode", "codeExecutionResult"} {
		if part[key] == nil {
			continue
		}

		if _, valid := part[key].(map[string]any); !valid || hasContent {
			return false, errInvalidCall
		}

		hasContent = true
	}

	return hasContent || part["thought"] == true || part["thoughtSignature"] != nil, nil
}

func (parser *responseParser) completePart(part map[string]any) error {
	call, ok := part["functionCall"].(map[string]any)
	if !ok || part["thought"] == true || !normalizeFields(call, "id", "name", "args", "partialArgs", "willContinue") {
		return errInvalidCall
	}

	if _, valid := call["willContinue"].(bool); call["willContinue"] != nil && !valid {
		return errInvalidCall
	}

	if parser.pending != nil || call["partialArgs"] != nil || call["willContinue"] == true {
		fragments, valid := call["partialArgs"].([]any)
		args, isObject := call["args"].(map[string]any)
		if !valid || (call["args"] != nil && (!isObject || len(args) != 0)) {
			return errInvalidCall
		}

		if parser.pending == nil {
			parser.pending = map[string]any{
				"name": call["name"],
				"id":   call["id"],
				"args": map[string]any{},
			}
		}

		for _, field := range []string{"name", "id"} {
			if value := call[field]; value != nil && value != "" {
				if text, valid := value.(string); !valid || text != parser.pending[field] {
					return errInvalidCall
				}
			}
		}

		if signature, ok := part["thoughtSignature"].(string); ok && signature != "" {
			if parser.signature != "" && parser.signature != signature {
				return errInvalidCall
			}

			parser.signature = signature
		}

		for _, raw := range fragments {
			fragment, _ := raw.(map[string]any)
			if !normalizeFields(fragment, "jsonPath", "willContinue", "stringValue", "numberValue", "boolValue", "nullValue") {
				return errInvalidCall
			}

			if err := parser.appendArgument(parser.pending["args"].(map[string]any), fragment); err != nil {
				return err
			}
		}

		if call["willContinue"] == true {
			return nil
		}

		if parser.continuedPath != "" {
			return errInvalidCall
		}

		if parser.signature != "" {
			part["thoughtSignature"] = parser.signature
			parser.signature = ""
		}

		call = parser.pending
		parser.pending = nil
		part["functionCall"] = call
	}

	name, _ := call["name"].(string)
	if core.IsBlankToolField(name) {
		return errInvalidCall
	}

	if call["id"] != nil && call["id"] != "" {
		id, _ := call["id"].(string)
		if core.IsBlankToolField(id) || parser.ids[id] {
			return errInvalidCall
		}

		parser.ids[id] = true
	}

	if _, valid := call["args"].(map[string]any); call["args"] != nil && !valid {
		return errInvalidCall
	}

	return validateNumbers(call["args"])
}

func (parser *responseParser) appendArgument(target map[string]any, fragment map[string]any) error {
	if _, valid := fragment["willContinue"].(bool); fragment["willContinue"] != nil && !valid {
		return errInvalidCall
	}

	path, _ := fragment["jsonPath"].(string)
	if !strings.HasPrefix(path, "$.") || strings.ContainsAny(path, "[]") || (parser.continuedPath != "" && parser.continuedPath != path) {
		return errInvalidCall
	}

	keys := strings.Split(path[2:], ".")
	for _, key := range keys[:len(keys)-1] {
		if key == "" {
			return errInvalidCall
		}

		if _, exists := target[key]; !exists {
			target[key] = map[string]any{}
		}

		target, _ = target[key].(map[string]any)
		if target == nil {
			return errInvalidCall
		}
	}

	leaf := keys[len(keys)-1]
	var value any
	hasValue := false
	for _, field := range []string{"stringValue", "numberValue", "boolValue", "nullValue"} {
		raw, exists := fragment[field]
		if !exists {
			continue
		}

		if hasValue {
			return errInvalidCall
		}

		switch field {
		case "stringValue":
			value, hasValue = raw.(string)
		case "numberValue":
			value, hasValue = raw.(json.Number)
		case "boolValue":
			value, hasValue = raw.(bool)
		case "nullValue":
			hasValue = raw == nil || raw == "NULL_VALUE"
		}

		if !hasValue {
			return errInvalidCall
		}
	}

	text, isString := value.(string)
	if leaf == "" || !hasValue || ((parser.continuedPath != "" || fragment["willContinue"] == true) && !isString) {
		return errInvalidCall
	}

	if parser.continuedPath != "" {
		value = target[leaf].(string) + text
	} else if _, exists := target[leaf]; exists {
		return errInvalidCall
	}

	target[leaf] = value
	parser.continuedPath = ""
	if fragment["willContinue"] == true {
		parser.continuedPath = path
	}

	return nil
}

func validateNumbers(value any) error {
	switch typed := value.(type) {
	case float64:
		if math.Abs(typed) > 9007199254740991 {
			return errInvalidCall
		}
	case json.Number:
		number, err := typed.Float64()
		if err != nil || math.Abs(number) > 9007199254740991 {
			return errInvalidCall
		}
	case []any:
		for _, child := range typed {
			if err := validateNumbers(child); err != nil {
				return err
			}
		}
	case map[string]any:
		for _, child := range typed {
			if err := validateNumbers(child); err != nil {
				return err
			}
		}
	}

	return nil
}
