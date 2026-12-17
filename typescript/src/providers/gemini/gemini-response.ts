/**
 * 规范 Gemini 事件边界，校验并合并同一次请求内的工具参数分片
 * 创建日期：2026-12-17
 * 修改日期：2026-12-17
 */

import { isRecord } from "../../core/json.js";
import { isBlankToolField } from "../../core/model-support.js";

import type { JsonRecord } from "../../core/json.js";

function requireValid(condition: unknown): asserts condition {
	if (!condition) {
		throw new Error("Gemini 返回了无法安全关联的工具调用或参数");
	}
}

export function validateNumbers(value: unknown): void {
	if (typeof value === "number") {
		requireValid(Number.isFinite(value) && (!Number.isInteger(value) || Number.isSafeInteger(value)));
	} else if (isRecord(value) || Array.isArray(value)) {
		for (const child of Object.values(value)) {
			validateNumbers(child);
		}
	}
}

function normalizeFields(fields: JsonRecord, ...names: string[]): void {
	for (const key of Object.keys(fields)) {
		if (names.includes(key)) {
			continue;
		}

		for (const name of names) {
			if (key.replaceAll("_", "").toLowerCase() !== name.toLowerCase()) {
				continue;
			}

			const alias = name.replace(/[A-Z]/g, (letter) => "_" + letter.toLowerCase());
			requireValid(key === alias && (fields[key] == null || fields[name] == null));
			if (fields[key] != null || fields[name] == null) {
				fields[name] = fields[key];
			}

			delete fields[key];
			break;
		}
	}
}

function normalizeMetadata(fields: JsonRecord, ...names: string[]): void {
	normalizeFields(fields, ...names);
	for (const name of names) {
		const value = fields[name];
		if (value == null) {
			delete fields[name];
			continue;
		}

		switch (name) {
			case "candidates":
				break;

			case "index":
			case "tokenCount":
			case "startIndex":
			case "endIndex":
			case "promptTokenCount":
			case "candidatesTokenCount":
			case "totalTokenCount":
			case "cachedContentTokenCount":
			case "thoughtsTokenCount":
			case "toolUsePromptTokenCount":
				requireValid(typeof value === "number" && Number.isInteger(value) && value >= 0 && value <= 2147483647);
				break;

			case "avgLogprobs":
			case "probabilityScore":
			case "severityScore":
			case "fps":
				requireValid(typeof value === "number" && Math.abs(value) <= 3.4028234663852886e38);
				break;

			case "willContinue":
			case "blocked":
				requireValid(typeof value === "boolean");
				break;

			case "response":
			case "content":
			case "partMetadata":
				requireValid(isRecord(value));
				break;

			case "usageMetadata":
				requireValid(isRecord(value));
				normalizeMetadata(value, "promptTokenCount", "candidatesTokenCount", "totalTokenCount", "cachedContentTokenCount", "thoughtsTokenCount", "toolUsePromptTokenCount", "trafficType", "promptTokensDetails", "cacheTokensDetails", "candidatesTokensDetails", "toolUsePromptTokensDetails");
				break;

			case "groundingMetadata":
				requireValid(isRecord(value));
				normalizeMetadata(value, "groundingChunks", "groundingSupports", "sourceFlaggingUris");
				break;

			case "promptFeedback":
				requireValid(isRecord(value));
				normalizeMetadata(value, "blockReason", "blockReasonMessage", "safetyRatings");
				break;

			case "citationMetadata":
				requireValid(isRecord(value));
				normalizeMetadata(value, "citationSources");
				break;

			case "videoMetadata":
				requireValid(isRecord(value));
				normalizeMetadata(value, "startOffset", "endOffset", "fps");
				break;

			case "mediaResolution":
				requireValid(isRecord(value));
				normalizeMetadata(value, "level");
				break;

			case "promptTokensDetails":
			case "cacheTokensDetails":
			case "candidatesTokensDetails":
			case "toolUsePromptTokensDetails":
			case "groundingChunks":
			case "groundingSupports":
			case "sourceFlaggingUris":
			case "parts":
			case "citationSources":
			case "safetyRatings":
				requireValid(Array.isArray(value));
				for (const entry of value) {
					requireValid(isRecord(entry));
					if (name.endsWith("TokensDetails")) {
						normalizeMetadata(entry, "modality", "tokenCount");
					} else if (name === "citationSources") {
						normalizeMetadata(entry, "uri", "license", "startIndex", "endIndex");
					} else if (name === "safetyRatings") {
						normalizeMetadata(entry, "category", "probability", "severity", "blocked", "severityScore", "probabilityScore", "overwrittenThreshold");
					}
				}

				break;

			default:
				requireValid(typeof value === "string");
		}
	}
}

