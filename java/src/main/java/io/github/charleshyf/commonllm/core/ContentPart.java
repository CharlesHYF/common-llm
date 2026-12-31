package io.github.charleshyf.commonllm.core;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 消息中的单个内容片段
 * 创建日期：2026-11-16
 * 修改日期：2026-12-31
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
	private final String fileId;
	private final String filename;
	private final CacheControl cacheControl;
	private String idSource;
	private String vendorId;

	private ContentPart(ContentPartType type, String text, String url, String base64, String mimeType, String id, String name, String arguments, String toolCallId, String content, boolean isError, String signature, boolean isRedacted, String fileId, String filename, CacheControl cacheControl) {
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
		this.fileId = fileId;
		this.filename = filename;
		this.cacheControl = cacheControl;
	}

	public static ContentPart text(String text) {
		return new ContentPart(ContentPartType.TEXT, text, null, null, null, null, null, null, null, null, false, null, false, null, null, null);
	}

	public static ContentPart imageUrl(String url) {
		return new ContentPart(ContentPartType.IMAGE, null, url, null, null, null, null, null, null, null, false, null, false, null, null, null);
	}

	public static ContentPart imageBase64(String base64, String mimeType) {
		return new ContentPart(ContentPartType.IMAGE, null, null, base64, mimeType, null, null, null, null, null, false, null, false, null, null, null);
	}

	/**
	 * 组装工具调用片段，arguments 为 JSON 字符串
	 */
	public static ContentPart toolCall(String id, String name, String arguments) {
		return new ContentPart(ContentPartType.TOOL_CALL, null, null, null, null, id, name, arguments, null, null, false, null, false, null, null, null);
	}

	public static ContentPart nativeToolCall(String id, String name, String arguments, String vendorId) {
		ContentPart part = toolCall(id, name, arguments);
		part.idSource = vendorId == null ? "local" : "vendor";
		part.vendorId = vendorId;
		return part;
	}

	@com.fasterxml.jackson.annotation.JsonIgnore
	public String getIdSource() {
		return idSource;
	}

	@com.fasterxml.jackson.annotation.JsonIgnore
	public String getVendorId() {
		return vendorId;
	}

	public static ContentPart toolResult(String toolCallId, String content, boolean isError) {
		return new ContentPart(ContentPartType.TOOL_RESULT, null, null, null, null, null, null, null, toolCallId, content, isError, null, false, null, null, null);
	}

	/**
	 * 组装思考片段，id 为厂商条目 ID，signature 为厂商签名或加密内容
	 */
	public static ContentPart reasoning(String id, String text, String signature, boolean isRedacted) {
		return new ContentPart(ContentPartType.REASONING, text, null, null, null, id, null, null, null, null, false, signature, isRedacted, null, null, null);
	}

	/**
	 * 组装 base64 文件片段，base64 为不带 data: 前缀的标准 base64，filename 可为 null
	 */
	public static ContentPart fileBase64(String base64, String mimeType, String filename) {
		return file(mimeType, base64, null, null, filename);
	}

	public static ContentPart fileUrl(String url, String mimeType) {
		return file(mimeType, null, url, null, null);
	}

	/**
	 * 组装 Files API 文件片段，Gemini 传 File.uri 而不是 name
	 */
	public static ContentPart fileId(String fileId, String mimeType) {
		return file(mimeType, null, null, fileId, null);
	}

	/**
	 * 按契约字段组装文件片段，base64 / url / fileId 只能有一个非 null，发送前由公共校验检查
	 */
	public static ContentPart file(String mimeType, String base64, String url, String fileId, String filename) {
		return new ContentPart(ContentPartType.FILE, null, url, base64, mimeType, null, null, null, null, null, false, null, false, fileId, filename, null);
	}

	/**
	 * 返回设置了缓存断点的新片段，cacheControl 为 null 表示不设断点；reasoning 片段设置后由公共校验报 CONFIG_INVALID
	 */
	public ContentPart withCacheControl(CacheControl cacheControl) {
		return new ContentPart(type, text, url, base64, mimeType, id, name, arguments, toolCallId, content, isError, signature, isRedacted, fileId, filename, cacheControl);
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

	public String getFileId() {
		return fileId;
	}

	public String getFilename() {
		return filename;
	}

	public CacheControl getCacheControl() {
		return cacheControl;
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
		} else if (type == ContentPartType.FILE) {
			contractMap.put("mimeType", mimeType);
			putIfPresent(contractMap, "base64", base64);
			putIfPresent(contractMap, "url", url);
			putIfPresent(contractMap, "fileId", fileId);
			putIfPresent(contractMap, "filename", filename);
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
