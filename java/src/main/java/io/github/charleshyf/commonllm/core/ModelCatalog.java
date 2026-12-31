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
	Boolean ultracode,
	String nextCursor,
	List<String> warnings
) {
	public ModelCatalog(String provider, String sourceType, String source, String scope, String status, List<ModelInfo> models, String currentModel, String currentEffort, Boolean ultracode) {
		this(provider, sourceType, source, scope, status, models, currentModel, currentEffort, ultracode, null, List.of());
	}

	public ModelInfo getModel(String name) {
		for (ModelInfo model : models) {
			if (model.id().equals(name) || model.aliases().contains(name)) {
				return model;
			}
		}

		return null;
	}

	public ModelCatalog {
		warnings = List.copyOf(warnings);
		models = List.copyOf(models);
	}
}