function normalizePart(part: JsonRecord): void {
	const contentFields = [
		"functionCall",

		"functionResponse",

		"inlineData",

		"fileData",

		"executableCode",

		"codeExecutionResult",
	];
	normalizeFields(part, "text", "thought", "thoughtSignature", ...contentFields);
	requireValid(part.text == null || typeof part.text === "string");
	requireValid(part.thought == null || typeof part.thought === "boolean");
	let hasContent = part.text != null;
	for (const field of contentFields) {
		if (part[field] != null) {
			requireValid(!hasContent && isRecord(part[field]));
			hasContent = true;
		}
	}

	normalizeMetadata(part, "videoMetadata", "partMetadata", "mediaResolution");
	if (isRecord(part.functionResponse)) {
		normalizeMetadata(part.functionResponse, "willContinue", "scheduling", "response", "parts");
	}

	validateStrings(part.inlineData, "mimeType", "data");
	validateStrings(part.fileData, "mimeType", "fileUri");
	validateStrings(part.functionResponse, "name", "id");
	validateStrings(part.executableCode, "language", "code");
	validateStrings(part.codeExecutionResult, "outcome", "output");
	normalizeBase64(part, "thoughtSignature");
	if (isRecord(part.inlineData)) {
		normalizeBase64(part.inlineData, "data");
	}
}

function validateStrings(fields: unknown, ...names: string[]): void {
	if (isRecord(fields)) {
		normalizeFields(fields, ...names);
		for (const name of names) {
			requireValid(fields[name] == null || typeof fields[name] === "string");
		}
	}
}

function normalizeBase64(fields: JsonRecord, key: string): void {
	if (fields[key] != null) {
		requireValid(typeof fields[key] === "string");
		let signature = fields[key].replace(/[\r\n]/g, "").replaceAll("-", "+").replaceAll("_", "/");
		if (!signature.includes("=")) {
			signature += "=".repeat((4 - signature.length % 4) % 4);
		}

		requireValid(Buffer.from(signature, "base64").toString("base64") === signature);
		if (signature) {
			fields[key] = signature;
		} else {
			delete fields[key];
		}
	}
}

class GeminiResponse {
	private selected?: number;
	private readonly alternatives = new Map<number, GeminiResponse>();
	private readonly ids = new Set<string>();
	private pending?: JsonRecord;
	private continuedPath?: string;
	private signature?: string;

