package io.github.charleshyf.commonllm.core;

/**
 * 内容片段与工具定义上的缓存断点配置，type 只允许 ephemeral，ttl 可选 5m 或 1h
 * 创建日期：2026-11-30
 * 修改日期：2026-11-30
 */
public final class CacheControl {

	public static final String TYPE_EPHEMERAL = "ephemeral";
	public static final String TTL_5M = "5m";
	public static final String TTL_1H = "1h";

	private final String type;
	private final String ttl;

	/**
	 * 按契约字段组装缓存断点，取值不在本构造器中校验，发送前由公共校验检查
	 */
	public CacheControl(String type, String ttl) {
		this.type = type;
		this.ttl = ttl;
	}

	public static CacheControl ephemeral() {
		return new CacheControl(TYPE_EPHEMERAL, null);
	}

	public static CacheControl ephemeral(String ttl) {
		return new CacheControl(TYPE_EPHEMERAL, ttl);
	}

	public String getType() {
		return type;
	}

	/**
	 * 返回缓存时长，null 表示不发送，由厂商按 5m 处理
	 */
	public String getTtl() {
		return ttl;
	}
}
