package io.github.charleshyf.commonllm.core;

/**
 * 限定模型目录查询的来源、游标、页数、可见性和超时时间
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */
public record CatalogOptions(String source, String cursor, Integer limit, int maxPages, boolean includeHidden, Double timeoutSeconds, Integer maxResponseBytes) {
	public CatalogOptions(String source, String cursor, Integer limit, int maxPages, boolean includeHidden, Double timeoutSeconds) {
		this(source, cursor, limit, maxPages, includeHidden, timeoutSeconds, null);
	}

	public CatalogOptions() {
		this(null, null, null, 64, false, null);
	}

	public double timeout(double fallback) {
		return timeoutSeconds == null ? fallback : timeoutSeconds;
	}

	public void validate(String kind, String provider) {
		if (maxResponseBytes != null && (!"api".equals(kind) || maxResponseBytes < 1 || maxResponseBytes > 4194304)) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "目录响应字节上限无效", provider);
		}

		String expected = "api".equals(kind) ? "models" : "codex".equals(provider) ? "model/list" : "list_models";
		if ((source != null && !source.equals(expected)) || (limit != null && (limit < 1 || limit > 1000)) || maxPages < 1 || maxPages > 64
			|| (cursor != null && cursor.isBlank()) || (timeoutSeconds != null && (!Double.isFinite(timeoutSeconds) || timeoutSeconds <= 0 || timeoutSeconds > 86400))
			|| ("list_models".equals(expected) && (cursor != null || limit != null || includeHidden))) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "目录来源或分页选项无效", provider);
		}
	}
}