	private appendArgument(args: JsonRecord, fragment: unknown): void {
		requireValid(isRecord(fragment));
		normalizeFields(fragment, "jsonPath", "willContinue", "stringValue", "numberValue", "boolValue", "nullValue");
		requireValid(typeof fragment.jsonPath === "string");
		requireValid(fragment.willContinue == null || typeof fragment.willContinue === "boolean");
		const path = fragment.jsonPath;
		requireValid(/^\$(?:\.[^.\[\]]+)+$/.test(path) && (!this.continuedPath || this.continuedPath === path));
		const keys = path.slice(2).split(".");
		const leaf = keys.pop()!;
		let target = args;
		for (const key of keys) {
			if (!Object.hasOwn(target, key)) {
				target[key] = Object.create(null);
			}

			const nested = target[key];
			requireValid(isRecord(nested));
			target = nested;
		}

		let value: unknown;
		for (const key of ["stringValue", "numberValue", "boolValue", "nullValue"]) {
			if (Object.hasOwn(fragment, key)) {
				requireValid(value === undefined);
				value = key === "nullValue" ? null : fragment[key];
				requireValid((key === "nullValue" && (fragment[key] === null || fragment[key] === "NULL_VALUE"))
					|| (key === "stringValue" && typeof value === "string")
					|| (key === "boolValue" && typeof value === "boolean")
					|| (key === "numberValue" && typeof value === "number"));
			}
		}

		requireValid(value !== undefined && (!fragment.willContinue || typeof value === "string"));
		if (this.continuedPath) {
			requireValid(typeof value === "string");
			value = String(target[leaf]) + value;
		} else {
			requireValid(!Object.hasOwn(target, leaf));
		}

		target[leaf] = value;
		this.continuedPath = fragment.willContinue ? path : undefined;
	}

	private completePart(part: JsonRecord): boolean {
		normalizePart(part);
		const call = part.functionCall;
		if (call == null) {
			return true;
		}

		requireValid(isRecord(call) && !part.thought);
		normalizeFields(call, "id", "name", "args", "partialArgs", "willContinue");
		requireValid(call.willContinue == null || typeof call.willContinue === "boolean");
		if (this.pending || call.partialArgs != null || call.willContinue) {
			requireValid(Array.isArray(call.partialArgs) && (call.args == null || (isRecord(call.args) && !Object.keys(call.args).length)));
			const merged = this.pending ?? {
				name: call.name,
				id: call.id,
				args: Object.create(null),
			};
			for (const field of ["name", "id"] as const) {
				const value = call[field];
				requireValid(value == null || typeof value === "string" && (value === "" || value === merged[field]));
			}

			if (part.thoughtSignature) {
				requireValid(typeof part.thoughtSignature === "string" && (!this.signature || this.signature === part.thoughtSignature));
				this.signature = part.thoughtSignature;
			}

			for (const fragment of call.partialArgs) {
				this.appendArgument(merged.args as JsonRecord, fragment);
			}

			if (call.willContinue) {
				this.pending = merged;
				return false;
			}

			requireValid(!this.continuedPath);
			if (this.signature) {
				part.thoughtSignature = this.signature;
				this.signature = undefined;
			}

			this.pending = undefined;
			part.functionCall = merged;
		}

		const complete = part.functionCall as JsonRecord;
		requireValid(typeof complete.name === "string" && !isBlankToolField(complete.name));
		if (complete.id != null && complete.id !== "") {
			requireValid(typeof complete.id === "string" && !isBlankToolField(complete.id) && !this.ids.has(complete.id));
			this.ids.add(complete.id);
		}

		requireValid(complete.args == null || isRecord(complete.args));
		validateNumbers(complete.args);
		return true;
	}

	normalize(payload: string, streaming: boolean): string {
		const root: unknown = JSON.parse(payload);
		requireValid(isRecord(root));
		normalizeMetadata(root, "candidates", "responseId", "modelVersion", "usageMetadata", "promptFeedback");
		const candidates = root.candidates ?? [];
		requireValid(Array.isArray(candidates));
		let selectedPosition = -1;
		const seen = new Set<number>();
		for (const [position, candidate] of candidates.entries()) {
			requireValid(isRecord(candidate));
			normalizeMetadata(candidate, "index", "content", "finishReason", "finishMessage", "tokenCount", "safetyRatings", "citationMetadata", "groundingMetadata", "avgLogprobs");
			const index = candidate.index ?? position;
			requireValid(typeof index === "number" && !seen.has(index));
			seen.add(index);
			this.selected ??= index;
			let parser: GeminiResponse;
			if (index === this.selected) {
				selectedPosition = position;
				parser = this;
			} else {
				parser = this.alternatives.get(index) ?? new GeminiResponse();
				this.alternatives.set(index, parser);
			}

			parser.normalizeCandidate(candidate, streaming);
		}

		if (selectedPosition > 0) {
			[candidates[0], candidates[selectedPosition]] = [candidates[selectedPosition], candidates[0]];
		} else if (selectedPosition < 0 && candidates.length) {
			root.candidates = [];
		}

		return JSON.stringify(root);
	}

