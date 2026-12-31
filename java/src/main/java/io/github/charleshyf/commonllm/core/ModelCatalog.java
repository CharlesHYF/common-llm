package io.github.charleshyf.commonllm.core;

import java.util.ArrayList;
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
	List<String> warnings,
	@com.fasterxml.jackson.annotation.JsonIgnore ModelOrigin origin,
	@com.fasterxml.jackson.annotation.JsonIgnore Long observedAt,
	@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT) int discardedRows
) {
	public ModelCatalog(String provider, String sourceType, String source, String scope, String status, List<ModelInfo> models, String currentModel, String currentEffort, Boolean ultracode, String nextCursor, List<String> warnings, ModelOrigin origin, Long observedAt) {
		this(provider, sourceType, source, scope, status, models, currentModel, currentEffort, ultracode, nextCursor, warnings, origin, observedAt, 0);
	}

	public ModelCatalog(String provider, String sourceType, String source, String scope, String status, List<ModelInfo> models, String currentModel, String currentEffort, Boolean ultracode, String nextCursor, List<String> warnings) {
		this(provider, sourceType, source, scope, status, models, currentModel, currentEffort, ultracode, nextCursor, warnings, null, null);
	}

	public ModelCatalog bind(Object client) {
		return new ModelCatalog(provider, sourceType, source, scope, status, models, currentModel, currentEffort, ultracode, nextCursor, warnings, new ModelOrigin(client), java.time.Instant.now().getEpochSecond(), discardedRows);
	}

	public ModelCatalog(String provider, String sourceType, String source, String scope, String status, List<ModelInfo> models, String currentModel, String currentEffort, Boolean ultracode) {
		this(provider, sourceType, source, scope, status, models, currentModel, currentEffort, ultracode, null, List.of());
	}

	public ModelInfo getModel(String name) {
		for (ModelInfo model : models) {
			if (model.id().equals(name) || model.aliases().contains(name) || ("default".equals(name) && model.isDefault())) {
				return model;
			}
		}

		return null;
	}

	public ModelInfo getModelCapabilities(String name, List<String> allowed) {
		ModelInfo model = getModel(name);
		return model == null ? null : model.withSource(provider, sourceType, source, name, origin).restrictEfforts(allowed);
	}

	public ModelCatalog {
		warnings = List.copyOf(warnings);
		List<ModelInfo> entries = new ArrayList<>();
		for (ModelInfo model : models) {
			entries.add(model.withSource(provider, sourceType, source, model.id(), origin));
		}
		models = List.copyOf(entries);
	}
}
