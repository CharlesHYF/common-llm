package io.github.charleshyf.commonllm.core;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 消息中的单个内容片段
 * 创建日期：2026-11-16
 * 修改日期：2026-11-30
 */
public final class ContentPart {

	private final ContentPartType type;
	private final String text;
	private final String url;
	private final String base64;
	private final String mimeType;
	private final String id;
	private final String name;
	private final String arguments;
	private final String toolCallId;
	private final String content;
	private final boolean isError;
	private final String signature;
	private final boolean isRedacted;

	private ContentPart(ContentPartType type, String text, String url, String base64, String mimeType, String id, String name, String arguments, String toolCallId, String content, boolean isError, String signature, boolean isRedacted) {
		this.type = type;
		this.text = text;
		this.url = url;
		this.base64 = base64;
		this.mimeType = mimeType;
		this.id = id;
		this.name = name;
		this.arguments = arguments;
		this.toolCallId = toolCallId;
		this.content = content;
		this.isError = isError;
		this.signature = signature;
		this.isRedacted = isRedacted;
	}

	public static ContentPart text(String text) {
		return new ContentPart(ContentPartType.TEXT, text, null, null, null, null, null, null, null, null, false, null, false);
	}

	public static ContentPart imageUrl(String url) {
		return new ContentPart(ContentPartType.IMAGE, null, url, null, null, null, null, null, null, null, false, null, false);
	}

	public static ContentPart imageBase64(String base64, String mimeType) {
		return new ContentPart(ContentPartType.IMAGE, null, null, base64, mimeType, null, null, null, null, null, false, null, false);
	}

	/**
	 * 组装工具调用片段，arguments 为 JSON 字符串
	 */
	public static ContentPart toolCall(String id, String name, String arguments) {
		return new ContentPart(ContentPartType.TOOL_CALL, null, null, null, null, id, name, arguments, null, null, false, null, false);
	}

	public static ContentPart toolResult(String toolCallId, String content, boolean isError) {
		return new ContentPart(ContentPartType.TOOL_RESULT, null, null, null, null, null, null, null, toolCallId, content, isError, null, false);
	}

	/**
	 * 组装思考片段，id 为厂商条目 ID，signature 为厂商签名或加密内容
	 */
	public static ContentPart reasoning(String id, String text, String signature, boolean isRedacted) {
		return new ContentPart(ContentPartType.REASONING, text, null, null, null, id, null, null, null, null, false, signature, isRedacted);
	}

	public ContentPartType getType() {
		return type;
	}

	public String getText() {
		return text;
	}

	public String getUrl() {
		return url;
	}

	public String getBase64() {
		return base64;
	}

	public String getMimeType() {
		return mimeType;
	}

	public String getId() {
		return id;
	}

	public String getName() {
		return name;
	}

	public String getArguments() {
		return arguments;
	}

	public String getToolCallId() {
		return toolCallId;
	}

	public String getContent() {
		return content;
	}

	public boolean isError() {
		return isError;
	}

	public String getSignature() {
		return signature;
	}

	public boolean isRedacted() {
		return isRedacted;
	}

	/**
	 * 转换为契约 JSON 结构，只输出该类型定义的字段
	 */
	public Map<String, Object> toContractMap() {
		Map<String, Object> contractMap = new LinkedHashMap<>();
		contractMap.put("type", type.getValue());

		if (type == ContentPartType.TEXT) {
			contractMap.put("text", text);
		} else if (type == ContentPartType.IMAGE) {
			putIfPresent(contractMap, "url", url);
			putIfPresent(contractMap, "base64", base64);
			putIfPresent(contractMap, "mimeType", mimeType);
		} else if (type == ContentPartType.TOOL_CALL) {
			contractMap.put("id", id);
			contractMap.put("name", name);
			contractMap.put("arguments", arguments);
		} else if (type == ContentPartType.REASONING) {
			contractMap.put("id", id);
			contractMap.put("text", text);
			contractMap.put("signature", signature);
			contractMap.put("redacted", isRedacted);
		} else {
			contractMap.put("toolCallId", toolCallId);
			contractMap.put("content", content);
			contractMap.put("isError", isError);
		}

		return contractMap;
	}

	private static void putIfPresent(Map<String, Object> contractMap, String key, String value) {
		if (value != null) {
			contractMap.put(key, value);
		}
	}
}