	private normalizeCandidate(candidate: JsonRecord, streaming: boolean): void {
		if (isRecord(candidate.content)) {
			normalizeFields(candidate.content, "role", "parts");
			validateStrings(candidate.content, "role");
		}

		requireValid(candidate.content == null || (isRecord(candidate.content) && (candidate.content.parts == null || Array.isArray(candidate.content.parts))));
		if (isRecord(candidate.content) && Array.isArray(candidate.content.parts)) {
			const parts: JsonRecord[] = [];
			for (const part of candidate.content.parts) {
				if (part == null) {
					continue;
				}

				requireValid(isRecord(part));
				if (this.completePart(part)) {
					parts.push(part);
				}
			}

			candidate.content.parts = parts;
		}

		requireValid(!this.pending || (streaming && candidate.finishReason == null));
	}

	stream(body: ReadableStream<Uint8Array>): ReadableStream<Uint8Array> {
		const decoder = new TextDecoder();
		const encoder = new TextEncoder();
		let buffer = "";
		const lines: string[] = [];
		const consume = (line: string, controller: TransformStreamDefaultController<Uint8Array>): void => {
			if (line.startsWith("data:")) {
				lines.push(line.slice(5).replace(/^ /, ""));
			} else if (!line) {
				const payload = lines.join("\n").trim();
				lines.length = 0;
				if (payload) {
					const normalized = this.normalize(payload, true);
					controller.enqueue(encoder.encode("data: " + normalized + "\n\n"));
				}
			}
		};

		return body.pipeThrough(new TransformStream<Uint8Array, Uint8Array>({
			transform(chunk, controller) {
				buffer += decoder.decode(chunk, {
					stream: true,
				});
				let offset = 0;
				for (let index = 0; index < buffer.length; index++) {
					const current = buffer[index];
					if (current !== "\n" && current !== "\r") {
						continue;
					}

					if (current === "\r" && index === buffer.length - 1) {
						break;
					}

					consume(buffer.slice(offset, index), controller);
					if (current === "\r" && buffer[index + 1] === "\n") {
						index++;
					}

					offset = index + 1;
				}

				buffer = buffer.slice(offset);
			},
			flush: (controller) => {
				consume((buffer + decoder.decode()).replace(/\r$/, ""), controller);
				consume("", controller);
				requireValid(!this.pending);
			},
		}));
	}
}

export const fetchGemini: typeof fetch = async (input, init) => {
	const response = await fetch(input, init);
	if (!response.ok || !response.body) {
		return response;
	}

	const url = new URL(input instanceof Request ? input.url : input);
	const headers = new Headers(response.headers);
	headers.delete("content-length");
	headers.delete("content-encoding");
	const options = {
		status: response.status,
		statusText: response.statusText,
		headers,
	};
	const parser = new GeminiResponse();
	if (url.pathname.endsWith(":streamGenerateContent") && headers.get("content-type")?.toLowerCase().includes("text/event-stream")) {
		return new Response(parser.stream(response.body), options);
	}

	// 在读取响应体时才校验，避免校验失败被 SDK 当作请求失败重试并重复计费
	if (url.pathname.endsWith(":generateContent")) {
		const body = new ReadableStream<string>({
			start: async (controller) => {
				try {
					controller.enqueue(parser.normalize(await response.text(), false));
					controller.close();
				} catch (error) {
					controller.error(error);
				}
			},
		});

		return new Response(body.pipeThrough(new TextEncoderStream()), options);
	}

	return response;
};
