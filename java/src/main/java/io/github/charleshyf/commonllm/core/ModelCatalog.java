package io.github.charleshyf.commonllm.core;

import java.util.List;

/**
 * 一次查询得到的模型目录及当前应用的设置
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */
public record ModelCatalog(
	String provider,
	String sourceType,
	String source,
	String scope,
	String status,
	List<ModelInfo> models,
	String currentModel,
	String currentEffort,
	Boolean ultracode
) {
	public ModelCatalog {
		models = List.copyOf(models);
	}
}
